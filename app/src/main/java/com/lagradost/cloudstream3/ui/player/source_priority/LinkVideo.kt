package com.lagradost.cloudstream3.ui.player.source_priority

import androidx.media3.common.MimeTypes
import com.lagradost.cloudstream3.utils.ExtractorLinkType

/** What a link says about its video. Whatever it does not say is empty or null, or false for [tenBit]. */
data class LinkVideo(
    /** More than one when the name is not clear about it */
    val formats: Set<String> = emptySet(),
    val tenBit: Boolean = false,
    val height: Int? = null,
    val frameRate: Double? = null,
) {
    /** A chip of the device that decodes one format */
    interface Chip {
        /** Null if the device does not say it */
        val tenBit: Boolean?
        fun canDecode(width: Int, height: Int, frameRate: Double?): Boolean
    }

    /**
     * True only if it is certain that none of the [chips] decodes this. Those of a format are null if the device does
     * not tell. All formats are looked at when the link names none, so that 4K is known to be too much for a chip that
     * ends at 1080p.
     */
    fun isOnlyForProcessor(chips: (format: String) -> List<Chip>?): Boolean {
        if (formats.isEmpty() && !tenBit && height == null) return false
        return formats.ifEmpty { ALL }.all { format ->
            chips(format)?.none(::fits) ?: false
        }
    }

    private fun fits(chip: Chip): Boolean {
        if (tenBit && chip.tenBit == false) return false
        // Small videos are left out, some chips have a smallest size too
        if (height == null || height < 720) return true
        // Films are often wider than the screen, their picture is less high than the resolution says
        val width = height * 16 / 9
        return chip.canDecode(width, width * 5 / 12, frameRate)
    }

    companion object {
        private val ALL =
            setOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1, MimeTypes.VIDEO_VP9)

        private fun word(pattern: String) =
            Regex("(?<![a-z0-9])(?:$pattern)(?![a-z0-9])", RegexOption.IGNORE_CASE)

        private val names = mapOf(
            MimeTypes.VIDEO_H265 to word("hevc|[xh][ .]?265"),
            MimeTypes.VIDEO_AV1 to word("av1"),
            // Hi10P is H.264 with 10 bits
            MimeTypes.VIDEO_H264 to word("avc|[xh][ .]?264|hi10p?"),
            MimeTypes.VIDEO_VP9 to word("vp9"),
        )
        private val tenBits = word("10[ .-]?bits?|hi10p?|main[ .]?10")
        private val eightBits = word("8[ .-]?bits?")
        private val hdr = word("hdr(?:10)?(?:\\+|plus)?|dv|dovi|dolby[ .-]?vision")
        private val sdr = word("sdr")
        private val rate = word("(?:\\d{3,4}p[ .]?)?(\\d{2,3}(?:\\.\\d{1,3})?)[ .]?fps|\\d{3,4}p(50|60)")

        /** Reads the [name] of a link and its file in [url]. [resolution] is null if it is not known. */
        fun read(name: String, url: String, resolution: Int?, type: ExtractorLinkType): LinkVideo {
            val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            val texts = listOf(name, file)
            fun Regex.isFound() = texts.any { containsMatchIn(it) }

            // The name of the link says it better than the file
            val formats = texts.map { text -> names.filterValues { it.containsMatchIn(text) }.keys }
                .firstOrNull { it.isNotEmpty() }.orEmpty()

            val tenBit = !eightBits.isFound() && (tenBits.isFound() || (hdr.isFound() && !sdr.isFound()))

            // These have the video in several sizes and maybe formats, the player takes one that the device can do
            if (type == ExtractorLinkType.M3U8 || type == ExtractorLinkType.DASH) {
                return if (formats.isEmpty()) LinkVideo() else LinkVideo(formats, tenBit)
            }

            val rates = texts.flatMap { rate.findAll(it) }
                .mapNotNull { found -> found.groupValues.drop(1).firstNotNullOfOrNull { it.toDoubleOrNull() } }
            return LinkVideo(
                formats, tenBit, resolution,
                rates.distinct().singleOrNull()?.takeIf { it in 20.0..120.0 }
            )
        }
    }
}
