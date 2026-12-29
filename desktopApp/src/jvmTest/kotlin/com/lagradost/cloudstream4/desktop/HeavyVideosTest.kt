package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.player.HeavyVideos
import com.lagradost.cloudstream4.desktop.player.LateWatch
import com.lagradost.cloudstream4.desktop.player.PictureCount
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LateWatchTest {
    /** The second in which the video was too much, null if never. [perSecond] tells how many pictures were shown and late in each. */
    private fun run(seconds: Int, plays: (Int) -> Boolean = { true }, clock: (Int) -> Long = { it * 1000L }, perSecond: (Int) -> Pair<Int, Int>): Int? {
        val watch = LateWatch()
        var shown = 0
        var late = 0
        for (second in 0 until seconds) {
            val (more, moreLate) = perSecond(second)
            shown += more
            late += moreLate
            if (watch.next(second * 1000L, clock(second), PictureCount(3840, 2160, true, 24.0, shown, late), plays(second))) return second
        }
        return null
    }

    @Test
    fun `a video that plays well is left alone`() {
        assertNull(run(600) { 24 to 0 })
        // What a fast Mac does at the start, and one late now and then
        assertNull(run(600) { if (it < 3) 14 to 9 else if (it % 3 == 0) 23 to 1 else 24 to 0 })
        // Something else needed the processor for a moment
        assertNull(run(600) { if (it % 60 in 20..23) 4 to 20 else 24 to 0 })
    }

    @Test
    fun `one that is too much is noticed soon`() {
        // As measured with 4K on the slow cores of a Mac, and on one thread
        assertTrue(run(60) { 2 to 7 }!! in 7..12)
        assertTrue(run(60) { 14 to 17 }!! in 7..12)
        // Not smooth, but not that bad either
        assertTrue(run(60) { 19 to 5 }!! in 10..18)
    }

    @Test
    fun `only seconds in which it just plays count`() {
        assertNull(run(600, plays = { it % 6 != 0 }) { 5 to 19 })
        // Jumping around
        assertNull(run(600, clock = { it * 20_000L }) { 5 to 19 })
        // The clock stands still, it waits for the network
        assertNull(run(600, clock = { 0 }) { 5 to 19 })
    }
}

class HeavyVideosTest {
    private val file = File.createTempFile("computer", ".json").also { it.delete() }
    private var now = 1_000_000_000_000L
    private val heavy = HeavyVideos(JsonFileStore(file)) { now }

    @AfterTest
    fun delete() {
        file.delete()
    }

    private fun link(name: String, quality: Int) = runBlocking {
        newExtractorLink("Source", name, "https://example.com/watch", ExtractorLinkType.VIDEO) { this.quality = quality }
    }

    @Test
    fun `the same or more is too much, less is tried`() {
        assertFalse(heavy.isTooMuch(3840L * 2160, true, 24.0))
        heavy.add(3840, 2160, tenBit = true, perSecond = 24.0)
        assertTrue(heavy.isTooMuch(3840L * 2160, true, 23.976))
        assertTrue(heavy.isTooMuch(3840L * 2160, true, 60.0))
        assertFalse(heavy.isTooMuch(3840L * 2160, false, 24.0))
        assertFalse(heavy.isTooMuch(1920L * 1080, true, 24.0))
    }

    @Test
    fun `links say it in their name`() {
        heavy.add(1920, 1080, tenBit = true, perSecond = 60.0)
        assertTrue(heavy.isTooMuch(link("AV1 60fps", 1080)))
        assertTrue(heavy.isTooMuch(link("AV1 1080p60", 1080)))
        assertFalse(heavy.isTooMuch(link("AV1 8bit 60fps", 1080)))
        assertFalse(heavy.isTooMuch(link("AV1", 1080)))
        assertFalse(heavy.isTooMuch(link("AV1 60fps", 0)))
        heavy.add(1920, 1080, tenBit = true, perSecond = 24.0)
        assertTrue(heavy.isTooMuch(link("AV1", 1080)))
        assertFalse(heavy.isTooMuch(link("AV1", 720)))
        // Only AV1 is
        assertFalse(heavy.isTooMuch(link("x265", 1080)))
    }

    @Test
    fun `it is kept in the file and forgotten after a while`() {
        val store = JsonFileStore(file)
        HeavyVideos(store) { now }.add(3840, 1600, tenBit = false, perSecond = 0.0)
        store.flush()
        val next = HeavyVideos(JsonFileStore(file)) { now }
        assertTrue(next.isTooMuch(3840L * 1600, false, 24.0))
        now += 91L * 24 * 3600 * 1000
        assertFalse(next.isTooMuch(3840L * 1600, false, 24.0))
        assertEquals(false, next.isTooMuch(link("AV1", 2160)))
    }
}
