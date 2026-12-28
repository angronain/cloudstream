package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.player.Breaks
import com.lagradost.cloudstream4.desktop.player.GentleRewind
import com.lagradost.cloudstream4.desktop.ui.SkipStamp
import com.lagradost.cloudstream4.desktop.ui.breaksOf
import com.lagradost.cloudstream4.desktop.ui.introEndBefore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GentleRewindTest {
    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }

    @Test
    fun goesBackFurtherAfterALongerBreak() {
        val expected = mapOf(
            -DAY to 0L, 0L to 0L, 5 * MINUTE to 0L, 15 * MINUTE to 3L, 2 * HOUR to 5L, 8 * HOUR to 10L,
            DAY to 15L, 3 * DAY to 20L, 5 * DAY to 30L, 400 * DAY to 30L,
        )
        expected.forEach { (away, seconds) -> assertEquals(seconds * SECOND, GentleRewind.after(away), "after ${away / MINUTE} minutes") }
    }

    @Test
    fun staysInTheVideoAndBehindTheIntro() {
        assertEquals(70 * SECOND, GentleRewind.from(100 * SECOND, 30 * SECOND))
        assertEquals(0, GentleRewind.from(12 * SECOND, 30 * SECOND))
        assertEquals(0, GentleRewind.from(0, 30 * SECOND))
        assertEquals(90 * SECOND, GentleRewind.from(100 * SECOND, 30 * SECOND, introEndMs = 90 * SECOND))
        // Left inside an intro, or with times that make no sense: never further than it was
        assertEquals(100 * SECOND, GentleRewind.from(100 * SECOND, 30 * SECOND, introEndMs = 150 * SECOND))
    }

    @Test
    fun onlyAnIntroJustBeforeThePlaceIsKept() {
        val stamps = listOf(
            SkipStamp(0, 20 * SECOND, SkipType.Recap), SkipStamp(30 * SECOND, 90 * SECOND, SkipType.Opening), SkipStamp(1_300 * SECOND, 1_390 * SECOND, SkipType.Ending),
        )
        assertEquals(90 * SECOND, introEndBefore(stamps, 100 * SECOND))
        assertEquals(20 * SECOND, introEndBefore(stamps, 25 * SECOND))
        assertNull(introEndBefore(stamps, 60 * SECOND))
        assertNull(introEndBefore(stamps, 200 * SECOND))
        assertNull(introEndBefore(stamps, 1_395 * SECOND))
    }

    @Test
    fun startsFromWhatWasSaved() {
        val now = 1_000 * DAY
        val stored = Position(600 * SECOND, 1_400 * SECOND, updatedAt = now - 3 * DAY)
        assertEquals(580 * SECOND, breaksOf(stored, isOn = true, TvType.TvSeries, now).startMs)
        assertEquals(590 * SECOND, breaksOf(stored.copy(introEndMs = 590 * SECOND), isOn = true, TvType.TvSeries, now).startMs)
        assertEquals(600 * SECOND, breaksOf(stored, isOn = false, TvType.TvSeries, now).startMs)
        assertEquals(600 * SECOND, breaksOf(stored, isOn = true, TvType.Live, now).startMs)
        assertEquals(600 * SECOND, breaksOf(stored.copy(updatedAt = now - 5 * MINUTE), isOn = true, TvType.TvSeries, now).startMs)
        assertEquals(0, breaksOf(null, isOn = true, TvType.TvSeries, now).startMs)
    }

    /** Only what the player does with it: it saves its place unless that was seen already */
    @Test
    fun openingAndClosingNeverMovesThePlaceBack() {
        var now = 1_000 * DAY
        var saved = Position(600 * SECOND, 1_400 * SECOND, updatedAt = now)
        repeat(10) {
            now += 3 * DAY
            val breaks = breaksOf(saved, isOn = true, TvType.TvSeries, now)
            // Nobody watched, so the break only gets longer
            assertTrue(breaks.startMs in 570 * SECOND..580 * SECOND)
            val closedAt = breaks.startMs + 8 * SECOND
            if (!breaks.isSeenAlready(closedAt)) saved = Position(closedAt, 1_400 * SECOND, updatedAt = now)
        }
        assertEquals(600 * SECOND, saved.positionMs)
        // Watched on, it is saved as always, also in the part that was seen again
        val breaks = breaksOf(saved, isOn = true, TvType.TvSeries, now)
        assertTrue(breaks.isSeenAlready(599 * SECOND))
        assertFalse(breaks.isSeenAlready(601 * SECOND))
        assertFalse(breaks.isSeenAlready(595 * SECOND))
    }

    @Test
    fun goingFurtherBackByHandCounts() {
        val breaks = Breaks(600 * SECOND, 20 * SECOND)
        // A TV that starts at the place says so with a jump too
        breaks.sought(580 * SECOND, 0)
        assertTrue(breaks.isSeenAlready(585 * SECOND))
        breaks.sought(300 * SECOND, 0)
        assertFalse(breaks.isSeenAlready(300 * SECOND))
    }

    @Test
    fun withoutARewindEverythingIsSaved() {
        val breaks = Breaks(600 * SECOND, 0)
        assertFalse(breaks.isSeenAlready(600 * SECOND))
        assertFalse(breaks.isSeenAlready(10 * SECOND))
    }

    @Test
    fun aLongPauseGoesBackAFewSeconds() {
        val breaks = Breaks(0, 0)
        assertNull(breaks.resumed(0, 0))
        breaks.paused(HOUR)
        assertEquals(HOUR, breaks.lastWatchedAt)
        assertNull(breaks.resumed(HOUR + 10 * MINUTE, 100 * SECOND))
        assertNull(breaks.lastWatchedAt)
        breaks.paused(2 * HOUR)
        assertEquals(97 * SECOND, breaks.resumed(2 * HOUR + 20 * MINUTE, 100 * SECOND))
        assertTrue(breaks.isSeenAlready(98 * SECOND))
        assertFalse(breaks.isSeenAlready(100 * SECOND))
        // A night is still only a few seconds here, and not into the intro
        breaks.paused(DAY)
        assertEquals(195 * SECOND, breaks.resumed(DAY + 9 * HOUR, 200 * SECOND))
        breaks.paused(3 * DAY)
        assertEquals(198 * SECOND, breaks.resumed(4 * DAY, 200 * SECOND, introEndMs = 198 * SECOND))
        breaks.paused(5 * DAY)
        assertNull(breaks.resumed(6 * DAY, 0))
    }

    @Test
    fun noRewindAfterAJumpOrAnotherSourceDuringThePause() {
        val breaks = Breaks(0, 0)
        breaks.paused(0)
        breaks.sought(400 * SECOND, 2 * HOUR)
        assertEquals(2 * HOUR, breaks.lastWatchedAt)
        assertNull(breaks.resumed(9 * HOUR, 400 * SECOND))
        breaks.paused(10 * HOUR)
        breaks.forgetPause()
        assertNull(breaks.resumed(20 * HOUR, 500 * SECOND))
    }

    @Test
    fun aPauseDuringTheRewindKeepsThePlaceReachedBefore() {
        val breaks = Breaks(600 * SECOND, 30 * SECOND)
        breaks.paused(0)
        assertEquals(575 * SECOND, breaks.resumed(2 * HOUR, 580 * SECOND))
        assertTrue(breaks.isSeenAlready(590 * SECOND))
        assertFalse(breaks.isSeenAlready(600 * SECOND))
    }
}
