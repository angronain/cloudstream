package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.FollowedShow
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.NextEpisode
import com.lagradost.cloudstream4.desktop.data.ShowLookup
import com.lagradost.cloudstream4.desktop.data.ShowSchedule
import com.lagradost.cloudstream4.desktop.data.TitleCandidate
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.Tmdb
import com.lagradost.cloudstream4.desktop.data.Upcoming
import com.lagradost.cloudstream4.desktop.data.UpcomingEntry
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.ui.Navigator
import com.lagradost.cloudstream4.desktop.ui.Route
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpcomingTest {
    private val hour = 60L * 60 * 1000
    private val now = Instant.parse("2026-12-24T12:00:00Z")
    private val paris = ZoneId.of("Europe/Paris")

    private fun show(name: String, type: TvType? = TvType.TvSeries, year: Int? = null) = MediaEntry(name, "url/$name", "site", type = type, year = year)
    private fun watched(media: MediaEntry, season: Int? = 1, episode: Int? = 1) = WatchProgress(media, "Episode", "data", season, episode)

    // As TMDB answered on 2026-12-24, shortened
    @Test
    fun readsTmdbsAnswer() {
        val running = """{"id":456,"name":"Les Simpson","status":"Returning Series","in_production":true,"origin_country":["US"],"poster_path":"/p.jpg",
            "next_episode_to_air":{"id":8011204,"name":"Épisode 13","overview":"...","air_date":"2026-12-27","episode_number":13,"season_number":38,"show_id":456}}"""
        assertEquals(ShowSchedule(456, NextEpisode(38, 13, "2026-12-27"), false, "US", "/p.jpg"), Tmdb.parseSchedule(running))
        val ended = """{"id":1396,"name":"Breaking Bad","status":"Ended","origin_country":["US"],"poster_path":null,"next_episode_to_air":null}"""
        assertEquals(ShowSchedule(1396, null, true, "US", null), Tmdb.parseSchedule(ended))
        fun next(json: String) = Tmdb.parseSchedule("""{"id":1,"next_episode_to_air":$json}""")?.next
        assertEquals(null, next("""{"air_date":null,"episode_number":1,"season_number":2}"""))
        assertEquals(null, next("""{"air_date":"","episode_number":1,"season_number":2}"""))
        assertEquals(null, next("""{"air_date":"2027-01-01","episode_number":1,"season_number":0}"""))
        assertEquals(null, Tmdb.parseSchedule("""{"success":false,"status_code":34,"status_message":"The resource you requested could not be found."}"""))
    }

    @Test
    fun followsShowsThatWereWatchedOrBookmarked() {
        val movie = show("Film", TvType.Movie)
        val history = listOf(
            watched(show("Second")), watched(show("Untyped", null)), WatchProgress(movie, null, "data"), watched(show("Private", TvType.NSFW)),
            watched(show("Left").copy(url = "elsewhere/Left")),
        )
        val bookmarks = listOf(show("Planned"), show("Second"), movie, show("Left"), show("Unknown", null))
        val followed = Upcoming.followed(history, bookmarks, mapOf("url/Left" to WatchList.Dropped))
        assertEquals(listOf("Second", "Untyped", "Planned"), followed.map { it.media.name })
        assertEquals(listOf(true, true, false), followed.map { it.progress != null })
    }

    private fun candidate(id: Int, name: String, year: Int?, country: String = "US", movie: Boolean = false) = TitleCandidate(id, movie, listOf(name), year, listOf(country))

    @Test
    fun aNameSeveralShowsHaveNeedsTheYear() {
        val offices = listOf(candidate(2316, "The Office", 2005), candidate(2996, "The Office", 2001, "GB"), candidate(90762, "The Office", 2019, "IN"))
        assertEquals(null, ShowLookup.pick(offices, "The Office", null))
        assertEquals(2316, ShowLookup.pick(offices, "The Office", 2005))
        assertEquals(2996, ShowLookup.pick(offices, "The Office", 2002))
        assertEquals(null, ShowLookup.pick(offices, "The Office", 2010))
        assertEquals(2996, ShowLookup.pick(offices, "The Office (UK)", null))
        assertEquals(2005, offices.first { it.id == ShowLookup.pick(offices, "The Office (2005)", null) }.year)
        // Two that fit as well as each other
        assertEquals(null, ShowLookup.pick(listOf(candidate(1, "Ghosts", 2020), candidate(2, "Ghosts", 2022)), "Ghosts", 2021))
    }

    @Test
    fun onlyTheSameNameCounts() {
        assertEquals(1, ShowLookup.pick(listOf(candidate(1, "Fargo", 2014), candidate(2, "Fargo", 1996, movie = true)), "Fargo", null))
        // The year of a later season
        assertEquals(1, ShowLookup.pick(listOf(candidate(1, "Fargo", 2014)), "Fargo", 2023))
        assertEquals(null, ShowLookup.pick(listOf(candidate(1, "Fargo", 2014)), "Fargo", 1996))
        assertEquals(null, ShowLookup.pick(listOf(candidate(1, "Law & Order: Special Victims Unit", 1999)), "Law & Order", 1999))
        assertEquals(null, ShowLookup.pick(listOf(candidate(1, "Some Show", 2020)), "Some Show Season 2", 2020))
    }

    private open inner class FakeTmdb(val all: List<TitleCandidate>, val other: Map<Int, List<String>> = emptyMap()) : TitleLookup.Source {
        var searches = 0
        override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean) =
            all.filter { (year == null || it.year == year) && it.movie == movie }.also { searches++ }
        override suspend fun otherNames(candidate: TitleCandidate) = other[candidate.id].orEmpty()
        override suspend fun byImdbId(imdbId: String) = all.firstOrNull { "tt00000${it.id}" == imdbId }
        override suspend fun byId(id: Int, movie: Boolean) = (all.firstOrNull { it.id == id && it.movie == movie } ?: TitleCandidate(0, movie, emptyList())) to null
        override suspend fun imdbId(candidate: TitleCandidate): String? = null
        override val isTranslated = false
    }

    @Test
    fun idsAreUsedBeforeTheName() = runBlocking {
        val tmdb = FakeTmdb(listOf(candidate(10, "Ghosts", 2019, "GB"), candidate(11, "Ghosts", 2021), candidate(12, "Ghosts", 2021, movie = true)))
        assertEquals(10, ShowLookup.find(show("Ghosts").copy(tmdbId = 10), tmdb))
        assertEquals(11, ShowLookup.find(show("Ghosts").copy(imdbId = "tt0000011"), tmdb))
        // The id of a movie is not a show
        assertEquals(null, ShowLookup.find(show("Ghosts").copy(imdbId = "tt0000012"), tmdb))
        assertEquals(0, tmdb.searches)
        // An id of something else, then the name decides
        assertEquals(null, ShowLookup.find(show("Fargo").copy(tmdbId = 10), tmdb))
        assertEquals(11, ShowLookup.find(show("Ghosts", year = 2021).copy(tmdbId = 99), tmdb))
    }

    @Test
    fun animeIsFoundByItsOtherNameOnlyWithTheYear() = runBlocking {
        val tmdb = FakeTmdb(listOf(candidate(1429, "Attack on Titan", 2013, "JP")), mapOf(1429 to listOf("Shingeki no Kyojin")))
        assertEquals(1429, ShowLookup.find(show("Shingeki no Kyojin", TvType.Anime, 2013), tmdb))
        assertEquals(null, ShowLookup.find(show("Shingeki no Kyojin", TvType.Anime), tmdb))
        assertEquals(null, ShowLookup.find(show("Something Else", TvType.Anime, 2013), tmdb))
    }

    private fun entry(id: Int, date: String, season: Int = 2, number: Int = 5, country: String? = null) =
        UpcomingEntry(id, now.toEpochMilli(), 0, now.toEpochMilli(), NextEpisode(season, number, date), country = country)

    private fun names(shows: List<FollowedShow>, entries: Map<String, UpcomingEntry>, at: Instant = now, zone: ZoneId = paris) =
        Upcoming.episodes(shows, entries, at, zone).map { it.media.name }

    @Test
    fun theSoonestIsFirstAndPastOnesAreGone() {
        val shows = listOf("Late", "Soon", "Past", "None", "Unknown", "Broken").map { FollowedShow(show(it)) }
        val entries = mapOf(
            "url/Late" to entry(1, "2027-03-01"), "url/Soon" to entry(2, "2026-12-24"), "url/Past" to entry(3, "2026-12-23"),
            "url/None" to entry(4, "2026-12-30").copy(next = null, ended = true), "url/Broken" to entry(5, "soon"),
        )
        assertEquals(listOf("Soon", "Late"), names(shows, entries))
    }

    @Test
    fun aCanceledShowStillHasItsLastEpisodes() =
        assertEquals(listOf("Last"), names(listOf(FollowedShow(show("Last"))), mapOf("url/Last" to entry(1, "2026-12-30").copy(ended = true))))

    @Test
    fun theSameShowIsListedOnceAndNotWithNumbersThatDoNotFit() {
        val a = show("A")
        val copy = a.copy(url = "other/A")
        val both = mapOf(a.url to entry(1, "2026-12-30"), copy.url to entry(1, "2026-12-30"))
        assertEquals(listOf("A"), names(listOf(FollowedShow(a, watched(a, 2, 4)), FollowedShow(copy)), both))
        // Already watched, or numbered like another show
        assertEquals(emptyList(), names(listOf(FollowedShow(a, watched(a, 2, 5)), FollowedShow(copy)), both))
        assertEquals(emptyList(), names(listOf(FollowedShow(a, watched(a, 7, 1))), both))
        assertEquals(listOf("A"), names(listOf(FollowedShow(a, watched(a, null, 1100))), both))
    }

    private fun label(airDate: String, country: String?, at: String, zone: String): String? {
        val shows = listOf(FollowedShow(show("A")))
        return Upcoming.episodes(shows, mapOf("url/A" to entry(1, airDate, country = country)), Instant.parse(at), ZoneId.of(zone))
            .singleOrNull()?.let { Upcoming.dateLabel(it.date, it.today, "en") }
    }

    @Test
    fun daysAreTheOnesWhereTheShowIsMade() {
        // Sunday evening in New York is Monday morning in Paris
        assertEquals("Today", label("2026-12-27", "US", "2026-12-28T02:00:00Z", "Europe/Paris"))
        assertEquals(null, label("2026-12-27", "US", "2026-12-28T06:00:00Z", "Europe/Paris"))
        // It is the next day in Tokyo while it is still morning in Los Angeles
        assertEquals("Today", label("2026-12-28", "JP", "2026-12-27T16:00:00Z", "America/Los_Angeles"))
        assertEquals("Tomorrow", label("2026-12-28", "JP", "2026-12-27T04:00:00Z", "America/Los_Angeles"))
        // The computer's own when the country is not known
        assertEquals("Tomorrow", label("2026-12-28", null, "2026-12-27T16:00:00Z", "America/Los_Angeles"))
        assertEquals("Today", label("2026-12-28", "XX", "2026-12-27T23:30:00Z", "Europe/Paris"))
    }

    @Test
    fun datesInEachLanguage() {
        val today = LocalDate.of(2026, 12, 24)
        fun labels(language: String) = listOf("2026-12-24", "2026-12-25", "2026-12-26", "2026-12-30", "2026-12-31", "2027-01-01", "2027-03-15", "2027-09-02")
            .map { Upcoming.dateLabel(LocalDate.parse(it), today, language) }
        val english = listOf("Today", "Tomorrow", "Saturday", "Wednesday", "December 31", "January 1", "March 15", "Sep 2, 2027")
        assertEquals(english, labels("en"))
        assertEquals(listOf("Aujourd'hui", "Demain", "Samedi", "Mercredi", "31 décembre", "1er janvier", "15 mars", "2 sept. 2027"), labels("fr"))
        assertEquals(listOf("今天", "明天", "星期六", "星期三", "12月31日", "1月1日", "3月15日", "2027年9月2日"), labels("zh"))
        // The rest of the app is in English then
        assertEquals(english, labels("de"))
    }

    @Test
    fun answersAreKeptForAboutADay() {
        val media = show("A")
        val at = now.toEpochMilli()
        val known = entry(1, "2026-12-30")
        assertTrue(Upcoming.isStale(null, media, at))
        assertFalse(Upcoming.isStale(known, media, at + 19 * hour))
        assertTrue(Upcoming.isStale(known, media, at + 20 * hour))
        val ended = known.copy(next = null, ended = true)
        assertFalse(Upcoming.isStale(ended, media, at + 100 * hour))
        assertTrue(Upcoming.isStale(ended, media, at + 7 * 24 * hour))
        val missing = UpcomingEntry(null, at)
        assertFalse(Upcoming.isStale(missing, media, at + 48 * hour))
        assertTrue(Upcoming.isStale(missing, media, at + 72 * hour))
        // The page told more about it since
        assertTrue(Upcoming.isStale(missing, media.copy(tmdbId = 5), at + 1))
        assertTrue(Upcoming.isStale(known, media.copy(year = 2020), at + 1))
        assertFalse(Upcoming.isStale(known.copy(knowledge = 2), media, at + 1))
    }

    @Test
    fun onlyAsksForWhatIsMissing() = runBlocking {
        val at = now.toEpochMilli()
        val shows = listOf("Fresh", "Old", "New", "NewCopy", "Nowhere").map { FollowedShow(show(it)) }
        val saved = mutableMapOf("url/Fresh" to entry(1, "2026-12-30"), "url/Old" to entry(2, "2026-12-01").copy(checkedAt = at - 30 * hour))
        val lookups = mutableListOf<String>()
        val asked = mutableListOf<Int>()
        val worked = Upcoming.refresh(shows, saved.toMap(), at, { media ->
            lookups += media.name
            if (media.name == "Nowhere") null else 3
        }, { id ->
            asked += id
            ShowSchedule(id, NextEpisode(1, 2, "2027-01-0$id"), false, "US", null)
        }) { url, entry -> saved[url] = entry }
        assertTrue(worked)
        assertEquals(listOf("New", "NewCopy", "Nowhere"), lookups.sorted())
        assertEquals(listOf(2, 3), asked.sorted())
        assertEquals("2027-01-02", saved.getValue("url/Old").next?.airDate)
        assertEquals(at, saved.getValue("url/Old").checkedAt)
        assertEquals(null, saved.getValue("url/Nowhere").showId)
        assertTrue(shows.none { Upcoming.isStale(saved[it.media.url], it.media, at + hour) })
    }

    @Test
    fun aFailureKeepsWhatWasKnownAndStopsAsking() = runBlocking {
        val at = now.toEpochMilli()
        val shows = (1..40).map { FollowedShow(show("$it")) }
        var requests = 0
        val worked = Upcoming.refresh(shows, emptyMap(), at, { requests++; error("offline") }, { error("offline") }) { _, _ -> error("nothing to save") }
        assertFalse(worked)
        assertTrue(requests < 10, "$requests requests")
    }

    @Test
    fun theCacheIsReadBack() {
        val file = File.createTempFile("upcoming", ".json").apply { deleteOnExit() }
        val entries = mapOf("a" to entry(1, "2026-12-30", country = "US"), "b" to UpcomingEntry())
        mapper.writeValue(file, entries)
        assertEquals(entries, Upcoming.read(file))
        file.writeText("not json")
        assertEquals(emptyMap(), Upcoming.read(file))
        assertEquals(entry(1, "2026-12-30"), mapper.readValue<UpcomingEntry>(mapper.writeValueAsString(entry(1, "2026-12-30"))))
    }

    @Test
    fun aPageOpenedFromOutsideDoesNotStopTheVideo() {
        val page = Route.Result(show("A"))
        val player = Route.Player(show("B"), emptyList(), 0)
        val navigator = Navigator()
        navigator.open(page)
        navigator.open(page)
        assertEquals(listOf<Route>(page), navigator.stack.toList())
        navigator.push(player)
        navigator.open(page)
        assertEquals(listOf(page, player), navigator.stack.toList())
        navigator.open(Route.Result(show("C")))
        assertEquals<Route?>(player, navigator.current)
        navigator.back()
        assertEquals<Route?>(Route.Result(show("C")), navigator.current)
    }
}
