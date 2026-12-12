package dev.lelonio.square.ui.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lelonio.square.data.Lyrics
import kotlin.math.abs

/**
 * Synced lyrics, animated in the manner of Apple Music's view — the approach
 * demonstrated by [amlv](https://github.com/dokar3/amlv) (Apache-2.0), written
 * here rather than adapted.
 *
 * Three things carry the effect, and they matter more together than separately:
 * the active line grows and brightens, lines fall away by *distance* from it
 * rather than being uniformly dim, and everything moves on a spring so a line
 * change reads as physical instead of as a cut.
 */
@Composable
fun LyricsView(
    lyrics: Lyrics,
    positionMs: State<Long>,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    onSeek: (Long) -> Unit,
) {
    // Keyed on the lyrics, so a new track starts at its first line. Kept across
    // the change, the list stayed wherever the previous song was left.
    val listState = remember(lyrics) { LazyListState() }
    val positionState = rememberSmoothPosition(positionMs, isPlaying)

    // Pre-check timestamp monotonicity once per song so active-line lookup can
    // run in O(log N) via binary search while staying exact on unsorted input.
    val monotonic = remember(lyrics) { isMonotonic(lyrics) }
    val activeLine by remember(lyrics, monotonic) {
        derivedStateOf {
            findActiveLine(lyrics, positionState.value, monotonic)
        }
    }

    // Centre the active line rather than pin it to the top: the lines around it
    // are the context that makes a lyric readable while it plays.
    LaunchedEffect(activeLine) {
        if (activeLine < 0) return@LaunchedEffect
        val viewportCentre = listState.layoutInfo.viewportSize.height / 2
        listState.animateScrollToItem(activeLine, -viewportCentre + LineHeightPx)
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxSize()
            // Fades the ends instead of cutting lines off square. DstIn needs
            // its own layer, otherwise the mask would erase what is behind the
            // list as well.
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithCache {
                val mask = Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.18f to Color.Black,
                    0.82f to Color.Black,
                    1f to Color.Transparent,
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(brush = mask, blendMode = BlendMode.DstIn)
                }
            },
        contentPadding = PaddingValues(vertical = 40.dp),
    ) {
        itemsIndexed(
            items = lyrics.lines,
            key = { index, _ -> index },
        ) { index, line ->
            val isActive = index == activeLine
            LyricRow(
                text = line.text,
                distance = if (activeLine < 0) 0 else abs(index - activeLine),
                isActive = isActive,
                unsynced = !lyrics.synced,
                lyrics = lyrics,
                index = index,
                positionMs = positionState,
                onClick = { line.startTimeMs?.let(onSeek) },
            )
        }
    }
}

/**
 * Returns whether [lyrics] line timestamps are non-decreasing so binary search
 * produces the exact same index as a linear `indexOfLast` scan.
 */
internal fun isMonotonic(lyrics: Lyrics): Boolean {
    if (!lyrics.synced || lyrics.lines.size <= 1) return true
    var prev = lyrics.lines[0].startTimeMs ?: 0L
    for (i in 1 until lyrics.lines.size) {
        val current = lyrics.lines[i].startTimeMs ?: 0L
        if (current < prev) return false
        prev = current
    }
    return true
}

/**
 * Finds the last lyric line whose start timestamp is <= [positionMs].
 *
 * Uses O(log N) upper-bound binary search when timestamps are monotonic (all
 * standard synced lyrics), falling back to linear scan only on unsorted files.
 */
internal fun findActiveLine(
    lyrics: Lyrics,
    positionMs: Long,
    monotonic: Boolean = true,
): Int {
    if (!lyrics.synced || lyrics.lines.isEmpty()) return -1
    val lines = lyrics.lines
    if (!monotonic) {
        return lines.indexOfLast { (it.startTimeMs ?: 0L) <= positionMs }
    }
    var low = 0
    var high = lines.lastIndex
    var result = -1
    while (low <= high) {
        val mid = (low + high) ushr 1
        val start = lines[mid].startTimeMs ?: 0L
        if (start <= positionMs) {
            result = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return result
}

/**
 * The playback position, advanced every frame between reports.
 *
 * The player is polled four times a second, which is plenty for a seek bar and
 * far too coarse for a highlight that sweeps across words: at 250ms steps the
 * words light up in visible jumps, which is exactly what this was. Between
 * reports the clock simply runs — playback does too — and every report snaps it
 * back to the truth, so it can never drift further than one poll.
 */
@Composable
private fun rememberSmoothPosition(source: State<Long>, isPlaying: Boolean): State<Long> {
    val smoothed = remember { mutableLongStateOf(source.value) }

    LaunchedEffect(source, isPlaying) {
        if (!isPlaying) {
            snapshotFlow { source.value }.collect { smoothed.longValue = it }
            return@LaunchedEffect
        }

        var lastReported = source.value
        var startedAt = withFrameMillis { it }
        smoothed.longValue = lastReported
        while (true) {
            withFrameMillis { frame ->
                val current = source.value
                if (current != lastReported) {
                    lastReported = current
                    startedAt = frame
                }
                smoothed.longValue = lastReported + (frame - startedAt)
            }
        }
    }

    return smoothed
}

/**
 * How far through the current line playback is, 0 to 1.
 *
 * The line's end is the next line's start; the last line has no such marker, so
 * it gets a fixed span rather than staying at zero for however long the outro
 * runs.
 */
private fun lineProgress(lyrics: Lyrics, index: Int, positionMs: Long): Float {
    val start = lyrics.lines[index].startTimeMs ?: return 0f
    val end = lyrics.lines.getOrNull(index + 1)?.startTimeMs ?: (start + TAIL_LINE_MS)
    val span = (end - start).coerceAtLeast(1L)
    return ((positionMs - start).toFloat() / span).coerceIn(0f, 1f)
}

/**
 * Splits a line into words with a share of its duration each.
 *
 * Spotify times lyrics by line, never by word, so Apple Music's sung-along
 * highlight cannot be reproduced from the data — this approximates it by giving
 * each word a share of the line proportional to its length. Longer words take
 * longer to sing, which is true often enough to read as right; it will drift on
 * a line that holds one syllable for a bar, and nothing here can know that.
 *
 * Trailing space is counted with the word so the highlight sweeps continuously
 * instead of stepping across gaps.
 */
internal fun wordStops(text: String): List<Pair<IntRange, Float>> {
    var total = 0
    for (i in text.indices) {
        if (!text[i].isWhitespace()) total++
    }
    if (total == 0) total = 1
    val stops = ArrayList<Pair<IntRange, Float>>()
    var consumed = 0
    var index = 0
    val len = text.length
    while (index < len) {
        while (index < len && text[index].isWhitespace()) index++
        if (index >= len) break
        val start = index
        while (index < len && !text[index].isWhitespace()) index++
        val wordEnd = index
        while (index < len && text[index].isWhitespace()) index++
        consumed += wordEnd - start
        stops += (start until index) to consumed.toFloat() / total
    }
    return stops
}

@Composable
private fun LyricRow(
    text: String,
    distance: Int,
    isActive: Boolean,
    unsynced: Boolean,
    lyrics: Lyrics,
    index: Int,
    positionMs: State<Long>,
    onClick: () -> Unit,
) {
    val scale = animateFloatAsState(
        targetValue = if (isActive) 1f else 0.90f,
        animationSpec = LyricSpringSpec,
        label = "lyricScale",
    )

    // Opacity falls off with distance, so the eye is pulled to the current line
    // without the rest disappearing.
    val alpha = animateFloatAsState(
        targetValue = when {
            unsynced -> 1f
            isActive -> 1f
            else -> (0.62f - distance * 0.12f).coerceAtLeast(0.22f)
        },
        animationSpec = LyricSpringSpec,
        label = "lyricAlpha",
    )

    // Blur only kicks in a few lines out, and only where the platform supports
    // it (API 31+); below that it is a no-op and the alpha ramp carries it.
    val blurRadius = when {
        unsynced || distance <= 1 -> 0.dp
        else -> ((distance - 1) * 1.1f).coerceAtMost(4.5f).dp
    }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val baseStyle = MaterialTheme.typography.titleLarge
    val textStyle = remember(baseStyle) {
        baseStyle.copy(
            fontSize = 27.sp,
            lineHeight = 36.sp,
            textDirection = TextDirection.Content,
        )
    }

    val textModifier = Modifier
        .then(if (blurRadius > 0.dp) Modifier.blur(blurRadius) else Modifier)
        .graphicsLayer {
            // Scale from the start edge so the text grows into the line
            // instead of drifting sideways in both LTR and RTL.
            transformOrigin = TransformOrigin(
                if (isRtl) 1f else 0f,
                0.5f,
            )
            val s = scale.value
            scaleX = s
            scaleY = s
            this.alpha = alpha.value
        }

    Box(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !unsynced, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 9.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (isActive) {
            // Isolated into its own composable scope so 60-120fps sung-word
            // updates recompose ONLY this single Text and never the rest of the
            // row or LazyColumn.
            ActiveLyricText(
                text = text,
                lyrics = lyrics,
                index = index,
                positionMs = positionMs,
                style = textStyle,
                modifier = textModifier,
            )
        } else {
            val plain = remember(text) { AnnotatedString(text) }
            Text(
                text = plain,
                style = textStyle,
                fontWeight = FontWeight.Bold,
                // White rather than the artwork accent. These sit over a Canvas now,
                // and an accent pulled from the cover can land anywhere — including
                // on the clip's own colours.
                color = Color.White,
                textAlign = TextAlign.Start,
                modifier = textModifier,
            )
        }
    }
}

@Composable
private fun ActiveLyricText(
    text: String,
    lyrics: Lyrics,
    index: Int,
    positionMs: State<Long>,
    style: androidx.compose.ui.text.TextStyle,
    modifier: Modifier,
) {
    // Tokenise words once per line instead of on every animation frame.
    val stops = remember(text) { wordStops(text) }
    val sungFraction = lineProgress(lyrics, index, positionMs.value)

    // The sung part of the line is fully lit, the rest of it is not.
    //
    // Word by word rather than a sweep across the whole line: a gradient
    // spans the text block, so on a line that wraps it would light the
    // second row from the left while the first is still being sung.
    val rendered = buildAnnotatedString {
        append(text)
        var previousStop = 0f
        for (i in stops.indices) {
            val (range, stop) = stops[i]
            // Each word lights over its own span rather than
            // switching at the moment it starts. A hard switch is
            // what made this read as stepping from word to word;
            // Apple's version has each one come up as it is reached.
            val span = (stop - previousStop).coerceAtLeast(0.0001f)
            val lit = ((sungFraction - previousStop) / span).coerceIn(0f, 1f)
            previousStop = stop
            // Eased at both ends, so a word neither snaps on nor
            // finishes brightening a beat before the next begins.
            val eased = lit * lit * (3f - 2f * lit)
            addStyle(
                SpanStyle(
                    color = Color.White.copy(
                        alpha = DIM_WORD_ALPHA + (1f - DIM_WORD_ALPHA) * eased,
                    ),
                ),
                range.first,
                range.last + 1,
            )
        }
    }

    Text(
        text = rendered,
        style = style,
        fontWeight = FontWeight.Bold,
        color = Color.White,
        textAlign = TextAlign.Start,
        modifier = modifier,
    )
}

private val LyricSpringSpec = spring<Float>(
    dampingRatio = Spring.DampingRatioLowBouncy,
    stiffness = Spring.StiffnessLow,
)

/** Rough line height in px, used to bias the auto-scroll target. */
private const val LineHeightPx = 60

/** How dim a word is before it has been reached. */
private const val DIM_WORD_ALPHA = 0.42f

/** How long the last line is assumed to last, having no next line to end it. */
private const val TAIL_LINE_MS = 4_000L
