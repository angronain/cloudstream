package com.lagradost.cloudstream3.ui.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.Consumer
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.text.SubtitleDecoderFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import com.lagradost.cloudstream4.subtitles.ClipRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SubtitleSyncTest {
    @After
    fun reset() {
        CustomDecoder.subtitleOffset = 0
        CustomDecoder.subtitleScale = 1.0
    }

    // The audio tap

    /** What a sink was asked to play, [answers] are what it says to each buffer */
    private class Played(val answers: ArrayDeque<Boolean> = ArrayDeque()) {
        val calls = mutableListOf<String>()
        val buffers = mutableListOf<ByteBuffer>()
        var error: RuntimeException? = null
        val sink = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
            calls += method.name
            if (method.name == "handleBuffer") {
                error?.let { throw it }
                val buffer = args[0] as ByteBuffer
                buffers += buffer
                val taken = answers.removeFirstOrNull() ?: true
                if (taken) buffer.position(buffer.limit())
                taken
            } else null
        } as AudioSink
    }

    private val offsetUs = 1_000_000_000_000L

    private fun format(encoding: Int, channels: Int, mime: String = MimeTypes.AUDIO_RAW) = AudioSink.AudioSinkConfig.Builder(
        Format.Builder().setSampleMimeType(mime).setPcmEncoding(encoding).setChannelCount(channels).setSampleRate(48_000).build()
    ).build()

    /** 100 ms of a 440 Hz tone */
    private fun buffer(encoding: Int, channels: Int, index: Int): ByteBuffer {
        val size = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            else -> 4
        }
        // Never at 0, a tap that ignores the position would be found out
        val buffer = ByteBuffer.allocateDirect(4_800 * channels * size + 8).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(8)
        for (i in 0 until 4_800) repeat(channels) {
            val value = sin(2 * PI * 440 * (index * 4_800 + i) / 48_000) * 0.5
            when (encoding) {
                C.ENCODING_PCM_16BIT -> buffer.putShort((value * 32767).toInt().toShort())
                C.ENCODING_PCM_24BIT -> (value * 8388607).toInt().let {
                    buffer.put(it.toByte()).put((it shr 8).toByte()).put((it shr 16).toByte())
                }

                C.ENCODING_PCM_32BIT -> buffer.putInt((value * Int.MAX_VALUE).toInt())
                else -> buffer.putFloat(value.toFloat())
            }
        }
        buffer.position(8)
        return buffer
    }

    @Test
    fun listensToEveryPcmFormatWithoutTouchingIt() {
        for (encoding in listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)) {
            for (channels in listOf(1, 2, 6)) {
                val clips = mutableListOf<ClipRecorder>()
                val tap = SubtitleAudioTap { clips += it }
                // Every third buffer has to be offered twice
                val played = Played(ArrayDeque((0 until 1_100).map { it % 3 != 2 }))
                val sink = tap.wrap(played.sink)
                sink.configure(format(encoding, channels))
                sink.setOutputStreamOffsetUs(offsetUs)
                tap.start()
                for (i in 0 until 801) {
                    val buffer = buffer(encoding, channels, i)
                    val copy = buffer.duplicate()
                    while (!sink.handleBuffer(buffer, offsetUs + 7_000_000 + i * 100_000L, 1)) assertEquals(8, buffer.position())
                    assertSame(buffer, played.buffers.last())
                    assertEquals(copy.limit(), buffer.limit())
                }
                val clip = clips.single()
                assertEquals(7_000, clip.startMs)
                assertTrue(clip.isFull)
                // A tone without a break or a repeated buffer in it
                val peak = clip.samples.maxOf { it.toInt() }
                assertTrue("$encoding $channels $peak", abs(peak - 16_383) < 500)
                val rises = (1 until clip.samples.size).count { clip.samples[it - 1] < 0 && clip.samples[it] >= 0 }
                assertTrue("$encoding $channels $rises", abs(rises - 440 * 80) <= 2)
            }
        }
    }

    @Test
    fun startsOverAfterASeekAndIgnoresEncodedAudio() {
        val clips = mutableListOf<ClipRecorder>()
        val tap = SubtitleAudioTap { clips += it }
        val played = Played()
        val sink = tap.wrap(played.sink)
        sink.configure(format(C.ENCODING_PCM_16BIT, 2, MimeTypes.AUDIO_E_AC3))
        tap.start()
        repeat(900) { sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, it), it * 100_000L, 1) }
        assertTrue(clips.isEmpty())
        assertEquals(900, played.buffers.size)
        sink.configure(format(C.ENCODING_PCM_16BIT, 2))
        repeat(500) { sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, it), it * 100_000L, 1) }
        sink.flush()
        repeat(799) { sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, it), 50_000_000 + it * 100_000L, 1) }
        assertTrue(clips.isEmpty())
        repeat(2) { sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, 799 + it), 50_000_000 + (799 + it) * 100_000L, 1) }
        assertEquals(50_000, clips.single().startMs)
        assertTrue("flush" in played.calls)
    }

    @Test
    fun failsWithoutThePlayerNoticing() {
        val tap = SubtitleAudioTap { error("broken") }
        val played = Played()
        val sink = tap.wrap(played.sink)
        sink.configure(format(C.ENCODING_PCM_16BIT, 2))
        tap.start()
        repeat(1_000) { assertTrue(sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, it), it * 100_000L, 1)) }
        assertEquals(1_000, played.buffers.size)
        // The player's own errors still get through
        played.error = IllegalStateException("sink")
        assertEquals("sink", runCatching { sink.handleBuffer(buffer(C.ENCODING_PCM_16BIT, 2, 0), 0, 1) }.exceptionOrNull()?.message)
    }

    // Moving a subtitle that is already shown, through the real text renderer

    /** Cues of one second every two seconds, "0" at 0 s, "1" at 2 s and so on */
    private class Parser : ShiftingSubtitleParser {
        override var parsedShift = SubtitleShift(0)
        override fun getCueReplacementBehavior() = Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
        override fun parse(data: ByteArray, offset: Int, length: Int, options: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
            val shift = SubtitleShift.current
            parsedShift = shift
            for (i in 0 until 1_000) output.accept(
                CuesWithTiming(listOf(Cue.Builder().setText("$i").build()), shift.toVideoUs(i * 2_000_000L), (1_000_000 * shift.scale).toLong())
            )
        }
    }

    private val subtitleFormat = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setSubsampleOffsetUs(Format.OFFSET_SAMPLE_RELATIVE).build()

    /** One sample and then the end, like an external subtitle, which is not read again unless the player seeks */
    private inner class Stream : SampleStream {
        var samplesRead = 0
        private var step = 0
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0
        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            if (readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0 || step == 0) {
                formatHolder.format = subtitleFormat
                step = maxOf(step, 1)
                return C.RESULT_FORMAT_READ
            }
            if (step == 2) {
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            buffer.timeUs = 0
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                buffer.ensureSpaceForWrite(1)
                buffer.data!!.put(1)
            }
            if (readFlags and SampleStream.FLAG_PEEK == 0) {
                step = 2
                samplesRead++
            }
            return C.RESULT_BUFFER_READ
        }
    }

    private inner class Screen {
        val stream = Stream()
        val decoder = RetimingSubtitleDecoder(DelegatingSubtitleDecoder("test", Parser()))
        var shown = ""
        val renderer = TextRenderer(object : TextOutput {
            @Deprecated("Deprecated in Java")
            override fun onCues(cues: List<Cue>) = Unit
            override fun onCues(cueGroup: CueGroup) {
                shown = cueGroup.cues.joinToString { it.text.toString() }
            }
        }, null, object : SubtitleDecoderFactory {
            override fun supportsFormat(format: Format) = true
            override fun createDecoder(format: Format) = decoder
        }).apply {
            experimentalSetLegacyDecodingEnabled(true)
            init(0, PlayerId.UNSET, Clock.DEFAULT)
            // The end of the stream is only read near the end of the video, as long as that is known
            val video = SinglePeriodTimeline(2_100_000_000, true, false, false, null, MediaItem.EMPTY)
            setTimeline(video)
            enable(RendererConfiguration.DEFAULT, arrayOf(subtitleFormat), this@Screen.stream, offsetUs, false, true, offsetUs, offsetUs, MediaSource.MediaPeriodId(video.getUidOfPeriod(0)))
            start()
        }

        fun at(ms: Long): String {
            renderer.render(offsetUs + ms * 1000, 0)
            // The player does this for the last period
            if (renderer.hasReadStreamToEnd()) renderer.setCurrentStreamFinal()
            return shown
        }

        fun waitForSubtitle(ms: Long) {
            val end = System.nanoTime() + 5_000_000_000
            while (at(ms).isEmpty() && System.nanoTime() < end) Thread.sleep(5)
        }
    }

    @Test
    fun movesTheSubtitleShownWithoutReadingItAgain() {
        val screen = Screen()
        screen.waitForSubtitle(100_500)
        assertEquals("50", screen.at(100_510))
        assertEquals("", screen.at(101_500))
        // Subtitles are to come 10 seconds later, back to lines whose time is past in the file
        CustomDecoder.subtitleOffset = -10_000
        screen.decoder.retime(screen.renderer)
        assertEquals("45", screen.at(100_520))
        assertEquals("", screen.at(101_100))
        assertEquals("46", screen.at(102_000))
        // And earlier than in the file
        CustomDecoder.subtitleOffset = 20_000
        screen.decoder.retime(screen.renderer)
        assertEquals("61", screen.at(102_100))
        assertEquals("62", screen.at(104_100))
        assertEquals(1, screen.stream.samplesRead)
        assertTrue(screen.renderer.isReady)
        assertFalse(screen.renderer.isEnded)
    }

    @Test
    fun endsWithTheVideoAfterMovingTheSubtitle() {
        // At any time, also once the renderer has read the end of the stream
        for (moveAt in listOf(null, 100_500L, 2_099_500L)) {
            CustomDecoder.subtitleOffset = 0
            val screen = Screen()
            screen.waitForSubtitle(100_500)
            if (moveAt != null) {
                repeat(20) {
                    screen.at(moveAt)
                    Thread.sleep(2)
                }
                CustomDecoder.subtitleOffset = -3_000
                screen.decoder.retime(screen.renderer)
                if (moveAt < 2_000_000) assertEquals("48", screen.at(99_500))
            }
            val end = System.nanoTime() + 5_000_000_000
            while (!screen.renderer.isEnded && System.nanoTime() < end) {
                screen.at(2_100_000)
                Thread.sleep(2)
            }
            assertTrue("the video could not end when moved at $moveAt", screen.renderer.isEnded)
        }
    }

    @Test
    fun retimingBeforeAnythingIsDecodedChangesNothing() {
        val screen = Screen()
        CustomDecoder.subtitleOffset = -1_000
        screen.decoder.retime(screen.renderer)
        screen.waitForSubtitle(5_500)
        assertEquals("2", screen.at(5_500))
    }

    @Test
    fun everyCueStartsWithItselfAtAnotherSpeed() {
        val parser = Parser()
        for ((from, to) in listOf(
            SubtitleShift(0) to SubtitleShift(-1_234, 25 / 23.976),
            SubtitleShift(777) to SubtitleShift(500, 23.976 / 25),
            SubtitleShift(-1_234, 25 / 23.976) to SubtitleShift(0),
            SubtitleShift(100, 24 / 23.976) to SubtitleShift(100, 25 / 23.976),
        )) {
            CustomDecoder.subtitleOffset = from.offsetMs
            CustomDecoder.subtitleScale = from.scale
            val moved = RetimedSubtitle(parser.parseToLegacySubtitle(ByteArray(1), 0, 1), from, to)
            assertEquals(from, parser.parsedShift)
            for (i in 0 until 1_000) {
                val at = to.toVideoUs(i * 2_000_000L)
                if (at < 2_000_000) continue
                val index = moved.getNextEventTimeIndex(at + 100)
                assertTrue(moved.getEventTime(index) > at + 100)
                assertTrue(abs(moved.getEventTime(index - 1) - at) < 50)
                assertEquals("$i", moved.getCues(moved.getEventTime(index - 1)).single().text.toString())
            }
        }
    }
}
