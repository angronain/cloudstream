package com.lagradost.cloudstream3.ui.player

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.subtitles.SileroFrames
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.concurrent.CancellationException

/** Finds out when people speak, with the Silero model where ONNX Runtime works (ARM only), else from the loudness of the voice band */
object SpeechDetector {
    private const val TAG = "SpeechDetector"

    /** How likely someone speaks in each 10 ms frame, and how much a delay found from it has to stand out */
    class Speech(val frames: FloatArray, val minConfidence: Double)

    @Volatile
    private var unavailable = false

    /** Takes seconds on a slow TV. Throws [CancellationException] once [isCancelled] */
    fun detect(context: Context, samples: ShortArray, isCancelled: () -> Boolean): Speech? {
        if (!SubtitleAlignment.isLongEnough(samples)) return null
        return silero(context, samples, isCancelled)?.let { Speech(it, SubtitleAlignment.SILERO_CONFIDENCE) }
            ?: SubtitleAlignment.voiceBandLevel(samples)?.let { Speech(it, SubtitleAlignment.LOUDNESS_CONFIDENCE) }
    }

    @SuppressLint("ApplySharedPref")
    private fun silero(context: Context, samples: ShortArray, isCancelled: () -> Boolean): FloatArray? {
        if (unavailable) return null
        // A crash in native code cannot be caught. Runs are counted before and cleared after, so a device where it
        // crashes the app uses the loudness from the third time on
        val runs = context.getSharedPreferences("speech_detector", Context.MODE_PRIVATE)
        val unfinished = runs.getInt(UNFINISHED_KEY, 0)
        if (unfinished >= 2) {
            unavailable = true
            return null
        }
        runs.edit().putInt(UNFINISHED_KEY, unfinished + 1).commit()
        return try {
            val model = context.assets.open("silero/silero_vad.onnx").use { it.readBytes() }
            run(model, samples, isCancelled)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.i(TAG, "Silero is not available")
            logError(t)
            unavailable = true
            null
        } finally {
            runs.edit().putInt(UNFINISHED_KEY, 0).apply()
        }
    }

    /** The session only lives for one clip, a few minutes pass until the next */
    internal fun run(model: ByteArray, samples: ShortArray, isCancelled: () -> Boolean): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setCPUArenaAllocator(false)
        }
        // The same memory is used for every run, there are thousands per clip
        val input = direct(SileroFrames.INPUT_SIZE)
        val state = direct(SileroFrames.STATE_SIZE)
        return options.use {
            env.createSession(model, options).use { session ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SubtitleAlignment.RATE.toLong())), longArrayOf()).use { rate ->
                    OnnxTensor.createTensor(env, input, longArrayOf(1, SileroFrames.INPUT_SIZE.toLong())).use { audio ->
                        OnnxTensor.createTensor(env, state, longArrayOf(2, 1, 128)).use { stateIn ->
                            val inputs = mapOf("input" to audio, "state" to stateIn, "sr" to rate)
                            SileroFrames.of(samples) { chunk ->
                                if (isCancelled()) throw CancellationException()
                                input.clear()
                                input.put(chunk)
                                session.run(inputs).use { result ->
                                    state.clear()
                                    state.put((result[1] as OnnxTensor).floatBuffer)
                                    (result[0] as OnnxTensor).floatBuffer.get(0)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun direct(floats: Int) = ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private const val UNFINISHED_KEY = "silero_unfinished"
}
