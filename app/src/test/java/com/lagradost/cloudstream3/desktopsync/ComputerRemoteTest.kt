package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream4.sync.RemoteAction
import com.lagradost.cloudstream4.sync.RemoteState
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerRemoteTest {
    private val film = RemoteState(
        title = SyncTitle("https://example.com/show", "Example", "Show"), playing = true, positionMs = 60_000, lengthMs = 600_000,
        volume = 80, maxVolume = 200, sleepMs = 120_000,
    )
    private val shown = ComputerShown("pc", "Computer", film, at = 1_000, told = film, isConnected = true)

    @Test
    fun placeCountsOnOnlyWhileItPlaysAndIsConnected() {
        assertEquals(65_000, shown.positionMs(6_000))
        assertEquals(600_000, shown.positionMs(10_000_000))
        assertEquals(60_000, shown.copy(isConnected = false).positionMs(6_000))
        assertEquals(60_000, shown.copy(state = film.copy(playing = false)).positionMs(6_000))
        assertEquals(60_000, shown.copy(state = film.copy(buffering = true)).positionMs(6_000))
        assertEquals(115_000L, shown.sleepMs(6_000))
        assertEquals(0L, shown.sleepMs(500_000))
    }

    @Test
    fun whatIsPressedShowsAtOnce() {
        fun after(action: RemoteAction, value: Long? = null, track: String? = null) = shown.pressed(action, value, track, 6_000)
        val paused = after(RemoteAction.Pause)
        assertEquals(false, paused.state?.playing)
        // It stays where it was when it was pressed, and the timer goes on
        assertEquals(65_000, paused.positionMs(20_000))
        assertEquals(101_000L, paused.sleepMs(20_000))
        assertEquals(75_000, after(RemoteAction.SeekBy, 10_000).positionMs(6_000))
        assertEquals(0, after(RemoteAction.SeekBy, -100_000).positionMs(6_000))
        assertEquals(600_000, after(RemoteAction.SeekTo, 9_000_000).positionMs(6_000))
        assertEquals(200, after(RemoteAction.Volume, 500).state?.volume)
        assertNull(after(RemoteAction.Sleep, 0).state?.sleepMs)
        assertEquals(30 * 60_000L, after(RemoteAction.Sleep, 30).state?.sleepMs)
        assertEquals("2", after(RemoteAction.Subtitle, track = "2").state?.subtitleId)
        assertNull(after(RemoteAction.Subtitle).state?.subtitleId)
        // What the computer said itself stays, so that waiting for it to pause does not end early
        assertEquals(true, paused.told?.playing)
        // What comes next only the computer knows, and without a connection nothing was sent
        assertSame(shown, after(RemoteAction.Next))
        val lost = shown.copy(isConnected = false)
        assertSame(lost, lost.pressed(RemoteAction.Pause, null, null, 6_000))
    }

    private fun episode(data: String, season: Int?, number: Int, type: TvType = TvType.TvSeries) = ResultEpisode(
        "Show", null, null, number, season, season, data, "Example", number, 0, 0, 0, null, null, null, type, 0, VideoWatchState.None,
    )

    @Test
    fun goesOnWithTheSameEpisode() {
        val episodes = listOf(episode("a", 1, 1), episode("b", 1, 2), episode("c", 2, 1), episode("d", 2, 2))
        fun pick(hash: String?, season: Int?, number: Int?, from: List<ResultEpisode> = episodes) =
            ComputerRemote.pick(ComputerRemote.HandOver(hash, season, number, 0, 0), from, { it.data }, { it.seasonIndex }, { it.episode })?.data
        assertEquals("c", pick(SyncRecord.dataHash("c"), 1, 1))
        // An extension that puts something new into it each time
        assertEquals("d", pick(SyncRecord.dataHash("other"), 2, 2))
        assertNull(pick(null, 3, 1))
        assertNull(pick(null, null, null))
        assertEquals("a", pick(null, 1, 1, listOf(episode("a", null, 1))))
        assertEquals("film", pick(SyncRecord.dataHash("other"), null, null, listOf(episode("film", null, 0, TvType.Movie))))
    }

    @Test
    fun asksForTheEpisodeByItsHashOnly() {
        val asked = ComputerRemote.request("https://example.com/show", episode("https://me:secret@example.com/1", 2, 3), null, 2020, 50_000, 100_000)!!
        assertTrue("secret" !in asked.toString())
        assertEquals(SyncRecord.dataHash("https://me:secret@example.com/1"), asked.hash)
        assertEquals(listOf<Any?>(2, 3, 50_000L, 100_000L, false), listOf(asked.season, asked.episode, asked.positionMs, asked.durationMs, asked.movie))
        // Watched to the end starts again
        assertNull(ComputerRemote.request("https://example.com/show", episode("a", 2, 3), null, null, 99_000, 100_000)!!.positionMs)
        // A password in the address stays here
        assertNull(ComputerRemote.request("https://me:secret@example.com/show", episode("a", 1, 1), null, null, 0, 0))
        assertNull(ComputerRemote.request("https://example.com/show", episode("a", 1, 1), "https://me:secret@example.com/p.jpg", null, 0, 0)!!.title.poster)
    }
}
