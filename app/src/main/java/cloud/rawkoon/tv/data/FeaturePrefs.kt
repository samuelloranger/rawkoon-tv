package cloud.rawkoon.tv.data

import android.content.Context
import java.util.Locale

/**
 * Settings added after the first release: the preferred audio language and the update channel.
 * Kept in their own object so the player and Settings can share them without the growing [Prefs]
 * object, and so the language matching stays pure and unit-tested.
 */
object FeaturePrefs {
    /** "auto": keep whatever the server and the file choose. */
    const val AUDIO_AUTO = "auto"

    /** The languages Settings offers, most likely first. */
    val AUDIO_LANGUAGES = listOf(
        "en", "fr", "ja", "es", "de", "it", "pt", "zh", "ko", "ru", "ar", "nl", "pl", "sv", "da", "tr", "hi", "uk", "he",
    )

    private const val AUDIO_LANGUAGE = "audio:language:"
    private const val RELEASE_CHANNEL = "update:channel"

    /** Stable updates follow tagged releases; beta also offers GitHub pre-releases. */
    enum class Channel(val key: String) {
        STABLE("stable"),
        BETA("beta"),
        ;

        companion object {
            fun of(key: String?) = entries.firstOrNull { it.key == key } ?: STABLE
        }
    }

    /** The profile's audio language: [AUDIO_AUTO] or an ISO 639-1 code. */
    fun audioLanguage(context: Context, profileId: String): String =
        Prefs.of(context).getString(AUDIO_LANGUAGE + profileId, AUDIO_AUTO) ?: AUDIO_AUTO

    fun setAudioLanguage(context: Context, profileId: String, code: String) =
        Prefs.of(context).edit().putString(AUDIO_LANGUAGE + profileId, code).apply()

    fun releaseChannel(context: Context): Channel =
        Channel.of(Prefs.of(context).getString(RELEASE_CHANNEL, null))

    fun setReleaseChannel(context: Context, channel: Channel) =
        Prefs.of(context).edit().putString(RELEASE_CHANNEL, channel.key).apply()

    /**
     * Whether an audio stream tagged [tag] ("fr", "fre", "fra", "fr-CA") is the language
     * [preference] asks for. [AUDIO_AUTO] matches everything.
     */
    fun audioMatches(preference: String, tag: String?): Boolean {
        if (preference == AUDIO_AUTO) return true
        val wanted = preference.lowercase(Locale.ROOT).substringBefore('-').trim()
        if (wanted.isEmpty()) return true
        val said = tag?.lowercase(Locale.ROOT)?.trim().orEmpty().substringBefore('-')
        if (said.isEmpty()) return false
        return said == wanted || said == ISO_639_2[wanted] || said in ALTERNATES[wanted].orEmpty()
    }

    /** A language's display name in the current locale, for the Settings choice. */
    fun displayLanguage(code: String): String =
        if (code == AUDIO_AUTO) "" else Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())

    /** ISO 639-1 → the ISO 639-2/B code Jellyfin and media files usually carry. */
    private val ISO_639_2 = mapOf(
        "en" to "eng", "fr" to "fre", "ja" to "jpn", "es" to "spa", "de" to "ger",
        "it" to "ita", "pt" to "por", "zh" to "chi", "ko" to "kor", "ru" to "rus",
        "ar" to "ara", "nl" to "dut", "pl" to "pol", "sv" to "swe", "da" to "dan",
        "tr" to "tur", "hi" to "hin", "uk" to "ukr", "he" to "heb",
    )

    /** The terminology (T) code beside the bibliographic (B) one, for the languages that differ. */
    private val ALTERNATES = mapOf(
        "fr" to setOf("fra"), "de" to setOf("deu"), "zh" to setOf("zho"), "nl" to setOf("nld"),
        "he" to setOf("iw"), "cs" to setOf("cze"), "el" to setOf("gre"), "ro" to setOf("rum"),
        "sk" to setOf("slo"), "sq" to setOf("alb"), "hy" to setOf("arm"), "ka" to setOf("geo"),
        "is" to setOf("ice"), "mk" to setOf("mac"), "ms" to setOf("may"), "fa" to setOf("per"),
        "my" to setOf("bur"), "yi" to setOf("yid"), "id" to setOf("in"),
    )
}
