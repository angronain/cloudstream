package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.Evening
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.Genre
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.PoolTitle
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Seat
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.TonightMemory
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.TonightSearch
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TonightSearchTest {
    private val today = LocalDate.of(2026, 12, 28)
    private val now = today.toEpochDay() * 86_400_000

    private fun titles(from: Int, count: Int, vararg genres: Int, movie: Boolean = true, year: Int = 2010, language: String = "en", votes: Int = 3000) =
        (from until from + count).map { catalogTitle(it, "Number $it title", movie, year, genres.toList(), language, 7.0 + it % 10 / 10.0, votes) }

    private fun guest(name: String, wish: Wish = Wish(), never: HardNo = HardNo()) = Seat(Viewer(name, name, wish = wish, never = never))

    private fun seat(name: String, library: TasteLibrary, wish: Wish = Wish(), profile: Profile = Profile(name, name), again: Set<String> = emptySet()) =
        Seat(Viewer(name, name, name, true, profile.maxAge, wish), profile, library, again)

    private fun watched(vararg names: String) =
        TasteLibrary(history = names.map { WatchProgress(MediaEntry(it, "u$it", "x", null, TvType.Movie, null, 2010), durationMs = 7_200_000, positionMs = 6_900_000, updatedAt = now) })

    private inner class Found(val search: TonightSearch, val evening: Evening) {
        val pool = search.pool
        val order: List<PoolTitle> = TonightRules.Ranking(evening, pool).all.map { it.first }
    }

    private fun find(catalog: FakeCatalog, vararg seats: Seat, enough: Int = 100, memory: TonightMemory = TonightMemory(), allows: suspend (TmdbTitle, Int) -> Boolean = { _, _ -> true }): Found = runBlocking {
        val search = TonightSearch(catalog, seats.toList(), memory, now, today, allows)
        val evening = Evening(seats.map { it.viewer }, EveningStep.Choosing)
        search.find(evening, enough)
        Found(search, TonightRules.refilled(evening, search.pool))
    }

    @Test
    fun `what is only on the page of a title is read`() {
        val movie = TmdbCatalog.parseFacts("""{"id":7,"runtime":101,"origin_country":["FR"],"overview":"A story","keywords":{"keywords":[{"id":3,"name":"x"}]},"more":1}""", 7)
        assertEquals(listOf<Any?>(101, setOf(3), setOf("FR"), "A story"), listOf(movie.minutes, movie.keywords, movie.countries, movie.overview))
        val show = TmdbCatalog.parseFacts("""{"id":8,"episode_run_time":[],"last_episode_to_air":{"runtime":44},"overview":"","keywords":{"results":[{"id":4,"name":"y"}]}}""", 8)
        assertEquals(listOf<Any?>(44, setOf(4), null), listOf(show.minutes, show.keywords, show.overview))
        assertFailsWith<IllegalStateException> { TmdbCatalog.parseFacts("""{"success":false}""", 9) }
    }

    @Test
    fun `what fits exactly comes before what does not`() {
        val short = titles(1, 3, 35)
        val long = titles(10, 30, 35, votes = 20_000)
        val catalog = FakeCatalog(short + long, minutes = short.associate { it.key to 85 } + long.associate { it.key to 130 })
        val found = find(catalog, guest("Ann", Wish(movie = true, moods = setOf(Mood.Funny), length = WishLength.Short)))
        assertEquals(short.map { it.key }.toSet(), found.order.take(3).map { it.key }.toSet())
        assertTrue(found.order.size > 20, "less is asked for when little fits: ${found.order.size}")
    }

    @Test
    fun `hard no's are certain, also where the lists say nothing`() {
        val tagged = titles(1, 10, 35)
        val long = titles(21, 10, 35)
        val fine = titles(41, 10, 35)
        val catalog = FakeCatalog(tagged + long + fine, keywords = tagged.associate { it.key to setOf(Topic.Zombies.keywords.first()) }, minutes = (tagged + fine).associate { it.key to 95 } + long.associate { it.key to 140 })
        // Zombies are only excluded from the lists that Ben's no is part of, and nobody says how long a recommendation is
        val found = find(catalog, guest("Ann", Wish(like = "Number 41 title")), guest("Ben", never = HardNo(topics = setOf(Topic.Zombies), overMinutes = 120)))
        assertEquals(fine.drop(1).map { it.key }.toSet(), found.pool.titles.map { it.key }.toSet())
    }

    @Test
    fun `opposite moods still find something, what is both first`() {
        val both = titles(1, 3, 35, 27, votes = 400)
        val catalog = FakeCatalog(titles(100, 40, 35) + titles(200, 40, 27) + both, keywords = both.associate { it.key to setOf(320420) })
        val seats = arrayOf(guest("Ann", Wish(moods = setOf(Mood.Funny))), guest("Ben", Wish(moods = setOf(Mood.Scary))))
        val found = find(catalog, *seats, enough = 40)
        assertEquals(both.map { it.key }.toSet(), found.order.take(3).map { it.key }.toSet())
        // Both of the others are there
        assertTrue(found.pool.titles.any { it.title.genres == listOf(35) } && found.pool.titles.any { it.title.genres == listOf(27) })
        val never = find(FakeCatalog(titles(100, 40, 35)), guest("Ann", Wish(moods = setOf(Mood.Scary))), guest("Ben", never = HardNo(moods = setOf(Mood.Scary))))
        assertTrue(never.order.isNotEmpty(), "never an empty page")
    }

    @Test
    fun `the strictest age limit and the hidden genres count for everybody`() {
        val child = Profile("k", "Kim", maxAge = 7, hiddenGenres = Genre.kids().third)
        val catalog = FakeCatalog(titles(1, 20, 35, 10751) + titles(40, 20, 35, 27) + titles(60, 20, 27) + titles(80, 20, 53))
        val allows: suspend (TmdbTitle, Int) -> Boolean = { title, age -> age == 7 && title.id % 2 == 0 }
        val parent = guest("Ann", Wish(moods = setOf(Mood.Scary, Mood.Funny)))
        val found = find(catalog, parent, seat("Kim", TasteLibrary(), profile = child), allows = allows)
        assertEquals(listOf(Mood.Scary.title), found.search.hidden)
        assertTrue(found.pool.titles.isNotEmpty() && found.pool.titles.all { it.title.title.id in 1..20 && it.title.title.id % 2 == 0 })
        // Before its PIN only the limit is known, not what it hides
        val locked = Seat(Viewer("Kim", "Kim", "k", false, 7))
        assertTrue(find(catalog, parent, locked, allows = allows).pool.titles.let { all -> all.isNotEmpty() && all.all { it.title.title.id % 2 == 0 } })
        // Nobody wishes for anything: what is made for children comes first
        assertTrue(find(catalog, guest("Ann"), seat("Kim", TasteLibrary(), profile = child), allows = allows).order.take(5).all { 10751 in it.title.genres })
    }

    @Test
    fun `what one of them watched is left out without a word, unless they would watch it again`() {
        val titles = titles(1, 12, 35)
        val funny = Wish(movie = true, moods = setOf(Mood.Funny))
        val ann = watched(titles[0].title.name).copy(dismissed = setOf(titles[2].key))
        val ben = TasteLibrary(imported = listOf(ImportedRating(titles[1].title.name, 2010, null, movie = true)))
        fun missing(vararg seats: Seat) = titles.map { it.key }.toSet() - find(FakeCatalog(titles), *seats).pool.titles.map { it.key }.toSet()
        assertEquals(setOf("movie:1", "movie:2", "movie:3"), missing(seat("Ann", ann, funny), seat("Ben", ben)))
        assertEquals(setOf("movie:2", "movie:3"), missing(seat("Ann", ann, funny, again = setOf("movie:1")), seat("Ben", ben)))
        // Ann would, but Ben saw it too
        assertEquals(setOf("movie:1", "movie:2", "movie:3"), missing(seat("Ann", ann, funny, again = setOf("movie:1")), seat("Ben", ben + watched(titles[0].title.name))))
    }

    private operator fun TasteLibrary.plus(other: TasteLibrary) = copy(history = history + other.history)

    @Test
    fun `one watched title is enough to lead, and is only named alone`() {
        val space = titles(1, 15, 878, 12)
        val rural = titles(20, 15, 37)
        val seen = catalogTitle(50, "The Watched One", genres = listOf(878, 12))
        val catalog = FakeCatalog(space + rural + seen)
        val alone = find(catalog, seat("Ann", watched("The Watched One")))
        assertTrue(alone.order.take(8).count { 878 in it.title.genres } >= 6, "${alone.order.take(8).map { it.title.genres }}")
        assertEquals("The Watched One", alone.order.first().because)
        val group = find(catalog, seat("Ann", watched("The Watched One")), guest("Ben"))
        assertTrue(group.order.take(8).count { 878 in it.title.genres } >= 5, "${group.order.take(8).map { it.title.genres }}")
        assertTrue("Watched One" !in mapper.writeValueAsString(group.pool))
    }

    @Test
    fun `like a title that TMDB knows, or not`() {
        val own = catalogTitle(1, "The Example", genres = listOf(878, 53))
        val catalog = FakeCatalog(titles(10, 25, 878, 53) + titles(40, 10, 35) + own)
        val found = find(catalog, guest("Ann", Wish(like = "the example")))
        assertTrue(found.order.isNotEmpty() && found.order.none { it.key == own.key })
        assertTrue(found.order.take(8).all { 878 in it.title.genres })
        val unknown = find(catalog, guest("Ann", Wish(like = "Nothing Of The Kind")))
        assertEquals(mapOf("Ann" to listOf("Nothing Of The Kind")), unknown.search.unused)
        assertTrue(unknown.order.isNotEmpty(), "what is well known instead")
    }

    @Test
    fun `an unknown word is tried once and said when it is no use`() {
        val bees = titles(1, 8, 99)
        val catalog = FakeCatalog(bees + titles(20, 10, 99), keywords = bees.associate { it.key to setOf(77) }, keywordNames = mapOf("beekeeping" to 77))
        val memory = TonightMemory()
        val ann = guest("Ann", Wish(genres = setOf(99), words = listOf("beekeeping", "zorgblatt")))
        val found = find(catalog, ann, memory = memory)
        assertEquals(mapOf("Ann" to listOf("zorgblatt")), found.search.unused)
        assertEquals(bees.map { it.key }.toSet(), found.order.take(8).map { it.key }.toSet())
        find(catalog, ann, memory = memory)
        assertEquals(1, catalog.requests.count { it == "keyword zorgblatt" })
    }

    @Test
    fun `the requests stay few, also for five`() {
        val catalog = FakeCatalog((0..9).flatMap { titles(1 + it * 100, 60, listOf(35, 27, 18, 878, 53, 12, 80, 14, 10749, 16)[it]) })
        val wishes = listOf(Wish(moods = setOf(Mood.Funny)), Wish(genres = setOf(878)), Wish(genres = setOf(80)), Wish(moods = setOf(Mood.Romantic)), Wish(years = 2005..2015))
        val memory = TonightMemory()
        val seats = wishes.mapIndexed { index, wish -> guest("V$index", wish) }.toTypedArray()
        val found = find(catalog, *seats, enough = 14, memory = memory)
        assertTrue(found.order.size >= 14)
        assertTrue(catalog.requests.size <= 60, "${catalog.requests.size}")
        assertTrue(catalog.mostAtOnce <= 4)
        // An answer asks for nothing
        val before = catalog.requests.size
        TonightRules.answered(found.evening, found.pool, "V0", found.evening.current!!, Answer.No)
        assertEquals(before, catalog.requests.size)
        // Again the same evening, everything is known
        find(catalog, *seats, enough = 14, memory = memory)
        assertEquals(before, catalog.requests.size)
    }

    @Test
    fun `a Yes brings more like it`() = runBlocking {
        val catalog = FakeCatalog(titles(1, 100, 35))
        val seat = guest("Ann", Wish(movie = true, moods = setOf(Mood.Funny)))
        val search = TonightSearch(catalog, listOf(seat), TonightMemory(), now, today) { _, _ -> true }
        val evening = Evening(listOf(seat.viewer), EveningStep.Choosing)
        search.find(evening, 10)
        val first = TonightRules.refilled(evening, search.pool)
        val yes = TonightRules.answered(first, search.pool, "Ann", first.current!!, Answer.Yes)
        search.find(yes, 10)
        assertTrue("next to ${first.current}" in catalog.requests)
        assertEquals(search.pool.titles.size, search.pool.titles.map { it.key }.toSet().size)
    }

    @Test
    fun `without internet it says so`() {
        val catalog = FakeCatalog(titles(1, 10, 35)).also { it.isOffline = true }
        assertFailsWith<IOException> { find(catalog, guest("Ann", Wish(moods = setOf(Mood.Funny)))) }
    }
}
