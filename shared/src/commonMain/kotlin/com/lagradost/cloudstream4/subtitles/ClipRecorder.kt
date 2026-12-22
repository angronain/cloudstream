package com.lagradost.cloudstream4.subtitles

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Gathers one clip of the audio being played as 16 kHz mono, starting over whenever the audio jumps. All memory is
 * taken up front and nothing is allocated while recording, as this runs on the thread that feeds the speakers.
 * Not thread safe.
 */
class ClipRecorder(clipMs: Long = SubtitleAlignment.CLIP_MS) {
    val samples = ShortArray((clipMs * SubtitleAlignment.RATE / 1000).toInt())

    /** Where in the video the clip starts */
    var startMs = 0L
        private set
    private var size = 0
    val isFull: Boolean get() = size == samples.size
    val recordedMs: Long get() = size * 1000L / SubtitleAlignment.RATE

    private var inputRate = 0
    private var startUs = 0L

    /** Input samples taken since the start, and the place among them of the next sample to write */
    private var taken = 0L
    private var next = 0.0
    private var previous = 0.0

    // Low-pass at 7 kHz of two biquads, so what 16 kHz cannot hold does not fold back into the voices
    private var filtered = false
    private val coefficients = DoubleArray(6)
    private val state = DoubleArray(4)

    /** Drops what was gathered, the next audio starts a new clip */
    fun clear() {
        size = 0
        taken = 0
    }

    private fun startAt(timeUs: Long, rate: Int) {
        clear()
        startUs = timeUs
        startMs = timeUs / 1000
        next = 0.0
        previous = 0.0
        state.fill(0.0)
        if (rate == inputRate) return
        inputRate = rate
        filtered = rate > SubtitleAlignment.RATE
        if (!filtered) return
        // Butterworth, fourth order
        doubleArrayOf(0.54119610, 1.30656296).forEachIndexed { stage, q ->
            val w = 2 * PI * 7_000 / rate
            val alpha = sin(w) / (2 * q)
            coefficients[stage * 3] = (1 - cos(w)) / 2 / (1 + alpha)
            coefficients[stage * 3 + 1] = -2 * cos(w) / (1 + alpha)
            coefficients[stage * 3 + 2] = (1 - alpha) / (1 + alpha)
        }
    }

    /** Adds [count] mono samples from -1 to 1 of [input], heard at [timeUs] in the video */
    fun add(input: FloatArray, count: Int, rate: Int, timeUs: Long) {
        if (rate <= 0) return
        val jumped = taken == 0L || rate != inputRate || abs(startUs + taken * 1_000_000 / rate - timeUs) > MAX_GAP_US
        if (jumped) startAt(timeUs, rate)
        val ratio = rate.toDouble() / SubtitleAlignment.RATE
        val b = coefficients
        var s0 = state[0]
        var s1 = state[1]
        var s2 = state[2]
        var s3 = state[3]
        for (i in 0 until count) {
            var value = input[i].toDouble()
            if (filtered) {
                val first = b[0] * value + s0
                s0 = 2 * b[0] * value - b[1] * first + s1
                s1 = b[0] * value - b[2] * first
                value = b[3] * first + s2
                s2 = 2 * b[3] * first - b[4] * value + s3
                s3 = b[3] * first - b[5] * value
            }
            // Every output sample that falls between the previous input sample and this one
            while (next <= taken && size < samples.size) {
                val sample = value + (previous - value) * (taken - next)
                samples[size++] = (sample * 32767).coerceIn(-32768.0, 32767.0).toInt().toShort()
                next += ratio
            }
            previous = value
            taken++
        }
        state[0] = s0
        state[1] = s1
        state[2] = s2
        state[3] = s3
    }

    companion object {
        /** Timestamps are rounded to the frame by some containers, a real jump is longer than this */
        const val MAX_GAP_US = 100_000L
    }
}
