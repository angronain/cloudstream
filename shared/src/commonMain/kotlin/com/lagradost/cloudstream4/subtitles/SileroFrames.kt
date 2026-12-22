package com.lagradost.cloudstream4.subtitles

/** How the Silero VAD speech detector is fed, the model itself is run by each platform */
object SileroFrames {
    const val CHUNK = 512
    const val CONTEXT = 64
    const val INPUT_SIZE = CONTEXT + CHUNK
    const val STATE_SIZE = 2 * 128

    /**
     * How likely someone speaks in each frame of [SubtitleAlignment.FRAME_MS] of [samples]. [run] runs the model on
     * one input, moves its state on and returns the probability it gives.
     */
    fun of(samples: ShortArray, run: (input: FloatArray) -> Float): FloatArray {
        val chunks = samples.size / CHUNK
        val probabilities = FloatArray(chunks)
        val input = FloatArray(INPUT_SIZE)
        for (c in 0 until chunks) {
            // The model looks at the end of the previous chunk too
            input.copyInto(input, 0, CHUNK, INPUT_SIZE)
            for (i in 0 until CHUNK) input[CONTEXT + i] = samples[c * CHUNK + i] / 32768f
            probabilities[c] = run(input)
        }
        // One value per frame, from the chunk the frame falls in
        val frame = SubtitleAlignment.RATE * SubtitleAlignment.FRAME_MS / 1000
        return FloatArray(samples.size / frame) { probabilities[minOf(chunks - 1, it * frame / CHUNK)] }
    }
}
