package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.player.SleepMode
import com.lagradost.cloudstream4.desktop.player.SleepPlayer
import com.lagradost.cloudstream4.desktop.player.SleepTimer
import com.lagradost.cloudstream4.desktop.ui.sleepMinutesLeft
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SleepTimerTest {
    private class Stop : Exception()

    /** Time only passes when the timer waits, [each] runs every time and can act as the user */
    private inner class Clock(val until: Long, val each: (Long) -> Unit = {}) {
        var now = 0L
        val timer = SleepTimer({ now }) {
            now += it
            each(now)
            if (now > until) throw Stop()
        }

        fun run(player: SleepPlayer) = runBlocking {
            try {
                timer.watch(player)
            } catch (_: Stop) {
            }
        }
    }

    private class Player(override var isPlaying: Boolean = true, override var isStarting: Boolean = false, override var volume: Int = 80) : SleepPlayer {
        val fades = mutableListOf<Float>()
        val events = mutableListOf<String>()
        override fun fadeTo(fraction: Float) {
            fades += fraction
            if (fraction == 1f) events += "restored"
        }
        override fun pause() {
            isPlaying = false
            events += "paused"
        }
        override fun saveProgress() {
            events += "saved"
        }
    }

    @Test
    fun fadesPausesSavesAndRestoresTheVolume() {
        val player = Player()
        val clock = Clock(20 * 60_000L)
        clock.timer.start(15)
        clock.run(player)
        assertEquals(listOf("paused", "saved", "restored"), player.events)
        assertEquals(player.fades.dropLast(1).sortedDescending(), player.fades.dropLast(1))
        assertEquals(0f, player.fades[player.fades.size - 2])
        assertEquals(80, player.volume)
        assertEquals(SleepMode.Off, clock.timer.mode.value)
    }

    @Test
    fun doesNothingBeforeItsTime() {
        val player = Player()
        val clock = Clock(14 * 60_000L)
        clock.timer.start(15)
        clock.run(player)
        assertEquals(emptyList(), player.events)
        assertEquals(1, sleepMinutesLeft(clock.timer.remainingMs!!))
    }

    @Test
    fun turningItOffDuringTheFadeKeepsPlaying() {
        val player = Player()
        lateinit var clock: Clock
        clock = Clock(20 * 60_000L) { if (it > 15 * 60_000L + 2_000) clock.timer.cancel() }
        clock.timer.start(15)
        clock.run(player)
        assertTrue(player.isPlaying)
        assertEquals(listOf("restored"), player.events)
    }

    @Test
    fun changingTheVolumeDuringTheFadeKeepsPlaying() {
        val player = Player()
        val clock = Clock(20 * 60_000L) { if (it > 15 * 60_000L + 2_000) player.volume = 90 }
        clock.timer.start(15)
        clock.run(player)
        assertTrue(player.isPlaying)
        assertEquals(listOf("restored"), player.events)
        assertEquals(SleepMode.Off, clock.timer.mode.value)
    }

    @Test
    fun pausesTheNextEpisodeWhenItRunsOutWhileThatLoads() {
        val player = Player(isPlaying = false, isStarting = true)
        val clock = Clock(20 * 60_000L) { if (it == 15 * 60_000L + 10_000) player.isPlaying = true }
        clock.timer.start(15)
        clock.run(player)
        assertFalse(player.isPlaying)
        assertEquals(listOf("paused"), player.events)
    }

    @Test
    fun leavesAPausedVideoAlone() {
        val player = Player(isPlaying = false)
        val clock = Clock(20 * 60_000L)
        clock.timer.start(15)
        clock.run(player)
        assertEquals(emptyList(), player.events)
        assertEquals(SleepMode.Off, clock.timer.mode.value)
    }

    @Test
    fun endOfEpisodeStopsTheNextOneOnce() {
        val timer = SleepTimer({ 0L })
        assertFalse(timer.episodeEnded())
        timer.startEndOfEpisode()
        assertNull(timer.remainingMs)
        assertTrue(timer.episodeEnded())
        assertFalse(timer.episodeEnded())
    }

    @Test
    fun keepsRunningAcrossEpisodesUnlessItIsAboutToEnd() {
        var now = 0L
        val timer = SleepTimer({ now })
        timer.start(30)
        now = 20 * 60_000L
        assertFalse(timer.episodeEnded())
        assertEquals(10 * 60_000L, timer.remainingMs)
        now = 29 * 60_000L + 30_000
        assertTrue(timer.episodeEnded())
        assertEquals(SleepMode.Off, timer.mode.value)
    }

    @Test
    fun aTimerThatRanOutWithNothingPlayingIsForgotten() {
        var now = 0L
        val timer = SleepTimer({ now })
        timer.start(15)
        timer.playerClosed()
        now = 60_000
        timer.playerOpened()
        assertEquals(14 * 60_000L, timer.remainingMs)
        timer.playerClosed()
        now = 60 * 60_000L
        timer.playerOpened()
        assertEquals(SleepMode.Off, timer.mode.value)
    }
}
