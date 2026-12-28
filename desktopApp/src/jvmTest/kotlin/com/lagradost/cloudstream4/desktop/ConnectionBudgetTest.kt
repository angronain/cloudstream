package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.Use
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionBudgetTest {
    private var now = 1_000_000L
    private val budget = ConnectionBudget({ now })
    private val url = "https://a.example/v.mp4"

    /** The connections it ends up with at a host that gives [speed] for a number of them, and the most it tried */
    private fun tune(tuner: SpeedTuner, seconds: Int, speed: (Int) -> Double): Pair<Int, Int> {
        var bytes = 0.0
        var time = 0L
        var most = 0
        while (time < seconds * 1000L) {
            val open = tuner.target
            most = maxOf(most, open)
            bytes += speed(open) / 10
            time += 100
            tuner.tick(time, bytes.toLong(), open)
        }
        return tuner.target to most
    }

    @Test
    fun connectionsAreAddedWhileTheyHelp() {
        assertEquals(6 to 6, tune(SpeedTuner(), 30) { it * 1e6 })
        // Three get no more than two
        assertEquals(2 to 3, tune(SpeedTuner(), 50) { minOf(it, 2) * 1e6 })
        assertEquals(4 to 5, tune(SpeedTuner(), 50) { minOf(it, 4) * 1e6 })
        // Only a little faster is not worth it
        assertEquals(2 to 3, tune(SpeedTuner(), 50) { 2e6 + it * 5e4 })
        // It starts from what was best a moment ago
        assertEquals(4 to 4, tune(SpeedTuner(4), 50) { it * 1e6 })
    }

    @Test
    fun aFullBufferSaysNothingAboutTheHost() {
        val tuner = SpeedTuner()
        for (time in 0L..60_000L step 100) tuner.tick(time, 0, 2, isHeldBack = true)
        assertEquals(2, tuner.target)
        assertFalse(tuner.isSettled)
    }

    @Test
    fun aHostNeverGetsMoreThanSix() {
        val one = budget.transfer(url, Use.Download)
        val slots = List(8) { if (it == 0) one.first {} else one.oneMore {} }
        assertEquals(6, slots.count { it != null })
        var hungUp = 0
        val more = slots.drop(1).filterNotNull()
        one.close()
        assertTrue(more.all { it.isRevoked })
        val a = budget.transfer(url, Use.Download)
        a.first { hungUp += 100 }
        repeat(5) { a.oneMore { hungUp++ } }
        // Another one at the same host takes half of them, one at another host none
        budget.transfer("https://b.example/", Use.Download)
        assertEquals(0, hungUp)
        budget.transfer("https://a.example/other", Use.Download)
        assertEquals(3, hungUp)
        assertEquals(3, a.open)
    }

    @Test
    fun whatIsWatchedGoesFirst() {
        val download = budget.transfer("https://b.example/", Use.Download)
        download.first {}
        assertNotNull(download.oneMore {})
        budget.watching()
        assertEquals(1, download.open)
        assertNull(download.oneMore {})
        now += 11_000
        assertNotNull(download.oneMore {})

        assertFalse(budget.isStarving)
        budget.starving()
        assertTrue(budget.isStarving)
        now += 3_000
        assertFalse(budget.isStarving)
    }

    @Test
    fun aHostThatRefusesGetsOneForAWhile() {
        val watched = budget.transfer(url, Use.Playback)
        watched.first {}
        watched.oneMore {}
        val download = budget.transfer(url, Use.Download)
        assertEquals(1, download.allowed)
        watched.refused("HTTP 429", retryAfterMs = 5_000)
        assertEquals(1, watched.open)
        assertNull(watched.oneMore {})
        assertEquals(5_000, watched.quietMs)
        // That one is for the player
        assertEquals(0, download.allowed)
        assertTrue(budget.transfer(url, Use.Playback).isLimited)
        assertEquals(6, budget.transfer("https://b.example/", Use.Playback).allowed)
        now += ConnectionBudget.LIMITED_MS + 1
        assertFalse(watched.isLimited)
        // Longer the second time
        watched.refused("HTTP 429")
        now += ConnectionBudget.LIMITED_MS + 1
        assertTrue(watched.isLimited)
        now += ConnectionBudget.LIMITED_MS
        assertFalse(watched.isLimited)
        // And as long as the host says
        watched.refused("HTTP 429", retryAfterMs = 3_600_000)
        now += 3_500_000
        assertTrue(watched.isLimited)
    }

    @Test
    fun turnedOffThereIsOneForEach() {
        val off = ConnectionBudget({ now }, isOn = { false })
        off.starving()
        assertFalse(off.isStarving)
        off.transfer(url, Use.Playback)
        val download = off.transfer(url, Use.Download)
        assertEquals(1, download.allowed)
        download.refused("HTTP 429")
        assertEquals(1, download.allowed)
    }

    @Test
    fun retryAfterIsSecondsOrADate() {
        assertEquals(120_000, ConnectionBudget.retryAfterMs("120"))
        assertEquals(60_000, ConnectionBudget.retryAfterMs("Thu, 01 Jan 1970 00:02:00 GMT", now = 60_000))
        assertEquals(0, ConnectionBudget.retryAfterMs("Thu, 01 Jan 1970 00:00:00 GMT", now = 60_000))
        assertNull(ConnectionBudget.retryAfterMs("soon"))
        assertNull(ConnectionBudget.retryAfterMs(null as String?))
        assertTrue(listOf(403, 429, 503, 509).all(ConnectionBudget::isRefusal))
        assertFalse(listOf(200, 206, 404, 410, 416, 500, 502).any(ConnectionBudget::isRefusal))
    }
}
