package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.ui.episodeRoute
import com.lagradost.cloudstream4.sync.RemotePlay
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which episode "Play on the computer" opens there */
class PhoneRequestTest {
    private val api = object : MainAPI() {
        override var name = "Test"
        override var mainUrl = "https://test"
    }
    private val media = MediaEntry("Title", "https://test/a", "Test", null)

    @Before
    fun start() = TestHome.use()

    private val show = runBlocking {
        api.newTvSeriesLoadResponse("Title", media.url, TvType.TvSeries, listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2, 2 to 3).map { (s, e) ->
            api.newEpisode("https://test/s$s/e$e") { season = s; episode = e }
        })
    }

    private fun play(data: String?, season: Int? = null, episode: Int? = null) =
        RemotePlay(SyncTitle(media.url, "Test", "Title"), season = season, episode = episode, hash = data?.let(SyncRecord::dataHash))

    private fun found(play: RemotePlay) = episodeRoute(show, media, play)?.let { it.playlist[it.index] }?.run { season to episode }

    @Test
    fun theSameEpisode() {
        assertEquals(2 to 2, found(play("https://test/s2/e2")))
        // Its season goes on after it
        assertEquals(3, episodeRoute(show, media, play("https://test/s2/e2"))!!.playlist.size)
        // What it is called wins over the numbers, which not every extension has
        assertEquals(1 to 2, found(play("https://test/s1/e2", 2, 3)))
    }

    @Test
    fun anExtensionOfAnotherVersionCallsItSomethingElse() {
        assertEquals(2 to 1, found(play("https://test/other", 2, 1)))
        assertNull(found(play("https://test/other", 3, 1)))
        assertNull(found(play("https://test/other")))
    }

    @Test
    fun onlyThePage() = assertNull(found(play(null, 1, 1)))

    @Test
    fun aMovieIsAlwaysTheOne() {
        val movie = runBlocking { api.newMovieLoadResponse("Title", media.url, TvType.Movie, "https://test/movie") }
        val route = episodeRoute(movie, media, play("https://test/other"))!!
        assertEquals("https://test/movie", route.playlist.single().data)
        assertNull(route.playlist.single().episode)
    }
}
