package com.lagradost.cloudstream3.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.Decoder
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.SubtitleDecoder
import androidx.media3.extractor.text.SubtitleOutputBuffer
import androidx.media3.extractor.text.SubtitleParser
import java.util.concurrent.Executor
import kotlin.math.floor

/** Where the cues of a subtitle are shown: a cue at t in the file is shown at t * [scale] - [offsetMs], as [CustomDecoder] does it */
data class SubtitleShift(val offsetMs: Long, val scale: Double = 1.0) {
    fun toVideoUs(fileUs: Long): Long =
        if (scale == 1.0) fileUs - offsetMs * 1000 else floor(fileUs * scale).toLong() - offsetMs * 1000

    /** The time in the file of what is shown at [videoUs] */
    fun toFileUs(videoUs: Long): Long =
        if (scale == 1.0) videoUs + offsetMs * 1000 else floor((videoUs + offsetMs * 1000) / scale).toLong()

    companion object {
        /** How subtitles are to be shown now */
        val current: SubtitleShift get() = SubtitleShift(CustomDecoder.subtitleOffset, CustomDecoder.subtitleScale)
    }
}

/** Gives cues the times they are to be shown at, not the ones in the file */
@OptIn(UnstableApi::class)
interface ShiftingSubtitleParser : SubtitleParser {
    /** What the times of the last parsed subtitle were moved by */
    val parsedShift: SubtitleShift
}

/** [subtitle], whose times were already moved by [from], moved by [to] instead */
@OptIn(UnstableApi::class)
class RetimedSubtitle(private val subtitle: Subtitle, private val from: SubtitleShift, private val to: SubtitleShift) : Subtitle {
    private val exact = from.scale == to.scale

    private fun toInner(timeUs: Long): Long =
        if (exact) timeUs + (to.offsetMs - from.offsetMs) * 1000 else from.toVideoUs(to.toFileUs(timeUs))

    // A little late when rounding is involved, the cues asked for at the time of an event have to be the ones it starts
    private fun toOuter(timeUs: Long): Long =
        if (exact) timeUs + (from.offsetMs - to.offsetMs) * 1000 else to.toVideoUs(from.toFileUs(timeUs)) + ROUNDING_US

    override fun getEventTimeCount(): Int = subtitle.eventTimeCount
    override fun getEventTime(index: Int): Long = toOuter(subtitle.getEventTime(index))
    override fun getCues(timeUs: Long): List<Cue> = subtitle.getCues(toInner(timeUs))

    override fun getNextEventTimeIndex(timeUs: Long): Int {
        var index = subtitle.getNextEventTimeIndex(toInner(timeUs))
        // Agree with getEventTime about the event of right now
        if (!exact && index > 0 && getEventTime(index - 1) > timeUs) index--
        return index
    }

    private companion object {
        const val ROUNDING_US = 8L
    }
}

/**
 * Hands out the subtitle it decoded last again with other times, so that a new offset shows without seeking, which
 * would interrupt the audio. Everything here runs on the playback thread.
 */
@OptIn(UnstableApi::class)
class RetimingSubtitleDecoder(private val decoder: DelegatingSubtitleDecoder) : SubtitleDecoder by decoder {
    private class Shown(val timeUs: Long, val offsetUs: Long, val subtitle: Subtitle, val shift: SubtitleShift)

    private class Buffer : SubtitleOutputBuffer() {
        override fun release() = clear()
    }

    /** What the renderer was given since it last started over */
    private var shown: Shown? = null
    private var retiming = false
    private var again = false

    override fun setCallback(callback: Decoder.Callback, executor: Executor) = decoder.setCallback(callback, executor)

    private fun buffer(shown: Shown) = Buffer().apply {
        setContent(shown.timeUs, RetimedSubtitle(shown.subtitle, shown.shift, SubtitleShift.current), shown.offsetUs)
    }

    override fun dequeueOutputBuffer(): SubtitleOutputBuffer? {
        shown?.takeIf { again }?.let {
            again = false
            return buffer(it)
        }
        val output = decoder.dequeueOutputBuffer() ?: return null
        val (subtitle, shift) = decoder.lastDecoded ?: return output
        if (output.isEndOfStream || output.eventTimeCount == 0 || output.eventTimeCount != subtitle.eventTimeCount) return output
        val decoded = Shown(output.timeUs, output.getEventTime(0) - subtitle.getEventTime(0), subtitle, shift)
        shown = decoded
        if (shift == SubtitleShift.current) return output
        // The offset changed while it was decoded
        output.release()
        return buffer(decoded)
    }

    override fun flush() {
        decoder.flush()
        again = retiming
        if (!retiming) shown = null
    }

    override fun release() {
        shown = null
        decoder.release()
    }

    /** Makes [renderer] show the subtitle with the current offset, one not decoded yet will be anyway */
    fun retime(renderer: TextRenderer) {
        if (shown == null) return
        retiming = true
        try {
            // The position is only used to skip samples decoded too early, which subtitles never are
            renderer.resetPosition(0, false)
        } finally {
            retiming = false
        }
    }
}
