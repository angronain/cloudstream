package com.lagradost.cloudstream3.ui.player.source_priority

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities

/**
 * Cheap boxes often decode HEVC or AV1 with the processor only, which is too slow for a film. When a source has the
 * same resolution twice, the one that says it is in such a format goes after the others.
 */
object ChipDecoding {
    private val hevc = Regex("(?<![a-z0-9])(hevc|[xh][ .]?265)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val av1 = Regex("(?<![a-z0-9])av1(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val others = Regex("(?<![a-z0-9])(avc|[xh][ .]?264|vp9)(?![a-z0-9])", RegexOption.IGNORE_CASE)

    /** HEVC or AV1 if the name of the link or its file says so, null if it is something else or not known */
    fun heavyFormat(name: String, url: String): String? {
        val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        for (text in arrayOf(name, file)) {
            val found = listOfNotNull(
                MimeTypes.VIDEO_H265.takeIf { hevc.containsMatchIn(text) },
                MimeTypes.VIDEO_AV1.takeIf { av1.containsMatchIn(text) },
                "".takeIf { others.containsMatchIn(text) },
            )
            // More than one format in a name says nothing about this link
            if (found.isNotEmpty()) return found.singleOrNull()?.ifEmpty { null }
        }
        return null
    }

    /**
     * Moves the links that are [slow] behind the others of the same [priority] and [resolution] (null if it is not
     * known). [sorted] is in order of priority. Everything else stays where it is, so what the person set always wins.
     */
    fun <T> chipFirst(
        sorted: List<T>,
        priority: (T) -> Int,
        resolution: (T) -> Int?,
        slow: (T) -> Boolean
    ): List<T> {
        val result = sorted.toMutableList()
        sorted.indices
            .filter { resolution(sorted[it]) != null }
            .groupBy { priority(sorted[it]) to resolution(sorted[it]) }
            .values
            .filter { it.size > 1 }
            .forEach { places ->
                val (last, first) = places.map { sorted[it] }.partition(slow)
                places.zip(first + last).forEach { (place, link) -> result[place] = link }
            }
        return result
    }

    fun knownResolution(link: ExtractorLink?): Int? =
        link?.quality?.takeIf { it > 0 && it != Qualities.Unknown.value }

    /** If this link is in a format that this device only decodes with the processor, false when in doubt */
    @OptIn(UnstableApi::class)
    fun isSlow(link: ExtractorLink?): Boolean {
        val format = heavyFormat(link?.name ?: return false, link.url) ?: return false
        return try {
            // The player asks for the same list later, media3 keeps it
            MediaCodecUtil.getDecoderInfos(format, false, false).none { it.hardwareAccelerated }
        } catch (_: Throwable) {
            false
        }
    }
}
