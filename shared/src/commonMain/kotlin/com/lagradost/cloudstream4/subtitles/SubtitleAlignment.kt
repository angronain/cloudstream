package com.lagradost.cloudstream4.subtitles

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One stretch of the video's audio: how likely someone speaks in each frame of [SubtitleAlignment.FRAME_MS] */
class SpeechClip(val startMs: Long, val speech: FloatArray)

/**
 * Lines up subtitle cues with the speech of a video, like ffsubsync: the delay where the most lines are shown while
 * someone speaks and start when someone starts to speak wins, if it stands out. Only the maths, without how the audio
 * is obtained, so every platform uses the same.
 */
object SubtitleAlignment {
    /** Mono samples per second of the audio this works on */
    const val RATE = 16_000
    const val FRAME_MS = 10
    const val CLIP_MS = 80_000L

    /** Subtitles with fewer lines are not worth lining up */
    const val MIN_CUES = 20

    /** How much a delay has to stand out, Silero stands out far more than loudness does when it is right */
    const val SILERO_CONFIDENCE = 5.0
    const val LOUDNESS_CONFIDENCE = 4.0

    private const val MAX_SHIFT_MS = 60_000
    private const val SHIFT = MAX_SHIFT_MS / FRAME_MS

    /** Subtitles made for a PAL, film or NTSC release drift against the others by these factors */
    val scales = listOf(1.0, 25 / 23.976, 23.976 / 25, 24 / 23.976, 23.976 / 24, 25.0 / 24, 24.0 / 25)

    /** Whether a clip is long enough to tell anything, clips are cut short where the audio stops */
    fun isLongEnough(samples: ShortArray): Boolean = samples.size >= RATE * 30

    /** Loudness of the voice band, 300 Hz to 3 kHz, from 0 for the quiet parts of the clip to 1 for the loud ones */
    fun voiceBandLevel(samples: ShortArray): FloatArray? {
        if (!isLongEnough(samples)) return null
        val frame = RATE * FRAME_MS / 1000
        val frames = samples.size / frame
        val energy = FloatArray(frames)
        // Two band-pass biquads one after the other
        val w = 2 * PI * 949 / RATE
        val alpha = sin(w) / (2 * 0.35)
        val a0 = 1 + alpha
        val b0 = alpha / a0
        val a1 = -2 * cos(w) / a0
        val a2 = (1 - alpha) / a0
        val state = DoubleArray(8)
        fun stage(x: Double, at: Int): Double {
            val y = b0 * x - b0 * state[at + 1] - a1 * state[at + 2] - a2 * state[at + 3]
            state[at + 1] = state[at]
            state[at] = x
            state[at + 3] = state[at + 2]
            state[at + 2] = y
            return y
        }
        for (f in 0 until frames) {
            var sum = 0.0
            for (i in f * frame until (f + 1) * frame) {
                val y = stage(stage(samples[i] / 32768.0, 0), 4)
                sum += y * y
            }
            energy[f] = ln(sum / frame + 1e-10).toFloat()
        }
        val sorted = energy.sortedArray()
        val quiet = sorted[(sorted.size * 0.2).toInt()]
        val loud = sorted[(sorted.size * 0.95).toInt()]
        if (loud - quiet < 0.5f) return null
        return FloatArray(frames) { ((energy[it] - quiet) / (loud - quiet)).coerceIn(0f, 1f) }
    }

    /** Where in a clip [speech] lines up best with [cues] slowed down by [scale]: the delay and how much it stands out */
    private fun align(clip: SpeechClip, cues: List<LongRange>, scale: Double): Pair<Long, Double> {
        val n = clip.speech.size
        // Speaking or not, and the moments speech starts
        val talking = DoubleArray(n) { if (clip.speech[it] > 0.5f) 1.0 else -1.0 }
        val smooth = DoubleArray(n) { i -> (max(0, i - 2)..minOf(n - 1, i + 2)).sumOf { clip.speech[it].toDouble() } / 5 }
        val onsets = DoubleArray(n) { i -> if (i == 0) 0.0 else max(0.0, smooth[i] - smooth[i - 1]) }
        center(talking)
        center(onsets)
        // Cue coverage and cue starts around the clip, wide enough for every delay tried
        val span = n + 2 * SHIFT
        val shown = DoubleArray(span)
        val starts = DoubleArray(span)
        val firstMs = clip.startMs - MAX_SHIFT_MS
        for (cue in cues) {
            val from = ((cue.first * scale - firstMs) / FRAME_MS).toInt()
            val to = ((cue.last * scale - firstMs) / FRAME_MS).toInt()
            if (to < 0 || from >= span) continue
            for (i in max(0, from) until minOf(span, to)) shown[i] = 1.0
            for (i in max(0, from - 10) until minOf(span, from + 10)) starts[i] = 1.0
        }
        // A delay d shows the cue that starts at t at t + d, so frame i of the clip meets the cues at i - d
        val combined = standardized(correlate(shown, talking)).also { other ->
            val second = standardized(correlate(starts, onsets))
            for (k in other.indices) other[k] += second[k]
        }
        val best = combined.indices.maxBy { combined[it] }
        val confidence = standardized(combined)[best]
        return (SHIFT - best).toLong() * FRAME_MS to confidence
    }

    private fun center(values: DoubleArray) {
        val mean = values.average()
        for (i in values.indices) values[i] -= mean
    }

    private fun standardized(values: DoubleArray): DoubleArray {
        val mean = values.average()
        val deviation = sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size).takeIf { it > 0 } ?: 1.0
        return DoubleArray(values.size) { (values[it] - mean) / deviation }
    }

    /** result[k] = sum of wide[k + i] * narrow[i], for every k where narrow fits in wide, through an FFT */
    private fun correlate(wide: DoubleArray, narrow: DoubleArray): DoubleArray {
        var size = 1
        while (size < wide.size) size = size shl 1
        val aRe = wide.copyOf(size)
        val aIm = DoubleArray(size)
        val bRe = narrow.copyOf(size)
        val bIm = DoubleArray(size)
        fft(aRe, aIm, false)
        fft(bRe, bIm, false)
        for (i in 0 until size) {
            // a times the conjugate of b
            val re = aRe[i] * bRe[i] + aIm[i] * bIm[i]
            val im = aIm[i] * bRe[i] - aRe[i] * bIm[i]
            aRe[i] = re
            aIm[i] = im
        }
        fft(aRe, aIm, true)
        return DoubleArray(wide.size - narrow.size + 1) { aRe[it] / size }
    }

    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var length = 2
        while (length <= n) {
            val angle = 2 * PI / length * if (inverse) 1 else -1
            val wRe = cos(angle)
            val wIm = sin(angle)
            for (i in 0 until n step length) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until length / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + length / 2] * curRe - im[i + k + length / 2] * curIm
                    val vIm = re[i + k + length / 2] * curIm + im[i + k + length / 2] * curRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + length / 2] = uRe - vRe
                    im[i + k + length / 2] = uIm - vIm
                    val next = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = next
                }
            }
            length = length shl 1
        }
    }

    /** The delay where a clip lines up, null unless it stands out and the clip's two halves find it on their own */
    fun checked(clip: SpeechClip, cues: List<LongRange>, scale: Double, minConfidence: Double): Pair<Long, Double>? {
        val found = align(clip, cues, scale)
        if (found.second < minConfidence) return null
        val half = clip.speech.size / 2
        val halves = listOf(
            SpeechClip(clip.startMs, clip.speech.copyOfRange(0, half)),
            SpeechClip(clip.startMs + half * FRAME_MS.toLong(), clip.speech.copyOfRange(half, clip.speech.size)),
        )
        return found.takeIf { halves.all { abs(align(it, cues, scale).first - found.first) <= 300 } }
    }

    private fun median(values: List<Long>) = values.sorted()[values.size / 2]

    private fun agree(delays: List<Long>): Boolean {
        val middle = median(delays)
        return delays.all { abs(it - middle) <= 300 }
    }

    /** The frame rate difference that makes at least three clips agree on one delay, null when none does */
    fun rescaled(clips: List<SpeechClip>, cues: List<LongRange>, minConfidence: Double, except: Double = 1.0): SubtitleTiming? =
        scales.filter { it != except }.firstNotNullOfOrNull { scale ->
            clips.mapNotNull { checked(it, cues, scale, minConfidence)?.first }
                .takeIf { it.size >= 3 && agree(it) }
                ?.let { SubtitleTiming(median(it), scale) }
        }

    /** One delay when the clips agree on it, else a frame rate that makes them agree, else a delay that varies */
    fun bestTiming(clips: List<SpeechClip>, cues: List<LongRange>, minConfidence: Double, log: (String) -> Unit = {}): SubtitleTiming? {
        val same = clips.mapNotNull { clip -> checked(clip, cues, 1.0, minConfidence)?.let { clip to it } }
        log("clips say ${same.joinToString { "${it.second.first}ms at ${it.first.startMs / 1000}s (${(it.second.second * 10).roundToInt() / 10.0})" }}")
        val delays = same.map { it.second.first }
        if (same.size >= 2 && agree(delays)) return SubtitleTiming(median(delays))
        // A large frame rate difference drifts too much within a clip for any to line up as it is
        rescaled(clips, cues, minConfidence)?.let {
            log("made for another frame rate, speed ${(it.scale * 10_000).roundToInt() / 10_000.0}")
            return it
        }
        if (same.isEmpty()) return null
        log("the delay changes along the video, following it")
        return SubtitleTiming(median(delays), varies = true)
    }
}
