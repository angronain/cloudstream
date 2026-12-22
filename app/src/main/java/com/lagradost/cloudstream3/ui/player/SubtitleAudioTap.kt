package com.lagradost.cloudstream3.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.subtitles.ClipRecorder
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * Listens to the audio on its way to the speakers and hands over clips of it, for syncing subtitles.
 *
 * It wraps the audio sink instead of being one of its audio processors: the buffers come with their time in the video,
 * and they go on to the real sink untouched, through the same steps as without it. Whatever goes wrong here turns it
 * off for good and never reaches the player. Audio that is passed on encoded (passthrough, offload) has no samples to
 * listen to, nothing is gathered then.
 *
 * [onClip] is called on the playback thread, and has to return at once.
 */
@OptIn(UnstableApi::class)
class SubtitleAudioTap(private val onClip: (ClipRecorder) -> Unit) {
    private enum class State { Idle, Starting, Recording, HandedOver }

    /** The playback thread only moves on from the state it saw, so stopping always wins */
    private val state = AtomicReference(State.Idle)

    @Volatile
    private var recorder: ClipRecorder? = null

    @Volatile
    private var failed = false

    // From here on only used by the playback thread
    private var encoding = C.ENCODING_INVALID
    private var channels = 0
    private var rate = 0
    private var streamOffsetUs = 0L
    private val mono = FloatArray(2048)

    /** Starts gathering a new clip, the last one handed over is overwritten */
    fun start() {
        if (failed) return
        if (recorder == null) recorder = ClipRecorder()
        state.set(State.Starting)
    }

    /** Stops listening and frees the memory */
    fun stop() {
        state.set(State.Idle)
        recorder = null
    }

    private inline fun safely(action: () -> Unit) {
        if (failed) return
        try {
            action()
        } catch (t: Throwable) {
            failed = true
            stop()
            logError(t)
        }
    }

    private fun setFormat(format: Format) {
        val pcm = format.sampleMimeType == MimeTypes.AUDIO_RAW
        encoding = if (pcm) format.pcmEncoding else C.ENCODING_INVALID
        channels = format.channelCount
        rate = format.sampleRate
    }

    private fun bytesPerSample() = when (encoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    /** One sample from -1 to 1, read without moving the buffer's position */
    private fun sample(buffer: ByteBuffer, at: Int): Float = when (encoding) {
        C.ENCODING_PCM_16BIT -> buffer.getShort(at) / 32768f
        // The buffers of a sink are little endian
        C.ENCODING_PCM_24BIT -> ((buffer.get(at + 1).toInt() and 0xff) or (buffer.get(at + 2).toInt() shl 8)) / 32768f
        C.ENCODING_PCM_32BIT -> buffer.getInt(at) / 2147483648f
        else -> buffer.getFloat(at)
    }

    private fun discontinuity() {
        state.compareAndSet(State.Recording, State.Starting)
    }

    private fun listen(buffer: ByteBuffer, presentationTimeUs: Long) {
        val current = state.get()
        if (current != State.Starting && current != State.Recording) return
        val recorder = recorder ?: return
        val sampleSize = bytesPerSample()
        if (sampleSize == 0 || channels <= 0 || rate <= 0) return
        if (current == State.Starting) {
            recorder.clear()
            if (!state.compareAndSet(State.Starting, State.Recording)) return
        }
        val frameSize = sampleSize * channels
        val frames = buffer.remaining() / frameSize
        var at = buffer.position()
        var done = 0
        while (done < frames && !recorder.isFull) {
            val count = minOf(frames - done, mono.size)
            for (i in 0 until count) {
                mono[i] = when {
                    channels == 1 -> sample(buffer, at)
                    // Films have the voices in the center channel, the third one
                    channels >= 5 -> sample(buffer, at + 2 * sampleSize) * 0.6f +
                            (sample(buffer, at) + sample(buffer, at + sampleSize)) * 0.2f

                    else -> (sample(buffer, at) + sample(buffer, at + sampleSize)) * 0.5f
                }
                at += frameSize
            }
            recorder.add(mono, count, rate, presentationTimeUs - streamOffsetUs + done * 1_000_000L / rate)
            done += count
        }
        if (recorder.isFull && state.compareAndSet(State.Recording, State.HandedOver)) onClip(recorder)
    }

    /** [sink] with this listening to what it is given */
    fun wrap(sink: AudioSink): AudioSink = object : ForwardingAudioSink(sink) {
        /** The sink asks for a buffer it did not take whole again */
        private var retried = false
        private var lastTimeUs = 0L

        override fun configure(config: AudioSink.AudioSinkConfig) {
            super.configure(config)
            safely { setFormat(config.format) }
        }

        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
            super.setOutputStreamOffsetUs(outputStreamOffsetUs)
            streamOffsetUs = outputStreamOffsetUs
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (!retried || lastTimeUs != presentationTimeUs) safely { listen(buffer, presentationTimeUs) }
            lastTimeUs = presentationTimeUs
            retried = true
            val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            retried = !handled
            return handled
        }

        override fun flush() {
            retried = false
            safely { discontinuity() }
            super.flush()
        }

        override fun reset() {
            retried = false
            safely { discontinuity() }
            super.reset()
        }
    }
}
