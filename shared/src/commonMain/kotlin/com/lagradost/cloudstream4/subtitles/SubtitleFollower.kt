package com.lagradost.cloudstream4.subtitles

import kotlin.math.abs

/**
 * Keeps a subtitle lined up with a video that is only heard as it plays, one clip after the other. A clip that
 * clearly lines up moves the subtitle at once, a doubtful one or a long way has to be confirmed by a second clip, as
 * about one in 300 clips of unrelated speech lines up by chance. Clips that do not line up at
 * the current speed are kept to find out whether the subtitle was made for another frame rate.
 */
class SubtitleFollower(
    private val cues: List<LongRange>,
    /** How the subtitle is shown now */
    timing: SubtitleTiming = SubtitleTiming(0),
) {
    var timing = timing
        private set

    /** A move waiting for a second clip to agree */
    private var candidate: Long? = null
    private val unmatched = ArrayDeque<SpeechClip>()
    private var misses = 0

    val lines: Int get() = cues.size

    /** How long to wait before gathering the next clip */
    val waitMs: Long
        get() = when {
            misses > MAX_MISSES -> 120_000
            // Nothing found yet, songs and silent scenes do not tell anything
            misses > 0 || candidate != null -> 0
            else -> 60_000
        }

    /** The timing to show the subtitle with from now on, null to leave it as it is */
    fun next(clip: SpeechClip, minConfidence: Double): SubtitleTiming? {
        val found = SubtitleAlignment.checked(clip, cues, timing.scale, minConfidence)
        if (found == null) {
            misses++
            if (misses > MAX_MISSES) candidate = null
            unmatched.addLast(clip)
            if (unmatched.size > 3) unmatched.removeFirst()
            if (unmatched.size < 3) return null
            val rescaled = SubtitleAlignment.rescaled(unmatched, cues, minConfidence, except = timing.scale) ?: return null
            return apply(rescaled)
        }
        val (delay, confidence) = found
        misses = 0
        unmatched.clear()
        val change = abs(delay - timing.delayMs)
        val clear = confidence >= minConfidence + CLEAR_MARGIN && change <= LONG_CHANGE_MS
        val confirmed = candidate?.let { abs(it - delay) <= 300 } ?: false
        return when {
            change < MIN_CHANGE_MS -> {
                candidate = null
                null
            }
            clear || confirmed -> apply(timing.copy(delayMs = delay))
            else -> {
                candidate = delay
                null
            }
        }
    }

    private fun apply(new: SubtitleTiming): SubtitleTiming {
        misses = 0
        unmatched.clear()
        candidate = null
        timing = new
        return new
    }

    companion object {
        /** Smaller changes are not seen, and measured differently from one clip to the next */
        const val MIN_CHANGE_MS = 150L
        const val LONG_CHANGE_MS = 10_000L
        const val CLEAR_MARGIN = 2.0
        const val MAX_MISSES = 5
    }
}
