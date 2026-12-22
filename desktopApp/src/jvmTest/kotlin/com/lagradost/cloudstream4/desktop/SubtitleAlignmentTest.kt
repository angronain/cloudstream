package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.subtitles.ClipRecorder
import com.lagradost.cloudstream4.subtitles.SpeechClip
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment.CLIP_MS
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment.FRAME_MS
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment.LOUDNESS_CONFIDENCE
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment.RATE
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment.SILERO_CONFIDENCE
import com.lagradost.cloudstream4.subtitles.SubtitleFollower
import com.lagradost.cloudstream4.subtitles.SubtitleTimes
import com.lagradost.cloudstream4.subtitles.SubtitleTiming
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleAlignmentTest {
    /** The lines of a 45 minute episode, one every few seconds with longer pauses between scenes */
    private fun lines(seed: Int): List<LongRange> {
        val random = Random(seed)
        val cues = mutableListOf<LongRange>()
        var at = 5_000L
        while (at < 45 * 60_000) {
            val length = random.nextLong(900, 4_000)
            cues += at..at + length
            at += length + if (random.nextInt(8) == 0) random.nextLong(4_000, 12_000) else random.nextLong(80, 2_500)
        }
        return cues
    }

    /** What a speech detector hears from [startMs] on, when the lines are spoken where [timing] puts them */
    private fun hear(cues: List<LongRange>, timing: SubtitleTiming, startMs: Long, seed: Int = 1): SpeechClip {
        val random = Random(seed + startMs)
        val speech = FloatArray((CLIP_MS / FRAME_MS).toInt()) { random.nextFloat() * 0.3f }
        fun speak(from: Long, to: Long) {
            for (ms in from until to step FRAME_MS.toLong()) {
                val frame = ((ms - startMs) / FRAME_MS).toInt()
                if (ms >= startMs && frame in speech.indices) speech[frame] = 0.7f + random.nextFloat() * 0.3f
            }
        }
        for (cue in cues) {
            // Some lines are signs, and none is timed to the frame or shown for exactly as long as it is spoken
            if (random.nextInt(10) == 0) continue
            speak(timing.map(cue.first) + random.nextLong(-80, 120), timing.map(cue.last) - random.nextLong(0, 700))
        }
        // Voices without a line
        repeat(4) { (startMs + random.nextLong(CLIP_MS)).let { speak(it, it + random.nextLong(200, 900)) } }
        return SpeechClip(startMs, speech)
    }

    private val places = listOf(400_000L, 1_080_000L, 1_750_000L, 2_290_000L)

    private fun assertClose(expected: Long, actual: Long?, within: Long = 150) =
        assertTrue(actual != null && abs(actual - expected) <= within, "expected about $expected, got $actual")

    @Test
    fun findsAConstantDelay() {
        for ((seed, delay) in listOf(0L, 1_300L, -2_700L, 24_000L, -41_000L).withIndex()) {
            val cues = lines(seed)
            val found = SubtitleAlignment.bestTiming(places.map { hear(cues, SubtitleTiming(delay), it) }, cues, SILERO_CONFIDENCE)
            assertClose(delay, found?.delayMs)
            assertEquals(1.0, found?.scale)
            assertEquals(false, found?.varies)
        }
    }

    @Test
    fun findsAnotherFrameRate() {
        for (scale in listOf(25 / 23.976, 23.976 / 25)) {
            val cues = lines(7)
            val timing = SubtitleTiming(600, scale)
            val found = SubtitleAlignment.bestTiming(places.map { hear(cues, timing, it) }, cues, SILERO_CONFIDENCE)
            assertEquals(scale, found?.scale)
            assertClose(600, found?.delayMs, 300)
        }
    }

    @Test
    fun noticesADelayThatVaries() {
        val cues = lines(3)
        val delays = listOf(1_000L, 3_000L, 9_000L, 14_000L)
        val found = SubtitleAlignment.bestTiming(places.mapIndexed { i, at -> hear(cues, SubtitleTiming(delays[i]), at) }, cues, SILERO_CONFIDENCE)
        assertEquals(true, found?.varies)
        assertEquals(1.0, found?.scale)
    }

    @Test
    fun saysNothingAboutNoise() {
        val cues = lines(5)
        repeat(40) { seed ->
            val random = Random(seed)
            val noise = places.map { SpeechClip(it, FloatArray((CLIP_MS / FRAME_MS).toInt()) { random.nextFloat() }) }
            assertNull(SubtitleAlignment.bestTiming(noise, cues, SILERO_CONFIDENCE), "noise $seed")
        }
        assertNull(SubtitleAlignment.bestTiming(places.map { SpeechClip(it, FloatArray(8_000)) }, cues, LOUDNESS_CONFIDENCE))
    }

    @Test
    fun hearsTheVoiceBandWithoutADetector() {
        val cues = lines(11)
        val heard = hear(cues, SubtitleTiming(-1_800), places[0])
        val random = Random(2)
        val samples = ShortArray(heard.speech.size * RATE * FRAME_MS / 1000) { i ->
            val voice = if (heard.speech[i / 160] > 0.5f) sin(2 * PI * 800 * i / RATE) * 0.2 else 0.0
            // A loud low hum the voice band leaves out
            ((voice + sin(2 * PI * 50 * i / RATE) * 0.3 + random.nextDouble(-0.02, 0.02)) * 32767).toInt().toShort()
        }
        val speech = assertNotNull(SubtitleAlignment.voiceBandLevel(samples))
        assertClose(-1_800, SubtitleAlignment.checked(SpeechClip(places[0], speech), cues, 1.0, LOUDNESS_CONFIDENCE)?.first)
    }

    /** Plays the video from [startMs] through [follower] for [clips] clips, one every 140 seconds, and returns where the subtitle ends up */
    private fun follow(follower: SubtitleFollower, cues: List<LongRange>, startMs: Long, clips: Int, timing: (Long) -> SubtitleTiming): SubtitleTiming {
        repeat(clips) { i ->
            val at = startMs + i * 140_000L
            follower.next(hear(cues, timing(at), at), SILERO_CONFIDENCE)
        }
        return follower.timing
    }

    @Test
    fun followsAsTheVideoPlays() {
        val cues = lines(21)
        val follower = SubtitleFollower(cues)
        // The first clip is enough
        assertClose(-3_200, follow(follower, cues, 60_000, 1) { SubtitleTiming(-3_200) }.delayMs)
        assertNull(follower.next(hear(cues, SubtitleTiming(-3_200), 200_000), SILERO_CONFIDENCE), "already lined up")
        // A break the subtitle does not have
        assertClose(1_500, follow(follower, cues, 340_000, 2) { SubtitleTiming(if (it > 400_000) 1_500 else -3_200) }.delayMs)
    }

    @Test
    fun confirmsALongMove() {
        val cues = lines(22)
        val follower = SubtitleFollower(cues)
        assertNull(follower.next(hear(cues, SubtitleTiming(35_000), 300_000), SILERO_CONFIDENCE))
        assertEquals(0, follower.waitMs)
        assertClose(35_000, follower.next(hear(cues, SubtitleTiming(35_000), 380_000), SILERO_CONFIDENCE)?.delayMs)
    }

    @Test
    fun followsAnotherFrameRate() {
        val cues = lines(23)
        val real = SubtitleTiming(400, 25 / 23.976)
        val follower = SubtitleFollower(cues)
        val found = follow(follower, cues, 900_000, 5) { real }
        // Close enough at the place played, 25/24 cannot be told from 25/23.976 over a few minutes
        assertClose(real.map(1_300_000), found.map(1_300_000), 400)
        assertTrue(found.scale > 1.04)
    }

    /** Someone speaking now and then, with nothing to do with the lines */
    private fun chatter(startMs: Long, seed: Int): SpeechClip = hear(lines(seed + 1_000), SubtitleTiming(0), startMs, seed)

    @Test
    fun followerIgnoresOtherVoices() {
        val cues = lines(24)
        repeat(8) { seed ->
            val follower = SubtitleFollower(cues)
            repeat(8) { i ->
                assertNull(follower.next(chatter(100_000 + i * 200_000L, seed * 100 + i), LOUDNESS_CONFIDENCE), "chatter $seed at $i")
            }
        }
        val follower = SubtitleFollower(cues)
        repeat(6) { follower.next(SpeechClip(it * 80_000L, FloatArray(8_000)), LOUDNESS_CONFIDENCE) }
        assertEquals(120_000, follower.waitMs, "gives up for a while")
    }

    private fun tone(frequency: Int, rate: Int, from: Int, count: Int) = FloatArray(count) { sin(2 * PI * frequency * (from + it) / rate).toFloat() * 0.5f }

    private fun ShortArray.level(from: Int, to: Int) = sqrt((from until to).sumOf { (this[it] / 32768.0).let { s -> s * s } } / (to - from))

    @Test
    fun recordsAt16kHz() {
        for (rate in listOf(16_000, 22_050, 44_100, 48_000, 96_000)) {
            val recorder = ClipRecorder(2_000)
            var at = 0
            while (!recorder.isFull) {
                recorder.add(tone(1_000, rate, at, 1_024), 1_024, rate, 5_000_000L + at * 1_000_000L / rate)
                at += 1_024
            }
            assertEquals(5_000, recorder.startMs)
            assertTrue(abs(at / rate.toDouble() - 2) < 0.1, "$rate took $at")
            assertTrue(abs(recorder.samples.level(1_600, 32_000) - 0.3535) < 0.02, "$rate ${recorder.samples.level(1_600, 32_000)}")
            // Still 1 kHz: up through zero a thousand times a second
            assertTrue(abs((16_001 until 32_000).count { recorder.samples[it - 1] < 0 && recorder.samples[it] >= 0 } - 1_000) <= 2)
        }
        val high = ClipRecorder(1_000)
        high.add(tone(15_000, 48_000, 0, 48_000), 48_000, 48_000, 0)
        assertTrue(high.samples.level(1_600, 15_000) < 0.02)
    }

    @Test
    fun startsOverWhenTheAudioJumps() {
        val recorder = ClipRecorder(10_000)
        val second = tone(300, 48_000, 0, 48_000)
        recorder.add(second, 48_000, 48_000, 0)
        // Rounded timestamps are not a jump
        recorder.add(second, 48_000, 48_000, 1_020_000)
        assertEquals(2_000, recorder.recordedMs)
        recorder.add(second, 48_000, 48_000, 60_000_000)
        assertEquals(60_000, recorder.startMs)
        assertEquals(1_000, recorder.recordedMs)
        // Another audio track at another rate
        recorder.add(second, 44_100, 44_100, 61_000_000)
        assertEquals(61_000, recorder.startMs)
        recorder.clear()
        assertEquals(0, recorder.recordedMs)
    }

    @Test
    fun readsAndMovesTimes() {
        val srt = listOf("1", "00:01:02,500 --> 00:01:04,000", "Hello")
        assertEquals(listOf(62_500L..64_000L), SubtitleTimes.cues(srt))
        assertEquals("00:01:03,750 --> 00:01:05,250", SubtitleTimes.retimed(srt, SubtitleTiming(1_250), false)[1])
        assertEquals("00:00:00.000 --> 00:00:01.250", SubtitleTimes.retimed(listOf("00:01.000 --> 00:02.250"), SubtitleTiming(-1_000), false)[0])
        val ass = listOf("Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,Hi 0:00:09.00")
        assertEquals(listOf("Dialogue: 0,0:00:01.50,0:00:03.00,Default,,0,0,0,,Hi 0:00:09.00"), SubtitleTimes.retimed(ass, SubtitleTiming(500), true))
    }
}
