package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The numbers have to be those of ResultViewModel2.postEpisodes, or progress ends up on another episode */
@Suppress("DEPRECATION_ERROR", "DEPRECATION")
class TitlePagesTest {
    private fun episode(data: String, season: Int?, episode: Int?) = Episode(data).apply {
        this.season = season
        this.episode = episode
    }

    @Test
    fun shows() {
        val response = TvSeriesLoadResponse(
            "Title", "https://test/a", "Test", TvType.TvSeries,
            listOf(episode("s2e1", 2, 1), episode("s1e2", 1, 2), episode("s1e1", 1, 1), episode("again", 1, 1)),
        ).apply { seasonNames = listOf(SeasonData(2, displaySeason = 5)) }
        val page = phoneTitle(response, "https://test/asked", 1000)
        assertEquals(listOf("https://test/a", "https://test/asked"), page.urls)
        assertEquals(listOf("s1e1" to 101_002, "s1e2" to 101_003, "s2e1" to 201_002), page.episodes.map { it.data to it.id })
        assertEquals(listOf(1, 1, 5), page.episodes.map { it.shownSeason })
        // Without numbers the place in the list counts
        val plain = TvSeriesLoadResponse("Title", "https://test/a", "Test", TvType.TvSeries, listOf(episode("a", null, null), episode("b", null, null)))
        assertEquals(listOf(1002, 1003), phoneTitle(plain, plain.url, 1000).episodes.map { it.id })
    }

    @Test
    fun animeWithDub() {
        val response = AnimeLoadResponse(name = "Title", url = "https://test/a", apiName = "Test", type = TvType.Anime).apply {
            episodes = mutableMapOf(DubStatus.Subbed to listOf(episode("sub", null, 3)), DubStatus.Dubbed to listOf(episode("dub", 2, 3)))
        }
        assertEquals(listOf("sub" to 1003, "dub" to 1_021_003), phoneTitle(response, response.url, 1000).episodes.map { it.data to it.id })
    }

    @Test
    fun moviesAndLive() {
        val movie = phoneTitle(MovieLoadResponse("Title", "https://test/a", "Test", TvType.Movie, "data"), "https://test/a", 1000)
        assertTrue(movie.movie)
        assertEquals(listOf("data" to 1000), movie.episodes.map { it.data to it.id })
        val live = LiveStreamLoadResponse("Title", "https://test/a", "Test", "data", type = TvType.Live)
        assertTrue(phoneTitle(live, live.url, 1000).episodes.isEmpty())
    }
}
