package dev.lelonio.square.data

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.YouTubeLocale
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The language the app is read in.
 *
 * Supports English (`en`, default) and Arabic (`ar`). The chosen tag is
 * persisted in SharedPreferences, mirrored into Android 13+'s per-app
 * [android.app.LocaleManager] so system settings stay in sync, and applied
 * dynamically via [localizedContext] so switching languages updates the entire
 * Compose tree instantaneously without restarting the Activity or interrupting
 * playback.
 *
 * The active language tag is also forwarded to Spotify's gateway so generated
 * covers and recommendations match the selected language.
 */
class LanguageStore(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val _tag = MutableStateFlow(initialTag())

    /** The active language tag: `"en"` (default) or `"ar"`. */
    val tag: StateFlow<String> = _tag.asStateFlow()

    init {
        applyRuntimeLocale(_tag.value)
    }

    /** The two-letter language code in force (`"en"` or `"ar"`). */
    fun language(): String = normalizeTag(_tag.value)

    /** True when the given (or active) language uses Right-to-Left layout. */
    fun isRtl(tag: String = _tag.value): Boolean = normalizeTag(tag) == LANG_ARABIC

    /** Resolves a [Locale] for [tag], defaulting to English. */
    fun locale(tag: String = _tag.value): Locale = Locale.forLanguageTag(normalizeTag(tag))

    fun set(tag: String) {
        val normalized = normalizeTag(tag)
        if (_tag.value == normalized && prefs.getString(KEY_LANGUAGE, null) == normalized) return
        applyRuntimeLocale(normalized)
        _tag.value = normalized
        prefs.edit().putString(KEY_LANGUAGE, normalized).apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val manager = app.getSystemService(android.app.LocaleManager::class.java)
                manager?.applicationLocales = LocaleList.forLanguageTags(normalized)
            }
        }
    }

    private fun applyRuntimeLocale(tag: String) {
        val target = locale(tag)
        Locale.setDefault(target)
        runCatching {
            val currentGl = YouTube.locale.gl.ifBlank { target.country.ifBlank { "US" } }
            YouTube.locale = YouTubeLocale(gl = currentGl, hl = tag)
        }
    }

    /**
     * Returns a [Context] configured with the requested language's [Locale] and
     * layout direction (RTL for Arabic, LTR for English).
     */
    fun localizedContext(base: Context, tag: String = _tag.value): Context {
        val targetLocale = locale(tag)
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(targetLocale)
        configuration.setLocales(LocaleList(targetLocale))
        configuration.setLayoutDirection(targetLocale)
        return base.createConfigurationContext(configuration)
    }

    /**
     * Wraps [base] so Activity creation starts in the persisted language and
     * layout direction on all supported Android versions.
     */
    fun wrap(base: Context): Context {
        val targetLocale = locale(_tag.value)
        Locale.setDefault(targetLocale)
        return localizedContext(base, _tag.value)
    }

    private fun initialTag(): String {
        val saved = prefs.getString(KEY_LANGUAGE, null)
        if (!saved.isNullOrBlank()) return normalizeTag(saved)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val appLocales = runCatching {
                app.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            if (appLocales != null && !appLocales.isEmpty) {
                return normalizeTag(appLocales[0]?.language)
            }
        }
        return LANG_ENGLISH
    }

    companion object {
        const val LANG_ENGLISH = "en"
        const val LANG_ARABIC = "ar"
        private const val FILE_NAME = "square_language"
        private const val KEY_LANGUAGE = "language"

        /** Normalizes any language tag to the two supported locales, defaulting to English. */
        fun normalizeTag(raw: String?): String =
            if (raw?.trim()?.lowercase(Locale.ROOT)?.startsWith(LANG_ARABIC) == true) {
                LANG_ARABIC
            } else {
                LANG_ENGLISH
            }
    }
}

/**
 * The languages Square supports, shown with native names and regional flags.
 *
 * Matches `res/xml/locales_config.xml`: English (default) and Arabic.
 */
val AppLanguages: List<Pair<String, String>> = listOf(
    LanguageStore.LANG_ENGLISH to "English \uD83C\uDDEC\uD83C\uDDE7",
    LanguageStore.LANG_ARABIC to "العربية \uD83C\uDDEA\uD83C\uDDEC",
)
