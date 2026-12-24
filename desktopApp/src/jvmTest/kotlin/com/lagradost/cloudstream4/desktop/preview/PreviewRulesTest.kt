package com.lagradost.cloudstream4.desktop.preview

import com.lagradost.cloudstream4.desktop.data.SeekPreviewMode
import com.lagradost.cloudstream4.desktop.player.preview.PreviewCache
import com.lagradost.cloudstream4.desktop.player.preview.PreviewGuard
import com.lagradost.cloudstream4.desktop.player.preview.PreviewRefused
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.player.preview.previewTime
import com.lagradost.cloudstream4.desktop.player.preview.previewsAllowed
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PreviewRulesTest {
    private val hour = 3_600_000L

    @Test
    fun timesAreRoundedToAGridInsideTheVideo() {
        assertEquals(0, previewTime(4_999, hour))
        assertEquals(10_000, previewTime(5_000, hour))
        assertEquals(10_000, previewTime(14_999, hour))
        assertEquals(3_590_000, previewTime(hour, hour))
        assertEquals(0, previewTime(-50, hour))
        // Closer together in short videos
        assertEquals(62_000, previewTime(61_500, 120_000))
        assertEquals(0, previewTime(900, 1_000))
        // Moving the mouse by a few pixels asks for nothing new
        assertEquals(1, (600_000L..604_000L step 100).map { previewTime(it, hour) }.distinct().size)
    }

    @Test
    fun theSettingLiveStreamsAndTvsDecide() {
        fun allowed(mode: SeekPreviewMode, download: Boolean = false, live: Boolean = false, casting: Boolean = false, length: Long = hour) =
            previewsAllowed(mode, download, live, casting, length)
        assertFalse(allowed(SeekPreviewMode.Off, download = true))
        assertTrue(allowed(SeekPreviewMode.Downloads, download = true))
        assertFalse(allowed(SeekPreviewMode.Downloads))
        assertTrue(allowed(SeekPreviewMode.Always))
        assertFalse(allowed(SeekPreviewMode.Always, live = true))
        assertFalse(allowed(SeekPreviewMode.Always, casting = true))
        assertFalse(allowed(SeekPreviewMode.Always, length = 0))
    }

    @Test
    fun theCacheKeepsWhatWasLookedAtLast() {
        val cache = PreviewCache<String>(3)
        listOf(0L, 10L, 20L).forEach { cache.put(it, "$it") }
        cache[0]
        cache.put(30, "30")
        assertEquals(3, cache.size)
        assertEquals("0", cache[0])
        assertNull(cache[10])
        assertEquals("20", cache.nearest(23, 5))
        assertEquals("30", cache.nearest(26, 5))
        assertNull(cache.nearest(100, 5))
    }

    /** A guard of a stream that has played for long enough, and its clock */
    private inner class Playing(isLocal: Boolean = false) {
        var now = 1_000_000L
        var time = 0L
        val guard = PreviewGuard(isLocal) { now }

        fun play(ms: Long) = repeat((ms / 250).toInt()) {
            now += 250
            time += 250
            guard.time(time)
        }

        /** What the player asks every second while its clock stands still */
        fun freeze(ms: Long): Boolean = (0..ms / 1000).any {
            guard.cutOff(time, hour, isRunning = true, hasFinished = false).also { now += 1000 }
        }
    }

    @Test
    fun aStreamIsLeftAloneUntilItRunsWell() = with(Playing()) {
        guard.time(0)
        assertFalse(guard.mayAsk)
        guard.buffering(false)
        play(4_000)
        assertFalse(guard.mayAsk)
        play(2_000)
        assertTrue(guard.mayAsk)
        guard.buffering(true)
        assertFalse(guard.mayAsk)
        guard.buffering(false)
        play(1_000)
        assertFalse(guard.mayAsk)
        play(1_500)
        assertTrue(guard.mayAsk)
        guard.isBusy = true
        assertFalse(guard.mayAsk)
    }

    @Test
    fun aClockThatStepsBackALittleIsNotASeek() = with(Playing()) {
        guard.buffering(false)
        play(6_000)
        repeat(20) {
            now += 250
            time += if (it % 2 == 0) 400 else -100
            guard.time(time)
        }
        assertTrue(guard.mayAsk)
        time += 60_000
        guard.time(time)
        assertFalse(guard.mayAsk)
    }

    @Test
    fun downloadsNeverWait() = assertTrue(Playing(isLocal = true).guard.mayAsk)

    @Test
    fun twoFailuresInARowAreEnough() = with(Playing()) {
        guard.failed(IOException("timeout"))
        guard.worked()
        guard.failed(IOException("timeout"))
        assertNull(guard.stopped)
        guard.failed(null)
        assertNotNull(guard.stopped)
        assertFalse(guard.mayAsk)
    }

    @Test
    fun aRefusalOrAnUnknownFileIsEnoughAtOnce() {
        listOf(403, 429, 509).forEach { code -> assertNotNull(Playing().guard.apply { failed(PreviewRefused(code)) }.stopped) }
        assertNotNull(Playing().guard.apply { failed(PreviewUnsupported("no index")) }.stopped)
    }

    @Test
    fun movingOnFromASlowHostCountsAsAFailure() = with(Playing()) {
        repeat(5) { guard.abandoned(400) }
        assertNull(guard.stopped)
        repeat(2) { guard.abandoned(3_500) }
        assertNotNull(guard.stopped)
        Unit
    }

    @Test
    fun aStallAfterAPictureStopsThemButOneAfterASeekDoesNot() {
        with(Playing()) {
            guard.buffering(false)
            play(6_000)
            guard.asked()
            play(3_000)
            time += 600_000
            guard.time(time)
            guard.buffering(true)
            assertNull(guard.stopped)
        }
        with(Playing()) {
            guard.buffering(false)
            play(6_000)
            guard.asked()
            play(3_000)
            guard.buffering(true)
            assertNotNull(guard.stopped)
        }
        with(Playing()) {
            guard.buffering(false)
            play(20_000)
            guard.buffering(true)
            assertNull(guard.stopped)
        }
    }

    @Test
    fun aVideoThatEndsEarlyAfterAPictureWasCutOff() {
        with(Playing()) {
            guard.buffering(false)
            play(6_000)
            assertFalse(guard.cutOff(time, hour, isRunning = true, hasFinished = true))
            guard.asked()
            play(30_000)
            assertFalse(guard.cutOff(hour - 5_000, hour, isRunning = true, hasFinished = true))
            assertTrue(guard.cutOff(time, hour, isRunning = true, hasFinished = true))
            assertNotNull(guard.stopped)
            // Only once, opening it again and again would not help
            assertFalse(guard.cutOff(time, hour, isRunning = true, hasFinished = true))
        }
        with(Playing(isLocal = true)) {
            guard.asked()
            assertFalse(guard.cutOff(time, hour, isRunning = true, hasFinished = true))
        }
    }

    @Test
    fun aClockThatStandsStillAfterAPictureMeansItWasCutOff() {
        with(Playing()) {
            guard.buffering(false)
            play(20_000)
            assertFalse(freeze(10_000))
        }
        with(Playing()) {
            guard.buffering(false)
            play(20_000)
            guard.asked()
            play(30_000)
            assertFalse(freeze(3_000))
            assertTrue(freeze(4_000))
        }
        with(Playing()) {
            guard.buffering(false)
            play(20_000)
            guard.asked()
            // Paused by the user
            repeat(60) {
                now += 1000
                assertFalse(guard.cutOff(time, hour, isRunning = false, hasFinished = false))
            }
        }
    }
}
