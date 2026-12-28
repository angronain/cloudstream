package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities

/**
 * Which links the video chip can play. VLC 3 always decodes AV1 with the processor on a Mac, five to ten times the work of
 * the same video in H.264 or HEVC. So of two links of the same resolution, the one that says it is AV1 goes after the ones
 * that say they are in a format of the chip.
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
    fun first(links: List<ExtractorLink>, chip: Boolean = VideoDecoding.wantsChip): List<ExtractorLink> {
        if (!chip) return links
        val result = links.toMutableList()
        links.indices.filter { links[it].quality > 0 && links[it].quality != Qualities.Unknown.value }.groupBy { links[it].quality }.values.forEach { places ->
            // Links that do not say what they are keep their place, they may well be AV1 too
            val known = places.filter { onChip(links[it].name, links[it].url) != null }
            val (easy, hard) = known.map { links[it] }.partition { onChip(it.name, it.url) == true }
            known.zip(easy + hard).forEach { (place, link) -> result[place] = link }
        }
        return result
    }
}
