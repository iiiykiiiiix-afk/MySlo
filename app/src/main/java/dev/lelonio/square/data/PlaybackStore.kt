package dev.lelonio.square.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A queue and where playback had got to in it. */
@Serializable
data class SavedPlayback(
    /** In the queue's *original* order, before any shuffle. */
    val tracks: List<CatalogTrack>,
    /**
     * The shuffle permutation in force, or null when not shuffled.
     *
     * Saved as a permutation rather than a boolean because re-enabling shuffle
     * on restore would draw a new random order, losing the queue the user had.
     */
    val shuffleOrder: List<Int>? = null,
    /** Index into the *current* (possibly shuffled) order. */
    val index: Int,
    val positionMs: Long,
    val repeatMode: Int = 0,
    /** The playlist or album the queue came from, when it came from one. */
    val contextUri: String? = null,
    /** Whether the queue is that context in its own order. */
    val contextOrdered: Boolean = false,
    /** What the player shows as the source: "Playlist · Estate 2025". */
    val contextLabel: String = "",
)

/**
 * Lightweight cold-start snapshot of the active track.
 *
 * Stored as plain SharedPreferences primitives alongside the full JSON queue so
 * `SquareApp` can seed the first UI frame in microseconds without deserializing
 * up to 200 tracks on the main thread.
 */
data class PlaybackSeed(
    val uri: String,
    val name: String,
    val artist: String,
    val artworkUrl: String?,
    val durationMs: Long,
)

/**
 * Persists the playing queue so a restart resumes where the user left off.
 *
 * Deliberately never records that playback was *running*: an app that starts
 * playing music by itself when opened is worse than one that forgets. The
 * restored session is always paused, ready at the right position.
 */
class PlaybackStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun save(state: SavedPlayback) {
        if (state.tracks.isEmpty()) {
            clear()
            return
        }
        // Trimmed: a queue can be hundreds of tracks, and writing all of them a
        // few times a minute is a lot of I/O for something only the first screen
        // of which is ever seen again.
        // Trimming a shuffled queue would invalidate the permutation, so the
        // cap only applies when there is no order to keep consistent.
        val trimmed = if (state.shuffleOrder != null || state.tracks.size <= MAX_TRACKS) {
            state
        } else {
            state.copy(
                tracks = state.tracks.take(MAX_TRACKS),
                index = state.index.coerceIn(0, MAX_TRACKS - 1),
            )
        }
        val activeIndex = trimmed.shuffleOrder?.getOrNull(trimmed.index) ?: trimmed.index
        val active = trimmed.tracks.getOrNull(activeIndex)
        val editor = prefs.edit()
            .putString(KEY_STATE, json.encodeToString(SavedPlayback.serializer(), trimmed))
        if (active != null) {
            editor
                .putString(KEY_SEED_URI, active.uri)
                .putString(KEY_SEED_NAME, active.name)
                .putString(KEY_SEED_ARTIST, active.artist)
                .putString(KEY_SEED_ARTWORK, active.artworkUrl)
                .putLong(KEY_SEED_DURATION, active.durationMs)
        } else {
            editor
                .remove(KEY_SEED_URI)
                .remove(KEY_SEED_NAME)
                .remove(KEY_SEED_ARTIST)
                .remove(KEY_SEED_ARTWORK)
                .remove(KEY_SEED_DURATION)
        }
        editor.apply()
    }

    /**
     * Reads just the active track metadata for cold-start UI seeding without
     * parsing the full JSON queue on the main thread. Falls back once to [load]
     * for pre-upgrade saved sessions that predate the seed keys.
     */
    fun loadSeed(): PlaybackSeed? {
        val uri = prefs.getString(KEY_SEED_URI, null)
        if (uri != null) {
            return PlaybackSeed(
                uri = uri,
                name = prefs.getString(KEY_SEED_NAME, "").orEmpty(),
                artist = prefs.getString(KEY_SEED_ARTIST, "").orEmpty(),
                artworkUrl = prefs.getString(KEY_SEED_ARTWORK, null),
                durationMs = prefs.getLong(KEY_SEED_DURATION, 0L),
            )
        }
        if (!prefs.contains(KEY_STATE)) return null
        val saved = load() ?: return null
        val position = saved.shuffleOrder?.getOrNull(saved.index) ?: saved.index
        val track = saved.tracks.getOrNull(position) ?: return null
        return PlaybackSeed(
            uri = track.uri,
            name = track.name,
            artist = track.artist,
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs,
        )
    }

    fun load(): SavedPlayback? {
        val raw = prefs.getString(KEY_STATE, null) ?: return null
        return runCatching { json.decodeFromString(SavedPlayback.serializer(), raw) }
            .getOrNull()
            ?.takeIf { it.tracks.isNotEmpty() }
    }

    fun clear() = prefs.edit()
        .remove(KEY_STATE)
        .remove(KEY_SEED_URI)
        .remove(KEY_SEED_NAME)
        .remove(KEY_SEED_ARTIST)
        .remove(KEY_SEED_ARTWORK)
        .remove(KEY_SEED_DURATION)
        .apply()

    private companion object {
        const val FILE_NAME = "square_playback"
        const val KEY_STATE = "state"
        const val KEY_SEED_URI = "seed_uri"
        const val KEY_SEED_NAME = "seed_name"
        const val KEY_SEED_ARTIST = "seed_artist"
        const val KEY_SEED_ARTWORK = "seed_artwork"
        const val KEY_SEED_DURATION = "seed_duration"
        const val MAX_TRACKS = 200
        val json = Json { ignoreUnknownKeys = true }
    }
}
