package dev.lelonio.square

import dev.lelonio.square.data.AppLanguages
import dev.lelonio.square.data.CatalogArtist
import dev.lelonio.square.data.CatalogTrack
import dev.lelonio.square.data.ContextCacheStore
import dev.lelonio.square.data.LanguageStore
import dev.lelonio.square.data.LyricLine
import dev.lelonio.square.data.Lyrics
import dev.lelonio.square.ui.components.BlurTransformation
import dev.lelonio.square.ui.player.findActiveLine
import dev.lelonio.square.ui.player.isMonotonic
import dev.lelonio.square.ui.player.wordStops
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * Correctness tests and reproducible JVM microbenchmarks for the performance
 * optimizations made to Square.
 */
class PerformanceBenchmarksTest {

    @Test
    fun blurPixelsMatchesNaiveBitForBitAndIsFaster() {
        val width = 128
        val height = 128
        val radius = 14
        val passes = 2

        val rng = Random(42L)
        val original = IntArray(width * height) {
            val a = 0xFF
            val r = rng.nextInt(256)
            val g = rng.nextInt(256)
            val b = rng.nextInt(256)
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        // Exact bit-for-bit verification against the original O(W * H * radius) algorithm.
        val expected = original.copyOf()
        naiveBlur(expected, width, height, radius, passes)
        val actual = original.copyOf()
        BlurTransformation.blurPixels(actual, width, height, radius, passes)
        assertArrayEquals("Sliding-window blur must be pixel-identical to naive blur", expected, actual)

        // Edge case: radius larger than image dimensions.
        val tiny = IntArray(9) { (0xFF shl 24) or (it * 25 shl 16) or (it * 17 shl 8) or (it * 9) }
        val tinyExpected = tiny.copyOf()
        naiveBlur(tinyExpected, 3, 3, radius = 10, passes = 2)
        val tinyActual = tiny.copyOf()
        BlurTransformation.blurPixels(tinyActual, 3, 3, radius = 10, passes = 2)
        assertArrayEquals(tinyExpected, tinyActual)

        // Warmup JIT.
        repeat(20) {
            val a = original.copyOf()
            naiveBlur(a, width, height, radius, passes)
            val b = original.copyOf()
            BlurTransformation.blurPixels(b, width, height, radius, passes)
        }

        val iterations = 150
        val naiveStart = System.nanoTime()
        var sink = 0
        repeat(iterations) {
            val buf = original.copyOf()
            naiveBlur(buf, width, height, radius, passes)
            sink = sink xor buf[0]
        }
        val naiveMs = (System.nanoTime() - naiveStart) / 1_000_000.0

        val fastStart = System.nanoTime()
        repeat(iterations) {
            val buf = original.copyOf()
            BlurTransformation.blurPixels(buf, width, height, radius, passes)
            sink = sink xor buf[0]
        }
        val fastMs = (System.nanoTime() - fastStart) / 1_000_000.0

        val speedup = naiveMs / fastMs.coerceAtLeast(0.001)
        println(
            String.format(
                "BENCHMARK BlurTransformation (128x128, r=14, passes=2, x%d): naive=%.2f ms, optimized=%.2f ms, speedup=%.2fx (sink=%d)",
                iterations,
                naiveMs,
                fastMs,
                speedup,
                sink,
            ),
        )
        assertTrue("Optimized sliding-window blur should be faster than naive blur", fastMs < naiveMs)
    }

    @Test
    fun lyricsBinarySearchMatchesLinearAndIsFaster() {
        val lines = List(250) { i ->
            LyricLine(startTimeMs = i * 2_000L + 500L, text = "Line $i مع نص عربي")
        }
        val synced = Lyrics(lines = lines, synced = true)
        assertTrue(isMonotonic(synced))

        // Verify boundary conditions and every timestamp step.
        assertEquals(-1, findActiveLine(synced, 0L, monotonic = true))
        assertEquals(-1, findActiveLine(synced, 499L, monotonic = true))
        assertEquals(0, findActiveLine(synced, 500L, monotonic = true))
        assertEquals(249, findActiveLine(synced, 999_999L, monotonic = true))
        for (pos in 0L..505_000L step 750L) {
            val linear = synced.lines.indexOfLast { (it.startTimeMs ?: 0L) <= pos }
            val binary = findActiveLine(synced, pos, monotonic = true)
            assertEquals("Mismatch at position $pos", linear, binary)
        }

        // Verify duplicate timestamps match indexOfLast.
        val dupes = Lyrics(
            lines = listOf(
                LyricLine(1000L, "a"),
                LyricLine(2000L, "b"),
                LyricLine(2000L, "c"),
                LyricLine(3000L, "d"),
            ),
            synced = true,
        )
        assertTrue(isMonotonic(dupes))
        assertEquals(2, findActiveLine(dupes, 2000L, monotonic = true))

        // Verify unsorted fallback.
        val unsorted = Lyrics(
            lines = listOf(LyricLine(3000L, "a"), LyricLine(1000L, "b"), LyricLine(2000L, "c")),
            synced = true,
        )
        assertFalse(isMonotonic(unsorted))
        assertEquals(2, findActiveLine(unsorted, 2500L, monotonic = false))

        // Verify unsynced lyrics return -1.
        assertEquals(-1, findActiveLine(Lyrics(lines, synced = false), 5_000L, monotonic = true))

        // Verify wordStops tokenisation.
        val stops = wordStops("Hello world  test")
        assertEquals(3, stops.size)
        assertEquals(1.0f, stops.last().second, 0.0001f)

        // Benchmark 200,000 frame lookups on a 250-line track.
        val queries = LongArray(200_000) { (it.toLong() * 2_500L) % 502_000L }
        repeat(3) {
            var s = 0
            for (q in queries) {
                s += synced.lines.indexOfLast { (it.startTimeMs ?: 0L) <= q }
                s += findActiveLine(synced, q, monotonic = true)
            }
            assertTrue(s != 0)
        }

        var sumLinear = 0L
        val linearStart = System.nanoTime()
        for (q in queries) {
            sumLinear += synced.lines.indexOfLast { (it.startTimeMs ?: 0L) <= q }
        }
        val linearMs = (System.nanoTime() - linearStart) / 1_000_000.0

        var sumBinary = 0L
        val binaryStart = System.nanoTime()
        for (q in queries) {
            sumBinary += findActiveLine(synced, q, monotonic = true)
        }
        val binaryMs = (System.nanoTime() - binaryStart) / 1_000_000.0

        assertEquals(sumLinear, sumBinary)
        val speedup = linearMs / binaryMs.coerceAtLeast(0.001)
        println(
            String.format(
                "BENCHMARK LyricsView.findActiveLine (250 lines, 200k lookups): linear=%.2f ms, binary=%.2f ms, speedup=%.2fx",
                linearMs,
                binaryMs,
                speedup,
            ),
        )
        assertTrue("Binary search should be faster than linear indexOfLast", binaryMs < linearMs)
    }

    @Test
    fun contextCacheStreamingRoundTripAndBenchmark() {
        val tracks = List(500) { i ->
            CatalogTrack(
                uri = "spotify:track:00000000000000000$i",
                name = if (i % 2 == 0) "Track $i" else "أغنية رقم $i",
                artist = "Artist $i, Featured $i",
                album = "Album ${i / 10}",
                artistUri = "spotify:artist:artist$i",
                artists = listOf(
                    CatalogArtist("Artist $i", "spotify:artist:artist$i"),
                    CatalogArtist("Featured $i", "spotify:artist:feat$i"),
                ),
                durationMs = 180_000L + i * 1_000L,
                artworkUrl = "https://i.scdn.co/image/ab67616d0000b273$i",
            )
        }
        val entry = ContextCacheStore.Entry(
            tracks = tracks,
            snapshotId = "snap-v1",
            savedAt = 1_700_000_000_000L,
        )
        val tmpDir = kotlin.io.path.createTempDirectory("square_cache_bench_").toFile()
        try {
            val streamFile = File(tmpDir, "stream.json")
            val textFile = File(tmpDir, "text.json")
            val json = Json { ignoreUnknownKeys = true }

            // Correctness check: exact round-trip equality.
            ContextCacheStore.encodeEntry(streamFile, entry)
            val decoded = ContextCacheStore.decodeEntry(streamFile)
            assertEquals(entry, decoded)

            // Warmup.
            repeat(5) {
                textFile.writeText(json.encodeToString(ContextCacheStore.Entry.serializer(), entry))
                json.decodeFromString(ContextCacheStore.Entry.serializer(), textFile.readText())
                ContextCacheStore.encodeEntry(streamFile, entry)
                ContextCacheStore.decodeEntry(streamFile)
            }

            val iterations = 40
            val textStart = System.nanoTime()
            repeat(iterations) {
                textFile.writeText(json.encodeToString(ContextCacheStore.Entry.serializer(), entry))
                val read = json.decodeFromString(ContextCacheStore.Entry.serializer(), textFile.readText())
                assertEquals(500, read.tracks.size)
            }
            val textMs = (System.nanoTime() - textStart) / 1_000_000.0

            val streamStart = System.nanoTime()
            repeat(iterations) {
                ContextCacheStore.encodeEntry(streamFile, entry)
                val read = ContextCacheStore.decodeEntry(streamFile)
                assertEquals(500, read.tracks.size)
            }
            val streamMs = (System.nanoTime() - streamStart) / 1_000_000.0

            println(
                String.format(
                    "BENCHMARK ContextCacheStore (500 tracks, x%d write+read): stringIO=%.2f ms, streamIO=%.2f ms, ratio=%.2fx, bytes=%d",
                    iterations,
                    textMs,
                    streamMs,
                    textMs / streamMs.coerceAtLeast(0.001),
                    streamFile.length(),
                ),
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun localizationSupportIntact() {
        assertEquals(LanguageStore.LANG_ENGLISH, LanguageStore.normalizeTag("en"))
        assertEquals(LanguageStore.LANG_ENGLISH, LanguageStore.normalizeTag("en-US"))
        assertEquals(LanguageStore.LANG_ENGLISH, LanguageStore.normalizeTag(null))
        assertEquals(LanguageStore.LANG_ARABIC, LanguageStore.normalizeTag("ar"))
        assertEquals(LanguageStore.LANG_ARABIC, LanguageStore.normalizeTag("ar-EG"))
        assertEquals(2, AppLanguages.size)
        assertEquals(LanguageStore.LANG_ENGLISH, AppLanguages[0].first)
        assertEquals(LanguageStore.LANG_ARABIC, AppLanguages[1].first)
    }

    /** Original naive O(W * H * (2 * radius + 1) * passes) blur for bit-for-bit comparison. */
    private fun naiveBlur(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int,
        passes: Int,
    ) {
        val scratch = IntArray(width * height)
        val kernelSize = radius * 2 + 1
        repeat(passes) {
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    var a = 0
                    var r = 0
                    var g = 0
                    var b = 0
                    for (offset in -radius..radius) {
                        val sample = pixels[row + (x + offset).coerceIn(0, width - 1)]
                        a += (sample ushr 24) and 0xFF
                        r += (sample ushr 16) and 0xFF
                        g += (sample ushr 8) and 0xFF
                        b += sample and 0xFF
                    }
                    scratch[row + x] = ((a / kernelSize) shl 24) or
                        ((r / kernelSize) shl 16) or
                        ((g / kernelSize) shl 8) or
                        (b / kernelSize)
                }
            }
            for (x in 0 until width) {
                for (y in 0 until height) {
                    var a = 0
                    var r = 0
                    var g = 0
                    var b = 0
                    for (offset in -radius..radius) {
                        val sample = scratch[(y + offset).coerceIn(0, height - 1) * width + x]
                        a += (sample ushr 24) and 0xFF
                        r += (sample ushr 16) and 0xFF
                        g += (sample ushr 8) and 0xFF
                        b += sample and 0xFF
                    }
                    pixels[y * width + x] = ((a / kernelSize) shl 24) or
                        ((r / kernelSize) shl 16) or
                        ((g / kernelSize) shl 8) or
                        (b / kernelSize)
                }
            }
        }
    }
}
