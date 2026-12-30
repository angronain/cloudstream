package com.lagradost.cloudstream3.ui.player.source_priority

import android.media.MediaCodecInfo.CodecProfileLevel
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import java.util.concurrent.ConcurrentHashMap

/**
 * Cheap boxes decode some videos with the processor only, which is often too slow for a film. When a source has the
 * same resolution twice, the one that says it is such a video goes after the others, and the list of links says it.
 */
object ChipDecoding {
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

    @OptIn(UnstableApi::class)
    private class DeviceChip(private val info: MediaCodecInfo) : LinkVideo.Chip {
        override val tenBit = info.profileLevels.map { it.profile }.takeIf { it.isNotEmpty() }
            ?.any { it in tenBitProfiles[info.mimeType].orEmpty() }

        override fun canDecode(width: Int, height: Int, frameRate: Double?) =
            info.isVideoSizeAndRateSupportedV21(width, height, frameRate ?: Format.NO_VALUE.toDouble())
    }

    private val tenBitProfiles = mapOf(
        MimeTypes.VIDEO_H264 to setOf(CodecProfileLevel.AVCProfileHigh10),
        MimeTypes.VIDEO_H265 to setOf(
            CodecProfileLevel.HEVCProfileMain10,
            CodecProfileLevel.HEVCProfileMain10HDR10,
            CodecProfileLevel.HEVCProfileMain10HDR10Plus,
        ),
        MimeTypes.VIDEO_AV1 to setOf(
            CodecProfileLevel.AV1ProfileMain10,
            CodecProfileLevel.AV1ProfileMain10HDR10,
            CodecProfileLevel.AV1ProfileMain10HDR10Plus,
        ),
        MimeTypes.VIDEO_VP9 to setOf(
            CodecProfileLevel.VP9Profile2,
            CodecProfileLevel.VP9Profile3,
            CodecProfileLevel.VP9Profile2HDR,
            CodecProfileLevel.VP9Profile3HDR,
            CodecProfileLevel.VP9Profile2HDR10Plus,
            CodecProfileLevel.VP9Profile3HDR10Plus,
        ),
    )

    private val chips = ConcurrentHashMap<String, List<LinkVideo.Chip>>()

    /** Null if Android does not tell, it is asked again then */
    @OptIn(UnstableApi::class)
    private fun chipsFor(format: String): List<LinkVideo.Chip>? = chips[format] ?: try {
        MediaCodecUtil.getDecoderInfos(format, false, false)
            .filter { it.hardwareAccelerated }
            .map(::DeviceChip)
            .also { chips[format] = it }
    } catch (_: Throwable) {
        null
    }

    /** Asks for all chips once. The first time takes a while on a slow box, so not on the main thread. */
    fun prepare() = LinkVideo.ALL.forEach(::chipsFor)

    /** The answers, as a list of links is sorted often and mostly has the same few kinds of video */
    private val answers = ConcurrentHashMap<LinkVideo, Boolean>()

    /** If this link says that it is a video that this device only decodes with the processor, false when in doubt */
    fun isSlow(link: ExtractorLink?): Boolean {
        val video = LinkVideo.read(link?.name ?: return false, link.url, knownResolution(link), link.type)
        return answers[video] ?: try {
            video.isOnlyForProcessor(::chipsFor).also { answers[video] = it }
        } catch (_: Throwable) {
            false
        }
    }

    /** What was found out by playing, by the address of the link. Only kept while the app runs. */
    private val played = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Boolean>?) = size > 100
    }

    /** The player found this [format] in the [link], which is better to know than what its name says */
    @OptIn(UnstableApi::class)
    fun onPlayed(link: ExtractorLink?, format: Format) {
        val url = link?.url?.ifBlank { null } ?: return
        val context = CloudStreamApp.context ?: return
        val slow = try {
            MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, format, false, false)
                .filter { it.hardwareAccelerated }
                // Dolby Vision is often shown by the chip for HEVC, which does not know the name of the format
                .none { format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || it.isFormatSupported(context, format) }
        } catch (_: Throwable) {
            return
        }
        synchronized(played) { played[url] = slow }
    }

    /**
     * For the list of links. The order goes by [isSlow] alone, or a link would move while it plays and the
     * next one to try would be another.
     */
    fun mayStutter(link: ExtractorLink?): Boolean =
        synchronized(played) { played[link?.url] } ?: isSlow(link)
}
