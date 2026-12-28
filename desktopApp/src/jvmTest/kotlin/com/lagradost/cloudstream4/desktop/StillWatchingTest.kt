package com.lagradost.cloudstream4.desktop

import androidx.compose.ui.input.key.Key
import com.lagradost.cloudstream4.desktop.data.WatchCounter
import com.lagradost.cloudstream4.desktop.player.StillWatching
import com.lagradost.cloudstream4.desktop.ui.isAnswer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StillWatchingTest {
    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }

    /** How many episodes of [minutes] play before it asks, with [each] called in the middle of every one */
    private fun episodesUntilAsked(minutes: Long, onTv: Boolean = false, each: StillWatching.(Int) -> Unit = {}): Int? {
        var now = 0L
        val watching = StillWatching { now }
        watching.sign()
        for (episode in 1..60) {
            now += minutes * MINUTE / 2
            watching.each(episode)
            now += minutes * MINUTE / 2
            if (watching.asks(onTv)) return episode
            watching.nextStartedByItself()
        }
        return null
    }

    @Test
    fun asksAfterAFewEpisodesAndHours() {
        assertEquals(6, episodesUntilAsked(22))
        assertEquals(4, episodesUntilAsked(45))
        assertEquals(4, episodesUntilAsked(58))
        // Long ones: the hours are enough
        assertEquals(3, episodesUntilAsked(85))
        assertEquals(2, episodesUntilAsked(130))
    }

    @Test
    fun aTvIsAskedLater() {
        assertEquals(11, episodesUntilAsked(22, onTv = true))
        assertEquals(6, episodesUntilAsked(45, onTv = true))
    }

    @Test
    fun anySignStartsOver() {
        assertEquals(7, episodesUntilAsked(45) { if (it == 4) sign() })
        assertEquals(null, episodesUntilAsked(45) { sign() })
        assertEquals(null, episodesUntilAsked(45) { pointerAt(100 * (it % 2), 0) })
    }

    @Test
    fun aShakingTableIsNobody() {
        assertEquals(4, episodesUntilAsked(45) { pointerAt(500 + it % 3, 300 - it % 2) })
        assertEquals(null, episodesUntilAsked(45) { pointerAt(500 + 40 * it, 300) })
    }

    @Test
    fun keysOfShortcutsAndEscapeAreNoAnswer() {
        assertTrue(listOf(Key.Spacebar, Key.Enter, Key.N, Key.DirectionRight, Key.F).all(::isAnswer))
        assertFalse(listOf(Key.Escape, Key.MetaLeft, Key.ShiftRight).any(::isAnswer))
    }

    @Test
    fun theWaitIsNotWatched() {
        val counter = WatchCounter()
        var watched = 0L
        for (second in 0..60) watched += counter.tick(second * 1_000L, second * 1_000L, 60_000, playing = second < 60, rate = 1f).watchedMs
        val atTheEnd = watched
        for (second in 61L..20_000L) watched += counter.tick(second * 1_000, 60_000, 60_000, playing = false, rate = 1f).watchedMs
        assertEquals(atTheEnd, watched)
    }
}
