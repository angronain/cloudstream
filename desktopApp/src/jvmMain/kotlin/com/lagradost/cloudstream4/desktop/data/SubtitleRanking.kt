package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLDecoder

/**
 * Orders subtitles for the automatic pick. Files made for the release that is playing come first, their timing fits:
 * a BluRay and a TV recording of the same episode start at different times.
 */
object SubtitleRanking {
    private enum class Source(pattern: String) {
        Web("""web(?:[ ._-]?(?:dl|rip|hd))?|amzn|nf|dsnp|hmax|atvp|hulu|pcok"""),
        BluRay("""blu[ ._-]?ray|bd[ ._-]?rip|br[ ._-]?rip|bd[ ._-]?remux|bd|remux"""),
        Hdtv("""hdtv(?:rip)?|pdtv|tv[ ._-]?rip|dsr"""),
        Dvd("""dvd(?:[ ._-]?(?:rip|scr))?"""),
        Cam("""(?:hd)?cam(?:rip)?|telesync|hdts""");

        val regex = Regex("""(?i)(?<![a-z0-9])(?:$pattern)(?![a-z0-9])""")
    }

    private val resolution = Regex("""(?i)(?<!\d)(2160|1440|1080|720|576|480)[pi]|(?<![a-z0-9])(4k|uhd)(?![a-z0-9])""")
    /** The group is after the last dash, "Show.S01E01.1080p.WEB-DL.H264-NTb.mkv" */
    private val group = Regex("""-([A-Za-z][A-Za-z0-9]{1,15})(?=$|\s|[\[\](){}|]|\.(?:mkv|mp4|avi|m4v|srt|ass|vtt)(?![A-Za-z0-9]))""")
    private val notGroups = setOf("dl", "rip", "ray", "hd", "hdr", "sdr", "ma", "dts", "sub", "dub", "subs", "dual", "multi", "english")

    /** What is known about a release from the names it goes by */
    data class Release(val text: String, val quality: Int? = null) {
        private val sources = Source.entries.filter { it.regex.containsMatchIn(text) }
        private val words = text.lowercase().split(Regex("[^a-z0-9]+")).toSet()
        private val group = SubtitleRanking.group.findAll(text).map { it.groupValues[1].lowercase() }.lastOrNull { it !in notGroups }
        private val resolution = quality?.takeIf { it > 0 }
            ?: SubtitleRanking.resolution.find(text)?.let { it.groupValues[1].toIntOrNull() ?: 2160 }

        /** How well a subtitle made for [subtitle] fits: the same group above the same source, another source below unknown */
        fun fit(subtitle: Release): Int {
            val sameGroup = group != null && group in subtitle.words
            val source = when {
                sources.isEmpty() || subtitle.sources.isEmpty() -> 0
                sources.any { it in subtitle.sources } -> 1
                else -> -1
            }
            return (if (sameGroup) 2 else 0) + source
        }

        fun sameResolution(subtitle: Release): Boolean = resolution != null && resolution == subtitle.resolution
    }

    /** The playing link's names: what the extension calls it and the file it points to */
    fun release(link: ExtractorLink): Release = release(link.name, link.url, link.quality)

    fun release(name: String, url: String, quality: Int): Release {
        val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(file, Charsets.UTF_8) }.getOrDefault(file)
        return Release("$name $decoded", quality)
    }

    /**
     * Sites without a daily download limit first, for files that fit as well. Addic7ed is last whatever it has,
     * it allows the fewest downloads.
     */
    private val sites = listOf("SubDL", "SubSource", "OpenSubtitles")

    private fun site(provider: String) = sites.indexOf(provider).let { if (it < 0) sites.size else it }

    /** Best first. The resolution is only a hint, it says little about the timing */
    fun sort(found: List<OnlineSubtitle>, playing: Release?): List<OnlineSubtitle> = found
        .map { it to Release(it.release) }
        .sortedWith(
            compareBy(
                { (subtitle, _) -> subtitle.provider == "Addic7ed" },
                { (_, release) -> -(playing?.fit(release) ?: 0) },
                { (subtitle, _) -> subtitle.hearingImpaired },
                { (subtitle, _) -> site(subtitle.provider) },
                { (_, release) -> playing?.sameResolution(release) != true },
                { (subtitle, _) -> -(subtitle.downloads ?: 0) },
            )
        )
        .map { it.first }

    /**
     * Up to [max] downloads to try in order, moving on to the next site when [failures] says one failed twice:
     * a site over its limit refuses every file.
     */
    fun worthTrying(sorted: List<OnlineSubtitle>, max: Int, failures: Map<String, Int>): Sequence<OnlineSubtitle> =
        sorted.asSequence().filter { (failures[it.provider] ?: 0) < 2 }.take(max)
}
