package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.TitleCandidate
import com.lagradost.cloudstream4.desktop.data.TitleInfo
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitleMatchTest {
    private fun movie(id: Int, name: String, year: Int?) = TitleCandidate(id, true, listOf(name), year)
    private fun show(id: Int, name: String, year: Int?, country: String, vararg other: String) =
        TitleCandidate(id, false, listOf(name) + other, year, listOf(country))

    // As TMDB answered in December 2026
    private val offices = listOf(
        show(2316, "The Office", 2005, "US"), show(2996, "The Office", 2001, "GB"), show(128822, "The Office PL", 2021, "PL"),
        show(90762, "The Office", 2019, "IN"), show(256480, "The Office", 2024, "AU"), show(24876, "The Office", 1995, "US"),
    )
    private val dunes = listOf(
        movie(438631, "Dune", 2021), movie(693134, "Dune: Part Two", 2024), movie(841, "Dune", 1984), movie(697620, "Dune", 2020),
    )

    @Test
    fun theYearTellsRemakesApart() {
        assertEquals(841, TitleMatch.pick(dunes, "Dune", 1984)?.id)
        assertEquals(438631, TitleMatch.pick(dunes, "Dune", 2021)?.id)
        assertEquals(841, TitleMatch.pick(dunes, "Dune (1984)")?.id)
        assertEquals(438631, TitleMatch.pick(dunes, "Dune")?.id)
        assertEquals(2316, TitleMatch.pick(offices, "The Office", 2005)?.id)
        assertEquals(2996, TitleMatch.pick(offices, "The Office", 2001)?.id)
    }

    @Test
    fun theCountryTellsShowsApart() {
        assertEquals(2996, TitleMatch.pick(offices, "The Office (UK)")?.id)
        assertEquals(2996, TitleMatch.pick(offices, "The Office UK")?.id)
        assertEquals(256480, TitleMatch.pick(offices, "The Office", country = "AU")?.id)
    }

    @Test
    fun doubtfulMatchesAreNone() {
        assertEquals(null, TitleMatch.pick(dunes, "Dune", 1999))
        assertEquals(null, TitleMatch.pick(listOf(movie(1, "Planet Dune", 2021)), "Dune", 2021))
        assertEquals(null, TitleMatch.pick(listOf(movie(1, "Toy Story 3", 2010)), "Toy Story 2"))
        assertEquals(null, TitleMatch.pick(listOf(movie(1, "Rocky III", 1982)), "Rocky II"))
        // Several shows have the name and none started that year
        assertEquals(null, TitleMatch.pick(offices, "The Office", 2010))
        assertEquals(null, TitleMatch.pick(emptyList(), "Dune", 2021))
    }

    @Test
    fun aSeasonsYearStillFindsTheOnlyShowOfThatName() {
        assertEquals(1, TitleMatch.pick(listOf(show(1, "Fargo", 2014, "US")), "Fargo", 2023)?.id)
        assertEquals(null, TitleMatch.pick(listOf(show(1, "Fargo", 2014, "US")), "Fargo", 1996))
    }

    @Test
    fun namesAreComparedWithoutAccentsAndPunctuation() {
        assertTrue(TitleMatch.sameName("Marvel’s Agents of S.H.I.E.L.D.", "Marvel's Agents of SHIELD"))
        assertTrue(TitleMatch.sameName("Amélie", "Amelie"))
        assertTrue(TitleMatch.sameName("Law & Order", "Law and Order"))
        assertTrue(TitleMatch.nearName("Spider-Man: Far From Home", "Spiderman Far from Home"))
        assertFalse(TitleMatch.nearName("Dune", "Dune: Prophecy"))
        assertEquals(TitleMatch.Parts("This Is Us"), TitleMatch.split("This Is Us"))
        assertEquals(TitleMatch.Parts("Blade Runner 2049"), TitleMatch.split("Blade Runner 2049"))
        assertEquals(TitleMatch.Parts("House of Cards", 2013, "US"), TitleMatch.split("House of Cards (US) (2013)"))
    }

    @Test
    fun picksTheRightShowOfAddic7edsList() {
        val listed = listOf("The Office (UK)", "The Office (US)", "The Office (US)")
        assertEquals("The Office (US)", TitleMatch.pickListed(listed, "The Office", 2005, "US"))
        assertEquals("The Office (UK)", TitleMatch.pickListed(listed, "The Office", 2001, "GB"))
        assertEquals("The Office (US)", TitleMatch.pickListed(listed, "The Office (US)"))
        // Nothing says which one, and clearly another one
        assertEquals(null, TitleMatch.pickListed(listed, "The Office"))
        assertEquals(null, TitleMatch.pickListed(listOf("The Office (UK)"), "The Office", 2005, "US"))
        assertEquals(null, TitleMatch.pickListed(listOf("Dune: Prophecy"), "Dune", 2021))

        val flashes = listOf("The Flash", "The Flash (2014)")
        assertEquals("The Flash (2014)", TitleMatch.pickListed(flashes, "The Flash", 2014, "US"))
        assertEquals("The Flash", TitleMatch.pickListed(flashes, "The Flash", 1990, "US"))

        val movies = listOf("Dune (1984)", "Dune (2021)", "Dune (2021)", "Dune Part Two (2024)")
        assertEquals("Dune (1984)", TitleMatch.pickListed(movies, "Dune", 1984, "US"))
        assertEquals("Dune (2021)", TitleMatch.pickListed(movies, "Dune", 2021))
    }

    private inner class FakeTmdb(val all: List<TitleCandidate>, val alternative: Map<Int, List<String>> = emptyMap()) : TitleLookup.Source {
        var searches = 0
        override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean): List<TitleCandidate> {
            searches++
            return all.filter { (year == null || it.year == year) && (movie == null || it.movie == movie) }
        }
        override suspend fun otherNames(candidate: TitleCandidate) = alternative[candidate.id].orEmpty()
        override suspend fun byImdbId(imdbId: String) = all.firstOrNull { "tt00000${it.id}" == imdbId }
        override suspend fun byId(id: Int, movie: Boolean) = all.first { it.id == id && it.movie == movie }.let { it to imdbId(it) }
        override suspend fun imdbId(candidate: TitleCandidate) = "tt00000${candidate.id}"
        override val isTranslated = false
    }

    private fun find(media: MediaEntry, source: TitleLookup.Source) = runBlocking { TitleLookup.find(media, source) }

    @Test
    fun looksUpTheShowsFirstYearAndCountry() {
        assertEquals(TitleInfo("The Office", 2001, "tt000002996", "GB"), find(MediaEntry("The Office", "", "", type = TvType.TvSeries, year = 2001), FakeTmdb(offices)))
        assertEquals(TitleInfo("The Office", 2005, "tt000002316", "US"), find(MediaEntry("The Office (US)", "", "", type = TvType.TvSeries), FakeTmdb(offices)))
    }

    @Test
    fun idsOfTheExtensionAreUsedWithoutSearching() {
        val tmdb = FakeTmdb(offices)
        assertEquals("tt000002996", find(MediaEntry("The Office", "", "", type = TvType.TvSeries, imdbId = "tt000002996"), tmdb).imdbId)
        assertEquals("tt000002996", find(MediaEntry("The Office", "", "", type = TvType.TvSeries, tmdbId = 2996), tmdb).imdbId)
        // Unknown to TMDB, still what the extension says
        assertEquals("tt9999999", find(MediaEntry("Something", "", "", imdbId = "tt9999999"), tmdb).imdbId)
        assertEquals(0, tmdb.searches)
        // A TMDB id that is something else, as when a movie is called a show
        assertEquals("tt00000841", find(MediaEntry("Dune", "", "", type = TvType.Movie, year = 1984, tmdbId = 5), FakeTmdb(dunes + movie(5, "Four Rooms", 1995))).imdbId)
    }

    @Test
    fun doubtfulTitlesAreSearchedByName() {
        assertEquals(TitleInfo("Dune", 1999), find(MediaEntry("Dune", "", "", type = TvType.Movie, year = 1999), FakeTmdb(dunes)))
        // The year of a show is not sure when TMDB does not confirm it
        assertEquals(TitleInfo("The Office"), find(MediaEntry("The Office", "", "", type = TvType.TvSeries, year = 2010), FakeTmdb(offices)))
    }

    @Test
    fun findsAnimeByItsJapaneseName() {
        val titan = show(1429, "Attack on Titan", 2013, "JP", "進撃の巨人")
        val media = MediaEntry("Shingeki no Kyojin", "", "", type = TvType.Anime, year = 2013)
        assertEquals("tt000001429", find(media, FakeTmdb(listOf(titan), mapOf(1429 to listOf("Shingeki no Kyojin")))).imdbId)
        assertEquals(null, find(media, FakeTmdb(listOf(titan))).imdbId)
    }

    @Test
    fun aFailingLookupStillSearchesByName() {
        val broken = object : TitleLookup.Source by FakeTmdb(offices) {
            override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean): List<TitleCandidate> = error("offline")
        }
        assertEquals(TitleInfo("Dune", 2021), find(MediaEntry("Dune", "", "", type = TvType.Movie, year = 2021), broken))
    }

    @Test
    fun mediaSavedByEarlierVersionsStillLoads() {
        val media = mapper.readValue<MediaEntry>("""{"name":"Dune","url":"u","apiName":"a","posterUrl":null,"type":"Movie","posterHeaders":null}""")
        assertEquals(MediaEntry("Dune", "u", "a", type = TvType.Movie), media)
        assertEquals(media.copy(year = 1984), mapper.readValue<MediaEntry>(mapper.writeValueAsString(media.copy(year = 1984))))
    }
}
