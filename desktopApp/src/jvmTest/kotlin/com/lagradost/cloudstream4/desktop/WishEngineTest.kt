package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.CatalogTitle
import com.lagradost.cloudstream4.desktop.data.Genre
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.Loosened
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishEngine
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.WishResult
import com.lagradost.cloudstream4.desktop.data.WishRules
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WishEngineTest {
    private val today = LocalDate.of(2026, 12, 28)
    private val now = today.toEpochDay() * 86_400_000
    private val adult = Profile("a", "A")

    /** [count] titles that only differ in number */
    private fun titles(from: Int, count: Int, vararg genres: Int, movie: Boolean = true, year: Int = 2010, language: String = "en", votes: Int = 3000) =
        (from until from + count).map { catalogTitle(it, "Number $it title", movie, year, genres.toList(), language, 7.0 + it % 10 / 10.0, votes) }

    private fun find(
        catalog: FakeCatalog, wish: Wish, profile: Profile = adult, library: TasteLibrary = TasteLibrary(), memory: CatalogMemory = CatalogMemory(),
        allows: suspend (TmdbTitle, Int) -> Boolean = { _, _ -> true },
    ): WishResult = runBlocking { WishEngine(catalog, allows).find(wish, library, profile, memory, now, today) }

    private fun shown(result: WishResult, count: Int): List<CatalogTitle> {
        val shown = ArrayList<CatalogTitle>()
        repeat(count) { turn -> WishRules.next(result, shown, turn.toLong())?.let { shown += it.title } }
        return shown
    }

    @Test
    fun `each mood asks for what it means`() {
        Mood.entries.forEach { mood ->
            for (movie in listOf(true, false)) {
                val searches = WishRules.searches(Wish(movie = movie, moods = setOf(mood)))
                assertTrue(searches.size in 2..WishRules.MOST_SEARCHES, "$mood")
                searches.forEach { (discovery, _) ->
                    assertEquals(movie, discovery.movie)
                    assertTrue(discovery.genres.isNotEmpty() || discovery.keywords.isNotEmpty(), "$mood finds anything")
                    assertTrue(discovery.genres.none(discovery.withoutGenres::contains), "$mood excludes what it wants")
                    // Shows have no horror, thriller, romance, history and music, a search for one finds nothing
                    if (!movie) assertTrue(discovery.genres.none { it in setOf(27, 53, 10749, 36, 10402, 28, 12, 14, 878, 10752) }, "$mood ${discovery.genres}")
                }
            }
        }
    }

    @Test
    fun `a wish becomes a search`() {
        val wish = Wish(true, setOf(Mood.Funny), setOf(Mood.Scary), length = WishLength.Short, years = 1990..1999, languages = setOf("zh", "cn"), country = "HK")
        val discovery = WishRules.searches(wish).first().discovery
        val params = TmdbCatalog.discoverParams(discovery)
        assertEquals("35", params["with_genres"])
        assertTrue("320420" in params.getValue("with_keywords").split("|"))
        assertTrue("27" in params.getValue("without_genres").split(","))
        assertTrue("315058" in params.getValue("without_keywords").split(","))
        assertEquals("cn|zh", params["with_original_language"])
        assertEquals("HK", params["with_origin_country"])
        assertEquals(listOf("60", "95"), listOf(params["with_runtime.gte"], params["with_runtime.lte"]))
        assertEquals(listOf("1990-01-01", "1999-12-31"), listOf(params["primary_release_date.gte"], params["primary_release_date.lte"]))
        // Without an end there is none
        val since = TmdbCatalog.discoverParams(WishRules.searches(Wish(false, setOf(Mood.Funny), years = Wish.since(2015))).first().discovery)
        assertEquals("2015-01-01", since["first_air_date.gte"])
        assertNull(since["first_air_date.lte"])
    }

    @Test
    fun `two subjects at once come before either`() {
        val searches = WishRules.searches(Wish(movie = true, topics = setOf(Topic.Zombies, Topic.Christmas)))
        assertEquals("12377,207317", TmdbCatalog.discoverParams(searches.first().discovery)["with_keywords"])
        val zombies = titles(1, 10, 27)
        val christmas = titles(20, 10, 35)
        val both = catalogTitle(40, "Undead Carols", genres = listOf(27, 35), rating = 6.2, votes = 400)
        val tags = zombies.associate { it.key to setOf(12377) } + christmas.associate { it.key to setOf(207317) } + (both.key to setOf(12377, 207317))
        val result = find(FakeCatalog(zombies + christmas + both, keywords = tags), Wish(movie = true, topics = setOf(Topic.Zombies, Topic.Christmas)))
        assertEquals(both.key, result.candidates.maxBy { it.score }.title.key)
    }

    @Test
    fun `what is given up, in order, and what never is`() {
        var wish = Wish(true, setOf(Mood.Funny, Mood.Romantic), setOf(Mood.Scary), topics = setOf(Topic.Space), length = WishLength.Short, years = 1990..1999, languages = setOf("fr"))
        var lessKnown = false
        val steps = generateSequence {
            WishRules.loosen(wish, lessKnown, 2026)?.also { (next, known, _) -> wish = next; lessKnown = known }?.third
        }.toList()
        assertEquals(listOf(Loosened.LessKnown, Loosened.Length, Loosened.WiderYears, Loosened.Years, Loosened.Topic, Loosened.Mood, Loosened.Kind), steps)
        assertEquals(Wish(moods = setOf(Mood.Funny), withoutMoods = setOf(Mood.Scary), languages = setOf("fr")), wish)
        assertEquals(1985..2004, WishRules.loosen(Wish(years = 1990..1999), true, 2026)!!.first.years)
    }

    @Test
    fun `what fits exactly is shown before what does not`() {
        val short = titles(1, 3, 35)
        val long = titles(10, 30, 35, votes = 20_000)
        val catalog = FakeCatalog(short + long, minutes = short.associate { it.key to 85 } + long.associate { it.key to 130 })
        val result = find(catalog, Wish(movie = true, moods = setOf(Mood.Funny), length = WishLength.Short))
        assertEquals(listOf(Loosened.LessKnown, Loosened.Length), result.loosened)
        val order = shown(result, 8)
        assertEquals(short.map { it.key }.toSet(), order.take(3).map { it.key }.toSet())
        assertEquals(listOf(0, 0, 0, 2, 2, 2, 2, 2), order.map(result::loosenedFor))
    }

    @Test
    fun `a length is checked, as TMDB is not strict`() {
        val titles = titles(1, 20, 35)
        // TMDB finds the odd ones too, they have a shorter cut
        val catalog = object : com.lagradost.cloudstream4.desktop.data.Catalog by FakeCatalog(titles, minutes = titles.associate { it.key to 90 }) {
            override suspend fun minutes(title: TmdbTitle) = if (title.id % 2 == 0) 90 else 129
        }
        val result = runBlocking { WishEngine(catalog) { _, _ -> true }.find(Wish(movie = true, moods = setOf(Mood.Funny), minutes = Wish.atMost(100)), TasteLibrary(), adult, CatalogMemory(), now, today) }
        assertEquals(emptyList(), result.loosened)
        assertTrue(result.candidates.isNotEmpty() && result.candidates.all { it.title.title.id % 2 == 0 })
    }

    @Test
    fun `another one never repeats, and is not the next in the order`() {
        val result = find(FakeCatalog(titles(1, 60, 35)), Wish(movie = true, moods = setOf(Mood.Funny)))
        val order = shown(result, 100)
        assertEquals(order.size, order.map { it.key }.toSet().size)
        assertEquals(result.candidates.size, order.size)
        assertTrue(order.map { it.key } != result.candidates.map { it.title.key })
        // Not from the end of the list either
        val firsts = (0L..40L).map { turn -> result.candidates.indexOfFirst { it.title.key == WishRules.next(result, emptyList(), turn)!!.title.key } }
        assertTrue(firsts.toSet().size > 3 && firsts.all { it < 30 }, "$firsts")
        val others = WishRules.alternatives(result, order[0], listOf(order[0], order[1]), 5, 1)
        assertEquals(5, others.map { it.title.key }.toSet().size)
        assertTrue(others.none { it.title.key == order[0].key || it.title.key == order[1].key })
    }

    @Test
    fun `nothing that was seen or dismissed`() {
        val titles = titles(1, 12, 35)
        val seen = titles.take(4)
        val library = TasteLibrary(
            history = listOf(WatchProgress(MediaEntry(seen[0].title.name, "u", "x", null, TvType.Movie, null, 2010), durationMs = 7_200_000, positionMs = 6_900_000, updatedAt = now)),
            imported = listOf(ImportedRating(seen[1].title.name, 2010, null, movie = true)),
            dismissed = setOf(seen[2].key),
            bookmarks = listOf(MediaEntry(seen[3].title.name, "v", "x", null, TvType.Movie, null, 2010)),
        )
        val result = find(FakeCatalog(titles), Wish(movie = true, moods = setOf(Mood.Funny)), library = library)
        assertEquals(titles.drop(4).map { it.key }.toSet(), result.candidates.map { it.title.key }.toSet())
    }

    @Test
    fun `the taste of the profile leads`() {
        val space = titles(1, 10, 35, 878)
        val rural = titles(20, 10, 35, 37)
        val seen = titles(40, 5, 35, 878)
        val library = TasteLibrary(history = seen.map { WatchProgress(MediaEntry(it.title.name, "u${it.key}", "x", null, TvType.Movie, null, 2010), durationMs = 7_200_000, positionMs = 6_900_000, updatedAt = now) })
        val result = find(FakeCatalog(space + rural + seen), Wish(movie = true, moods = setOf(Mood.Funny)), library = library)
        assertTrue(result.candidates.take(8).count { 878 in it.title.genres } >= 7, "${result.candidates.take(8).map { it.title.genres }}")
        assertTrue(result.candidates.first().seeds.single().first.name in seen.map { it.title.name })
    }

    @Test
    fun `hidden genres and the age limit are strict`() {
        val child = Profile("k", "K", maxAge = 7, hiddenGenres = Genre.kids().third)
        val titles = titles(1, 10, 35, 10751) + titles(20, 10, 35, 27) + titles(40, 10, 27)
        val allows: suspend (TmdbTitle, Int) -> Boolean = { title, age -> age == 7 && title.id % 2 == 0 }
        val scary = find(FakeCatalog(titles), Wish(moods = setOf(Mood.Scary)), child, allows = allows)
        assertEquals(listOf(Mood.Scary.title), scary.hidden)
        assertTrue(scary.candidates.isEmpty())
        // The rest of the wish still counts, and giving things up never brings the horror back
        val both = find(FakeCatalog(titles), Wish(moods = setOf(Mood.Scary, Mood.Funny)), child, allows = allows)
        assertEquals(listOf(Mood.Scary.title), both.hidden)
        assertEquals(setOf(2, 4, 6, 8, 10), both.candidates.map { it.title.title.id }.toSet())
        assertEquals(listOf(Mood.Funny, Mood.FeelGood, Mood.Relaxing, Mood.Epic, Mood.Family), Mood.of(child))
        assertEquals(Mood.entries.toList(), Mood.of(adult))
        val noThrillers = find(FakeCatalog(titles), Wish(genres = setOf(53)), Profile("t", "T", hiddenGenres = setOf(53)))
        assertEquals(1, noThrillers.hidden.size)
    }

    @Test
    fun `like a title that TMDB knows, or not`() {
        val own = catalogTitle(1, "The Example", genres = listOf(878, 53))
        val near = titles(10, 25, 878, 53)
        val far = titles(40, 10, 35)
        val catalog = FakeCatalog(near + far + own)
        val result = find(catalog, Wish(like = "the example"))
        assertTrue(result.candidates.isNotEmpty() && result.candidates.none { it.title.key == own.key })
        assertTrue(result.candidates.take(8).all { 878 in it.title.genres })
        assertTrue(result.candidates.filter { 878 in it.title.genres }.all { it.title.key in result.alike } && far.none { it.key in result.alike })
        val unknown = find(catalog, Wish(like = "Nothing Of The Kind"))
        assertEquals(listOf("Nothing Of The Kind"), unknown.unused)
        assertTrue(unknown.candidates.isEmpty())
    }

    @Test
    fun `an unknown word is tried once and said when it is no use`() {
        val bees = titles(1, 8, 99)
        val catalog = FakeCatalog(bees + titles(20, 10, 99), keywords = bees.associate { it.key to setOf(77) }, keywordNames = mapOf("beekeeping" to 77))
        val engine = WishEngine(catalog) { _, _ -> true }
        fun find(vararg words: String) = runBlocking { engine.find(Wish(genres = setOf(99), words = words.toList()), TasteLibrary(), adult, CatalogMemory(), now, today) }
        val result = find("beekeeping", "zorgblatt")
        assertEquals(listOf("zorgblatt"), result.unused)
        assertEquals(bees.map { it.key }.toSet(), result.candidates.map { it.title.key }.toSet())
        find("beekeeping", "zorgblatt")
        assertEquals(1, catalog.requests.count { it == "keyword zorgblatt" })
        // Only words nobody knows are no wish
        assertTrue(runBlocking { engine.find(Wish(words = listOf("zorgblatt")), TasteLibrary(), adult, CatalogMemory(), now, today) }.candidates.isEmpty())
    }

    @Test
    fun `a later part is not the first to watch`() {
        for (name in listOf("Weddings 3", "Rocky II", "Rocky III: The Fight", "Naked Gun 2½: Fear")) assertTrue(WishRules.isLaterPart(catalogTitle(1, name)), name)
        for (name in listOf("Weddings", "Blade Runner 2049", "Apollo 13", "Malcolm X", "2 Days in Paris", "Area 51")) assertTrue(!WishRules.isLaterPart(catalogTitle(1, name)), name)
        val result = find(FakeCatalog(titles(1, 5, 35) + catalogTitle(9, "The Joke 2", genres = listOf(35), rating = 7.9, votes = 9000)), Wish(movie = true, genres = setOf(35)))
        assertEquals("The Joke 2", result.candidates.last().title.title.name)
    }

    @Test
    fun `few requests, and none again for the same wish`() {
        val catalog = FakeCatalog(titles(1, 60, 35) + titles(100, 60, 35, movie = false))
        val wish = Wish(moods = setOf(Mood.Funny))
        val first = find(catalog, wish)
        assertTrue(first.calls in 1..WishRules.MOST_SEARCHES, "${first.calls}")
        assertTrue(catalog.mostAtOnce <= 4)
        assertEquals(0, find(catalog, wish, memory = first.memory).calls)
    }

    @Test
    fun `without internet it says so`() {
        val catalog = FakeCatalog(titles(1, 10, 35)).also { it.isOffline = true }
        assertFailsWith<IOException> { find(catalog, Wish(moods = setOf(Mood.Funny))) }
    }
}
