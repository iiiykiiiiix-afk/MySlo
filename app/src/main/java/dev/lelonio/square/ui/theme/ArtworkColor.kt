package dev.lelonio.square.ui.theme

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Both theme accent and aura swatches computed in a single Palette pass.
 *
 * Previously [rememberArtworkColor] and [rememberArtworkPalette] each decoded
 * the same 96px cover and ran `Palette.from(bitmap).generate()` separately on
 * every track change. Computing both together with in-flight deduplication
 * halves decode + palette CPU work per track change and avoids unsynchronized
 * concurrent access to the cache maps.
 */
private data class ExtractedArtworkColors(
    val dominant: Color?,
    val palette: List<Color>,
)

private val cacheLock = Any()
private val cachedColors =
    object : LinkedHashMap<String, ExtractedArtworkColors>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ExtractedArtworkColors>?,
        ) = size > 64
    }
private val inFlight = HashMap<String, CompletableDeferred<ExtractedArtworkColors>>()

/**
 * The dominant colour of an artwork URL, for seeding the theme.
 *
 * Results are memoised per URL: the same cover is asked for by the mini player,
 * the full player and the theme at once, and decoding a bitmap three times per
 * track change is wasteful.
 */
@Composable
fun rememberArtworkColor(artworkUrl: String?): State<Color?> {
    val context = LocalContext.current
    val state = remember {
        mutableStateOf(
            artworkUrl?.let { url -> synchronized(cacheLock) { cachedColors[url]?.dominant } },
        )
    }

    LaunchedEffect(artworkUrl) {
        if (artworkUrl == null) {
            state.value = null
            return@LaunchedEffect
        }
        state.value = resolveArtworkColors(context, artworkUrl).dominant
    }
    return state
}

/**
 * A handful of colours from an artwork, for something that has to move.
 *
 * [rememberArtworkColor] answers with one colour because a theme needs one.
 * An animation needs several or it has nothing to travel between, and they
 * have to come from the same picture or the movement stops being the cover's.
 * Empty until the cover has been read, and empty for good if it cannot be.
 */
@Composable
fun rememberArtworkPalette(artworkUrl: String?): State<List<Color>> {
    val context = LocalContext.current
    val state = remember {
        mutableStateOf(
            artworkUrl?.let { url -> synchronized(cacheLock) { cachedColors[url]?.palette } }
                ?: emptyList(),
        )
    }

    LaunchedEffect(artworkUrl) {
        if (artworkUrl == null) {
            state.value = emptyList()
            return@LaunchedEffect
        }
        state.value = resolveArtworkColors(context, artworkUrl).palette
    }
    return state
}

private suspend fun resolveArtworkColors(
    context: Context,
    url: String,
): ExtractedArtworkColors {
    val existingOrPending: Pair<ExtractedArtworkColors?, CompletableDeferred<ExtractedArtworkColors>?>
    var ownDeferred: CompletableDeferred<ExtractedArtworkColors>? = null

    synchronized(cacheLock) {
        val hit = cachedColors[url]
        if (hit != null) {
            existingOrPending = hit to null
        } else {
            val running = inFlight[url]
            if (running != null) {
                existingOrPending = null to running
            } else {
                val created = CompletableDeferred<ExtractedArtworkColors>()
                inFlight[url] = created
                ownDeferred = created
                existingOrPending = null to created
            }
        }
    }

    existingOrPending.first?.let { return it }
    val pending = existingOrPending.second!!
    if (ownDeferred == null) {
        return pending.await()
    }

    val computed = try {
        extractColors(context, url)
    } finally {
        // Ensure waiting coroutines never hang if extraction is cancelled.
        if (!ownDeferred!!.isCompleted) {
            synchronized(cacheLock) { inFlight.remove(url) }
            ownDeferred!!.complete(ExtractedArtworkColors(null, emptyList()))
        }
    }

    synchronized(cacheLock) {
        if (computed.dominant != null || computed.palette.isNotEmpty()) {
            cachedColors[url] = computed
        }
        inFlight.remove(url)
    }
    ownDeferred!!.complete(computed)
    return computed
}

private suspend fun extractColors(context: Context, url: String): ExtractedArtworkColors =
    withContext(Dispatchers.IO) {
        runCatching {
            val request = ImageRequest.Builder(context)
                .data(url)
                // Palette only needs colour proportions, so decode small: a
                // full-size cover costs far more memory for the same answer.
                .size(96)
                .allowHardware(false)
                .build()

            val bitmap = (context.imageLoader.execute(request) as? SuccessResult)
                ?.drawable
                ?.let { (it as? android.graphics.drawable.BitmapDrawable)?.bitmap }
                ?: return@runCatching ExtractedArtworkColors(null, emptyList())

            val palette = Palette.from(bitmap).clearFilters().generate()

            val dominantRgb = palette.vibrantSwatch?.rgb
                ?: palette.lightVibrantSwatch?.rgb
                ?: palette.mutedSwatch?.rgb
                ?: palette.dominantSwatch?.rgb

            // In this order on purpose: the vivid ones lead, the muted ones fill
            // in behind them, and a cover that is all one colour still answers
            // with something rather than nothing.
            val swatches = listOfNotNull(
                palette.vibrantSwatch,
                palette.lightVibrantSwatch,
                palette.darkVibrantSwatch,
                palette.mutedSwatch,
                palette.darkMutedSwatch,
                palette.dominantSwatch,
            )
                .map { Color(it.rgb) }
                .distinct()
                .take(4)

            ExtractedArtworkColors(
                dominant = dominantRgb?.let(::Color),
                palette = swatches,
            )
        }.getOrDefault(ExtractedArtworkColors(null, emptyList()))
    }
