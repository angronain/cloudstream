package com.lagradost.cloudstream4.desktop.player.translate

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.subtitleLanguages

/** Which subtitle to translate from, and into what */
internal object TranslationSource {
    /** Only signs and songs, or what is said in a foreign language */
    private val PARTIAL = Regex("""(?i)\b(forced|signs?|songs?)\b""")
    private val DESCRIBED = Regex("""(?i)\b(sdh|cc|hi)\b|hearing""")

    /** Fewer lines than this are not what is said in a film or an episode */
    const val MIN_LINES = 20

    /**
     * The files worth translating to [language], best first: in the [original] language, where nothing was lost yet, then
     * in English, which most translations are made from anyway, then in any other language.
     */
    fun order(subtitles: List<SubtitleFile>, language: String, original: String?): List<SubtitleFile> {
        fun isIn(code: String, subtitle: SubtitleFile) = SubtitleLanguage.matches(code, subtitle.lang, subtitle.langTag)
        return subtitles.filterNot { isIn(language, it) }.sortedWith(
            compareBy(
                { PARTIAL.containsMatchIn(it.lang) },
                {
                    when {
                        original != null && isIn(original, it) -> 0
                        isIn("en", it) -> 1
                        else -> 2
                    }
                },
                { DESCRIBED.containsMatchIn(it.lang) },
            )
        )
    }

    /** Whether one of [order] is in a language that is better than what the subtitle sites may have */
    fun isGood(subtitle: SubtitleFile, original: String?): Boolean =
        !PARTIAL.containsMatchIn(subtitle.lang) && listOfNotNull(original, "en").any { SubtitleLanguage.matches(it, subtitle.lang, subtitle.langTag) }

    /** What to ask the subtitle sites for when there is no file, in this order */
    fun languagesToSearch(language: String, original: String?): List<String> =
        listOfNotNull(original, "en").distinct().filter { it.substringBefore('-') != language.substringBefore('-') }

    /** The code the app has for TMDB's [language], like "zh-cn" for "zh" and also for "cn", which is how TMDB says Cantonese */
    fun original(language: String?, type: TvType?): String? {
        val code = when (language) {
            null -> if (type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)) "ja" else return null
            "cn" -> "zh"
            else -> language
        }
        return subtitleLanguages.firstOrNull { it.first.substringBefore('-') == code }?.first ?: code
    }

    /**
     * The languages to offer a translation to, of those that are [wanted]. None the model does not know, or that has a
     * real subtitle, which is always better.
     */
    fun offered(wanted: List<String?>, hasReal: (String) -> Boolean): List<String> =
        wanted.filterNot { it.isNullOrEmpty() }.filterNotNull().distinctBy { it.substringBefore('-') }
            .filter { TargetLanguage.of(it) != null && !hasReal(it) }
}
