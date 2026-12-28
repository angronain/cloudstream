package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.AgeRating
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.TitleAges
import com.lagradost.cloudstream4.desktop.data.TitleCandidate
import com.lagradost.cloudstream4.desktop.data.TitleToRate
import com.lagradost.cloudstream4.desktop.data.Tmdb
import com.lagradost.cloudstream4.desktop.data.TmdbRatings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContentLimitTest {
    init {
        TestHome.use()
    }

    private val dir = Files.createTempDirectory("ages").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `ratings are ages`() {
        fun check(country: String, vararg ages: Pair<String, Int?>) = ages.forEach { (rating, age) -> assertEquals(age, AgeRating.age(country, rating), "$country $rating") }
        check("US", "G" to 0, "PG" to 7, "PG-13" to 13, "R" to 17, "NC-17" to 18, "TV-Y" to 0, "TV-Y7" to 7, "TV-PG" to 10, "TV-14" to 14, "TV-MA" to 17, "NR" to null, "" to null, "12" to null)
        check("FR", "U" to 0, "TP" to 0, "10" to 10, "12" to 12, "16" to 16, "18" to 18, "-12" to 12)
        check("GB", "U" to 0, "PG" to 7, "12A" to 12, "12" to 12, "15" to 15, "18" to 18, "R18" to 18)
        check("DE", "0" to 0, "6" to 6, "12" to 12, "16" to 16, "18" to 18, "FSK 16" to 16)
        check("CA", "14A" to 14, "18A" to 18, "R" to 18)
        check("AU", "M" to 15, "MA 15+" to 15, "R 18+" to 18)
        check("BR", "L" to 0, "14" to 14)
        check("JP", "G" to 0, "PG12" to 12, "R18+" to 18)
        check("IN", "U" to 0, "UA" to 12, "A" to 18)
        check("ES", "A" to 0, "APTA" to 0, "16" to 16)
        check("IT", "T" to 0, "VM14" to 14, "14+" to 14)
        check("PT", "M/12" to 12)
        // The same letter is about something else elsewhere, and unknown ones are not guessed
        check("SE", "Btl" to 0, "11" to 11)
        check("XX", "A" to null, "R" to null, "Unrated" to null, "16" to 16, "99" to null)
    }

    @Test
    fun `the user's country goes first, then the larger ones, then the strictest`() {
        val ratings = mapOf("US" to listOf("R"), "FR" to listOf("12"), "GB" to listOf("15"))
        assertEquals(12, AgeRating.age(ratings, "FR"))
        assertEquals(12, AgeRating.age(ratings, "fr"))
        assertEquals(17, AgeRating.age(ratings, "ES"))
        assertEquals(17, AgeRating.age(ratings, ""))
        assertEquals(15, AgeRating.age(mapOf("FR" to listOf("NR"), "US" to listOf("NR"), "GB" to listOf("15")), "FR"))
        assertEquals(16, AgeRating.age(mapOf("SE" to listOf("11"), "FI" to listOf("K-16")), "FR"))
        assertEquals(18, AgeRating.age(mapOf("FR" to listOf("12", "18")), "FR"), "a longer version may be rated higher")
        assertNull(AgeRating.age(mapOf("US" to listOf("NR")), "FR"))
        assertNull(AgeRating.age(emptyMap(), "FR"))
    }

    @Test
    fun `an extension's rating can only forbid`() {
        assertEquals(17, AgeRating.atLeast("TV-MA"))
        assertEquals(7, AgeRating.atLeast("PG"))
        assertEquals(16, AgeRating.atLeast("16+"))
        assertNull(AgeRating.atLeast("Good"))
    }

    @Test
    fun `TMDB's answers for movies and shows`() {
        val movie = """{"id":5,"results":[{"iso_3166_1":"US","release_dates":[{"certification":"","type":1},{"certification":"PG-13","type":3}]},
            {"iso_3166_1":"FR","release_dates":[{"certification":"TP"},{"certification":"TP"}]},{"iso_3166_1":"NL","release_dates":[{"certification":""}]}]}"""
        assertEquals(mapOf("US" to listOf("PG-13"), "FR" to listOf("TP")), Tmdb.parseAgeRatings(movie, 5))
        val show = """{"results":[{"descriptors":[],"iso_3166_1":"DE","rating":"16"},{"iso_3166_1":"US","rating":"TV-MA"}],"id":9}"""
        assertEquals(mapOf("DE" to listOf("16"), "US" to listOf("TV-MA")), Tmdb.parseAgeRatings(show, 9))
        assertFails { Tmdb.parseAgeRatings("""{"success":false,"status_code":34}""", 9) }
    }

    /** The Android app reads the same answers with a client of its own */
    @Test
    fun `phones and TVs understand TMDB the same way`() = runBlocking {
        val asked = ArrayList<String>()
        val source = TmdbRatings({ "fr" }, { name -> "de".takeIf { name == "Site" } }) { path, params ->
            asked += "$path ${params["query"] ?: ""}${params["year"] ?: ""}".trim()
            when (path) {
                "search/movie" -> """{"page":1,"results":[{"id":5,"title":"Dune","original_title":"Dune","release_date":"2021-09-15","vote_count":900,"adult":false,"genre_ids":[1]}]}"""
                "search/multi" -> """{"results":[{"id":1,"media_type":"person","name":"Dune"},{"id":9,"media_type":"tv","name":"Dune","first_air_date":"","origin_country":["US"]}]}"""
                "movie/5" -> """{"id":5,"title":"Dune","release_date":"2021-09-15","runtime":155,"production_countries":[]}"""
                "find/tt1160419" -> """{"movie_results":[{"id":5,"title":"Dune","release_date":"2021-09-15"}],"tv_results":[]}"""
                "movie/5/release_dates" -> """{"id":5,"results":[{"iso_3166_1":"US","release_dates":[{"certification":"","type":1},{"certification":"PG-13","type":3}]}]}"""
                "movie/5/alternative_titles" -> """{"id":5,"titles":[{"iso_3166_1":"US","title":"Dune: Part One","type":""}]}"""
                else -> """{"success":false,"status_code":34}"""
            }
        }
        val dune = TitleCandidate(5, true, listOf("Dune"), 2021, votes = 900)
        assertEquals(listOf(dune), source.candidates("Dune", 2021, true, null))
        assertEquals(listOf(TitleCandidate(9, false, listOf("Dune"), null, listOf("US"))), source.candidates("Dune", null, null, "en"))
        assertEquals(dune.copy(votes = 0), source.byId(5, true))
        assertEquals(dune.copy(votes = 0), source.byImdbId("tt1160419"))
        assertEquals(mapOf("US" to listOf("PG-13")), source.ratings(5, true))
        assertEquals(listOf("Dune: Part One"), source.otherNames(dune))
        assertFails { source.ratings(6, true) }
        assertFails { source.byId(6, true) }
        assertEquals(listOf("en", "de"), source.otherLanguages(card("Dune")))
        assertEquals("search/movie Dune2021", asked.first())
        val ages = TitleAges(JsonFileStore(File(dir, "phone.json")), source, { "US" })
        assertEquals(listOf<Int?>(13), ages.find(card("Dune", 2021)))
    }

    private class Fake(val titles: List<TitleCandidate> = emptyList(), val ratings: Map<Int, String> = emptyMap()) : TitleAges.Source {
        val calls = AtomicInteger()
        var fails = false
        val atOnce = AtomicInteger()
        val most = AtomicInteger()
        private suspend fun <T> answer(value: () -> T): T {
            calls.incrementAndGet()
            most.accumulateAndGet(atOnce.incrementAndGet(), ::maxOf)
            try {
                delay(5)
                if (fails) throw IOException("no connection")
                return value()
            } finally {
                atOnce.decrementAndGet()
            }
        }
        override suspend fun candidates(name: String, year: Int?, movie: Boolean?, language: String?) =
            answer { titles.filter { (movie == null || it.movie == movie) && (year == null || it.year == year) && it.names.any { n -> n.contains(name, true) } } }
        override suspend fun otherNames(candidate: TitleCandidate) = answer { listOf("Other ${candidate.id}") }
        override suspend fun byImdbId(imdbId: String) = answer { titles.firstOrNull { "tt0000${it.id}" == imdbId } }
        override suspend fun byId(id: Int, movie: Boolean) = answer { titles.first { it.id == id && it.movie == movie } }
        override suspend fun ratings(id: Int, movie: Boolean) = answer { ratings[id]?.let { mapOf("US" to listOf(it)) }.orEmpty() }
        override fun otherLanguages(title: TitleToRate) = listOf("en")
    }

    private var now = 1_000_000_000_000L
    private fun ages(source: Fake) = TitleAges(JsonFileStore(File(dir, "ages.json")), source, { "US" }, { now })
    private fun candidate(id: Int, name: String, year: Int?, movie: Boolean = true, votes: Int = 100) = TitleCandidate(id, movie, listOf(name), year, votes = votes)
    private fun card(name: String, year: Int? = null, type: TvType = TvType.Movie) = RatedTitle.of(MediaEntry(name, "url", "Site", type = type, year = year))

    @Test
    fun `only a known and allowed rating is shown`() = runBlocking {
        val source = Fake(listOf(candidate(1, "Bright", 2010), candidate(2, "Dark", 2011), candidate(3, "Blank", 2012)), mapOf(1 to "G", 2 to "R", 3 to "NR"))
        val ages = ages(source)
        assertEquals(listOf<Int?>(0), ages.find(card("Bright")))
        assertEquals(listOf<Int?>(17), ages.find(card("Dark")))
        assertEquals(listOf<Int?>(null), ages.find(card("Blank")))
        assertEquals(emptyList(), ages.find(card("Nobody knows")))
        assertTrue(ContentLimit.isAllowed(listOf(0), 0))
        assertTrue(ContentLimit.isAllowed(listOf(13, 7), 13))
        assertFalse(ContentLimit.isAllowed(listOf(17), 16))
        assertFalse(ContentLimit.isAllowed(listOf(0, null), 16))
        assertFalse(ContentLimit.isAllowed(emptyList(), 18))
    }

    @Test
    fun `without a limit nothing is looked up, and adult titles and channels never pass one`() = runBlocking {
        val adult = MediaEntry("X", "url", "Site", type = TvType.NSFW)
        assertTrue(ContentLimit.allows(RatedTitle.of(adult), null))
        assertEquals(true, ContentLimit.known(RatedTitle.of(adult), null))
        assertEquals(false, ContentLimit.known(RatedTitle.of(adult), 18))
        assertFalse(ContentLimit.allows(RatedTitle.of(adult), 18))
        assertFalse(ContentLimit.allows(RatedTitle.of(adult.copy(type = TvType.Live)), 18))
    }

    @Test
    fun `titles of the same name must all be allowed`() {
        val kids = candidate(1, "Coraline", 2009, votes = 5000)
        val horror = candidate(2, "Coraline", 1980, votes = 4000)
        val unknown = candidate(3, "Coraline", 1990, votes = 3)
        assertEquals(listOf(1, 2), TitleAges.couldBe(listOf(kids, horror, unknown), "Coraline", null).map { it.id })
        assertEquals(listOf(1), TitleAges.couldBe(listOf(kids, horror, unknown), "Coraline", 2009).map { it.id })
        assertEquals(listOf(3), TitleAges.couldBe(listOf(kids, horror, unknown), "Coraline", 1990).map { it.id })
        assertEquals(emptyList(), TitleAges.couldBe(listOf(candidate(4, "Coraline 2", 2009)), "Coraline", null))
    }

    @Test
    fun `ids that belong to the title go first`() = runBlocking {
        val source = Fake(listOf(candidate(1, "Bright", 2010), candidate(2, "Bright", 2010, votes = 9000)), mapOf(1 to "G", 2 to "R"))
        val ages = ages(source)
        assertEquals(listOf<Int?>(0), ages.find(card("Bright", 2010).copy(imdbId = "tt00001")))
        assertEquals(listOf<Int?>(0), ages.find(card("Bright", 2010).copy(tmdbId = 1)))
        assertEquals(listOf<Int?>(17), ages.find(card("Bright", 2010)))
        // An id that is about something else
        assertEquals(emptyList(), ages.find(card("Different", 1999).copy(tmdbId = 1)))
    }

    @Test
    fun `answers are kept, and a failure is neither kept nor allowed`() = runBlocking {
        val source = Fake(listOf(candidate(1, "Bright", 2010)), mapOf(1 to "G"))
        source.fails = true
        val ages = ages(source)
        assertNull(ages.known(card("Bright")))
        assertEquals(emptyList(), ages.find(card("Bright")))
        assertNull(ages.known(card("Bright")))
        source.fails = false
        assertEquals(listOf<Int?>(0), ages.find(card("Bright")))
        assertEquals(listOf<Int?>(0), ages.known(card("Bright")))
        val calls = source.calls.get()
        ages.find(card("Bright"))
        assertEquals(calls, source.calls.get())
        // After a restart too, and an old answer still counts when it cannot be asked again
        JsonFileStore.flushAll()
        val again = ages(source)
        assertEquals(listOf<Int?>(0), again.find(card("Bright")))
        assertEquals(calls, source.calls.get())
        now += 90L * 24 * 60 * 60 * 1000
        source.fails = true
        assertEquals(listOf<Int?>(0), again.find(card("Bright")))
        assertTrue(source.calls.get() > calls)
        assertEquals(listOf<Int?>(0), again.known(card("Bright")))
    }

    @Test
    fun `few are asked at once, a title only once, and none for a while when nothing answers`() = runBlocking {
        val source = Fake((1..30).map { candidate(it, "Film $it", 2000) }, (1..30).associateWith { "G" })
        val ages = ages(source)
        (1..30).map { async { ages.find(card("Film $it", 2000)) } }.awaitAll()
        assertTrue(source.most.get() <= 4, "${source.most.get()} at once")
        val calls = source.calls.get()
        (1..5).map { async { ages.find(card("New film")) } }.awaitAll()
        val once = source.calls.get() - calls
        ages.find(card("Newer film"))
        assertEquals(once, source.calls.get() - calls - once, "five rows with the same title ask like one")

        source.fails = true
        val before = source.calls.get()
        repeat(40) { ages.find(card("Offline $it")) }
        assertEquals(5, source.calls.get() - before)
        now += 31_000
        ages.find(card("Offline again"))
        assertEquals(6, source.calls.get() - before)
    }
}
