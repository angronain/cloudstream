package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities

/**
 * Which links the video chip can play. VLC 3 always decodes AV1 with the processor on a Mac, five to ten times the work of
 * the same video in H.264 or HEVC. So of links of the same resolution, those that say they are AV1 go before or after the
 * ones that say they are in a format of the chip, see [Av1First]. Without a choice they go after, as for downloads: when
 * a file turns out to be too much, there is no other link to go on with.
 */
internal object ChipFormats {
    private val av1 = word("av1|av01")
    private val hevc = word("hevc|[xh][ .]?265")
    private val h264 = word("avc|[xh][ .]?264")
    private val vp9 = word("vp9")
    private val tenBit = word("hi10p?|10[ .-]?bits?")

    private fun word(text: String) = Regex("(?<![a-z0-9])($text)(?![a-z0-9])", RegexOption.IGNORE_CASE)

    /** True for formats the chip decodes, false for AV1, null for others and when nothing or several are named */
    fun onChip(name: String, url: String): Boolean? {
        val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        for (text in listOf(name, file)) {
            val found = listOf(av1, hevc, h264, vp9).filter { it.containsMatchIn(text) }
            if (found.isEmpty()) continue
            return when (found.singleOrNull()) {
                av1 -> false
                hevc -> true
                // No chip takes H.264 in 10 bit
                h264 -> true.takeUnless { tenBit.containsMatchIn(name) || tenBit.containsMatchIn(file) }
                else -> null
            }
        }
        return null
    }

    /** [links] in the same order, but for the AV1 ones that share their resolution with one the [chip] can decode */
    fun first(links: List<ExtractorLink>, chip: Boolean = VideoDecoding.wantsChip, av1First: Boolean = false): List<ExtractorLink> {
        if (!chip && !av1First) return links
        fun place(link: ExtractorLink) = if (onChip(link.name, link.url) == true) 1 else if (av1First) 0 else 2
        val result = links.toMutableList()
        links.indices.filter { links[it].quality > 0 && links[it].quality != Qualities.Unknown.value }.groupBy { links[it].quality }.values.forEach { places ->
            // Links that do not say what they are keep their place, they may well be AV1 too
            val known = places.filter { onChip(links[it].name, links[it].url) != null }
            known.zip(known.map { links[it] }.sortedBy(::place)).forEach { (place, link) -> result[place] = link }
        }
        return result
    }
}
