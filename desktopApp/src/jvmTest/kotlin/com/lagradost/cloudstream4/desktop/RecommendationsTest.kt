package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.Candidate
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.CatalogSession
import com.lagradost.cloudstream4.desktop.data.CatalogTitle
import com.lagradost.cloudstream4.desktop.data.Discovery
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Opinion
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationEngine
import com.lagradost.cloudstream4.desktop.data.RecommendationResult
import com.lagradost.cloudstream4.desktop.data.RecommendationRules
import com.lagradost.cloudstream4.desktop.data.RecommendationRules.sameSeries
import com.lagradost.cloudstream4.desktop.data.RowKind
import com.lagradost.cloudstream4.desktop.data.Seed
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.ui.Recommendations
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RecommendationsTest {
    private val hour = 3_600_000L
    private val today = LocalDate.of(2026, 12, 28)
    private val now = today.toEpochDay() * 24 * hour
    private val me = Profile("me", "Me")

    private val comedy = 35
    private val horror = 27
    private val thriller = 53

    /** 100 comedies, thrillers and horror movies each, 60 Chinese thrillers and 100 shows */
    private val titles: List<CatalogTitle> = (List(100) { catalogTitle(1000 + it, "Laugh$it", genres = listOf(comedy, 10749), year = 1990 + it % 35, votes = 1000 + it * 40) } +
        List(100) { catalogTitle(2000 + it, "Tense$it", genres = listOf(thriller, 80), year = 1990 + it % 35, votes = 1000 + it * 40) } +
        List(100) { catalogTitle(3000 + it, "Scary$it", genres = listOf(horror, thriller), year = 1990 + it % 35, votes = 1000 + it * 40) } +
        List(60) { catalogTitle(4000 + it, "Dan$it", genres = listOf(thriller, 80), year = 1990 + it % 35, language = "zh", votes = 80 + it, original = "单$it") } +
        List(100) { catalogTitle(5000 + it, "Show$it", movie = false, genres = listOf(comedy, 18), year = 1990 + it % 35, votes = 400 + it * 10) })
        .map { it.copy(rating = 6 + (it.title.id * 7 % 20) / 10.0) }

    private fun watched(title: CatalogTitle, days: Int = 5) = MediaEntry(
        title.title.name, "url/${title.key}", "site", type = if (title.title.movie) TvType.Movie else TvType.TvSeries, year = title.title.year,
    ).let { WatchProgress(it, "Episode".takeIf { _ -> !title.title.movie }, title.key, null, 6.takeIf { _ -> !title.title.movie }, hour, hour, now - days * 24 * hour) }

    private fun library(vararg ids: Int) = TasteLibrary(history = ids.mapIndexed { i, id -> watched(titles.first { it.title.id == id }, i) })

    private fun build(
        library: TasteLibrary, profile: Profile = me, catalog: FakeCatalog = FakeCatalog(titles), memory: CatalogMemory = CatalogMemory(), date: LocalDate = today,
        turn: Int = 0, allows: suspend (TmdbTitle, Int) -> Boolean = { _, _ -> false },
    ): RecommendationResult = runBlocking { RecommendationEngine(catalog, allows = allows).build(library, profile, memory, now, date, turn) }

    private val comedies = (1000..1019).toList().toIntArray()

    @Test
    fun suggestsNothingThatIsKnownAndNothingTwice() {
        val library = library(*comedies, 5000, 5001, 5002)
        val result = build(library.copy(dismissed = setOf("movie:1020", "movie:1021")))
        val all = result.items + result.rows.flatMap { it.items }
        val known = library.history.map { it.episodeData } + "movie:1020" + "movie:1021"
        assertEquals(RecommendationEngine.ITEMS, result.items.size)
        assertTrue(all.none { it.title.key in known })
        assertEquals(all.size, all.map { it.title.key }.distinct().size)
        assertTrue(result.items.count { comedy in it.genres } > 25)
        assertTrue(result.items.any { !it.title.movie } && result.items.any { it.title.movie })
        assertTrue(result.items.all { it.because.isEmpty() || library.history.any { watched -> watched.media.name == it.because } })
        assertTrue(result.rows.size in 2..5, "${result.rows.map { it.key }}")
        assertTrue(result.rows.any { it.kind == RowKind.Finished } && result.rows.any { it.kind == RowKind.Genre && it.genre == comedy })
    }

    @Test
    fun usefulFromTheFirstTitle() {
        val counts = listOf(0, 1, 3, 10).map { n -> build(library(*comedies.take(n).toIntArray())).items }
        counts.forEach { assertEquals(RecommendationEngine.ITEMS, it.size) }
        assertTrue(counts[0].all { it.because.isEmpty() })
        val fromTaste = counts.map { items -> items.count { it.because.isNotEmpty() } }
        assertEquals(fromTaste.sorted(), fromTaste)
        // One movie does not decide everything
        assertTrue(fromTaste[1] in 5..14, "$fromTaste")
        assertTrue(fromTaste[3] > 20, "$fromTaste")
    }

    @Test
    fun aNewProfileStartsFromItsGenres() {
        val result = build(TasteLibrary(), me.copy(likedGenres = setOf(horror)))
        assertTrue(result.items.filter { it.title.movie }.all { horror in it.genres }, "${result.items.map { it.title.name }}")
        assertTrue(result.calls <= 6)
    }

    @Test
    fun hiddenGenresAndAgesAreStrict() {
        val library = library(*comedies, 3000, 3001, 3002)
        val noHorror = me.copy(hiddenGenres = setOf(horror))
        build(library, noHorror).let { result -> assertTrue((result.items + result.rows.flatMap { it.items }).none { horror in it.genres }) }
        // Without the ages nothing is known to be right
        val child = me.copy(maxAge = 10)
        build(library, child).let { assertTrue(it.items.isEmpty() && it.rows.isEmpty()) }
        val result = build(library, child, allows = { title, age -> assertEquals(10, age); title.id % 3 == 1 })
        assertTrue(result.items.isNotEmpty())
        assertTrue((result.items + result.rows.flatMap { it.items }).all { it.title.id % 3 == 1 })
        // Action & Adventure is one genre for shows
        assertFalse(RecommendationRules.genresFit(setOf(28), listOf(10759)))
        assertTrue(RecommendationRules.genresFit(setOf(28), listOf(35)))
    }

    @Test
    fun languagesGetAboutTheirPart() {
        val chinese = build(library(*(4000..4019).toList().toIntArray(), 1000, 1001, 1002, 1003, 1004))
        val titles = titles.associateBy { it.key }
        val share = chinese.items.count { titles.getValue(it.title.key).language == "zh" } / 40.0
        assertTrue(share in 0.55..0.9, "$share")
        assertTrue(chinese.rows.any { it.language == "zh" }, "${chinese.rows.map { it.key to it.items.size }}")
        val chosen = build(library(*comedies), me.copy(likedLanguages = setOf("zh")))
        assertTrue(chosen.items.count { titles.getValue(it.title.key).language == "zh" } > 15, "${chosen.items.map { it.title.name }}")
        // Also before anything was watched
        assertTrue(build(TasteLibrary(), me.copy(likedLanguages = setOf("zh"))).items.count { titles.getValue(it.title.key).language == "zh" } > 15)
        // Chinese titles never get a thousand votes
        assertTrue(Discovery(true, language = "zh", best = true).leastVotes < 100)
        assertTrue(TmdbCatalog.discoverParams(Discovery(true, language = "zh", best = true)).getValue("vote_count.gte").toInt() < 100)
    }

    @Test
    fun keepsRequestsFewAndRemembersThem() {
        val catalog = FakeCatalog(titles)
        val library = library(*comedies, *(2000..2019).toList().toIntArray())
        val first = build(library, catalog = catalog)
        assertEquals(catalog.requests.size, first.calls)
        assertTrue(first.calls <= 130, "${first.calls}")
        assertTrue(catalog.mostAtOnce <= 4)
        val next = build(library, catalog = catalog, memory = first.memory, date = today.plusDays(1))
        assertTrue(next.calls <= 25, "${next.calls}")
        val same = next.items.count { item -> first.items.any { it.title.key == item.title.key } }
        assertTrue(same in 10..39, "$same")
        assertEquals(first.items.map { it.title.key }, build(library, catalog = catalog, memory = first.memory).items.map { it.title.key })
        assertNotEquals(first.items.map { it.title.key }, build(library, catalog = catalog, memory = first.memory, turn = 1).items.map { it.title.key })
    }

    @Test
    fun givesUpWithoutInternet() {
        val catalog = FakeCatalog(titles).apply { isOffline = true }
        assertFailsWith<java.io.IOException> { build(library(*comedies), catalog = catalog) }
        assertTrue(catalog.requests.size <= 8, "${catalog.requests.size}")
        assertEquals(listOf(0L, 1L, 2L, 4L, 8L, 15L, 15L), listOf(0, 1, 2, 3, 4, 5, 60).map { Recommendations.waitsAfter(it) / 60_000 })
    }

    @Test
    fun leavesOutWhatIsKnownUnderAnotherName() {
        val chihiro = catalogTitle(1, "Le Voyage de Chihiro", genres = listOf(comedy), language = "ja", year = 2001, original = "千と千尋の神隠し")
        val library = library(*comedies).let { it.copy(imported = listOf(com.lagradost.cloudstream4.desktop.data.ImportedRating("Spirited Away", 2001, 5f))) }
        val catalog = FakeCatalog(titles + chihiro, isTranslated = true, english = mapOf(chihiro.key to "Spirited Away"))
        // TMDB finds it by its English name only in the real search, so here it has to be asked for
        assertTrue(build(library, catalog = catalog).let { it.items + it.rows.flatMap { row -> row.items } }.none { it.title.id == 1 })
    }

    @Test
    fun findsRomanisedNames() = runBlocking {
        val tiger = catalogTitle(1, "Crouching Tiger, Hidden Dragon", language = "zh", year = 2000, original = "臥虎藏龍")
        val catalog = FakeCatalog(listOf(tiger), others = mapOf(tiger.key to listOf("Wo Hu Cang Long", "卧虎藏龙")))
        val session = RecommendationEngine(catalog).session(me, CatalogMemory(), now, today)
        val names = listOf("Wo hu cang long", "卧虎藏龙", "臥虎藏龍", "Crouching Tiger Hidden Dragon", "Something else")
        val opinions = names.map { Opinion(it, null, true, value = 1.0, weight = 1.0) }
        session.lookUp(opinions)
        assertEquals(listOf(1, 1, 1, 1, null), opinions.map { session.found(it)?.title?.id })
        assertTrue(session.isLookedUp(opinions.last()))
    }

    @Test
    fun dislikesCountAgainstSimilarTitles() {
        val liked = titles[0]
        val hated = titles[250]
        fun opinion(title: CatalogTitle, value: Double) = Opinion(title.title.name, title.title.year, true, value = value, weight = value)
        val both = titles[251]
        val seeds = listOf(Seed(opinion(liked, 1.0), liked, listOf(titles[1], both)), Seed(opinion(hated, -1.6), hated, listOf(both)))
        val result = RecommendationRules.score(
            seeds, emptyList(), RecommendationRules.Neighbours(seeds.map { it.opinion to it.title }), emptyMap(), emptySet(), 1,
        ) { true }
        assertEquals(listOf(titles[1].key), result.map { it.title.key })
        val down = TasteLibrary(ratings = listOf(Rating(watched(titles[250]).media).with(Thumb.Down)))
        assertTrue(build(library(*comedies).copy(ratings = down.ratings)).items.none { it.title.key == titles[250].key })
    }

    @Test
    fun seedsComeFromAllOfTheTaste() {
        val opinions = List(1300) { Opinion("Film$it", 2000, true, value = if (it < 60) 2.0 else 1.0, weight = if (it < 60) 1.5 else 0.7, own = false) }
        val today = RecommendationRules.pickSeeds(opinions, 1, 36, 0.0)
        assertEquals(36, today.distinct().size)
        assertTrue(today.count { it.value < 2 } > 10)
        val tomorrow = RecommendationRules.pickSeeds(opinions, 2, 36, 0.0)
        assertTrue(tomorrow.count { it in today } in 18..35, "${tomorrow.count { it in today }}")
        // What was watched here comes before a large import
        val own = List(30) { Opinion("Own$it", 2000, true, value = 1.0, weight = 0.8, at = it.toLong()) }
        assertTrue(RecommendationRules.pickSeeds(opinions + own, 1, 36, 0.0).count { it.own } >= 21)
    }

    @Test
    fun tellsSeriesApart() {
        assertTrue(sameSeries("Shrek", "Shrek 2"))
        assertTrue(sameSeries("Alien", "Alien: Covenant"))
        assertTrue(sameSeries("Harry Potter and the Goblet of Fire", "Harry Potter and the Deathly Hallows"))
        assertTrue(sameSeries("Rocky", "Rocky III"))
        assertFalse(sameSeries("Star Wars", "Star Trek"))
        assertFalse(sameSeries("The Lord of War", "The Lord of the Rings"))
        assertFalse(sameSeries("Up", "Up in the Air"))
        val potters = List(8) { Candidate(catalogTitle(it, "Harry Potter $it"), 10.0 - it, emptyList()) }
        assertEquals(2, RecommendationRules.arrange(potters, 8, 0.0).size)
    }

    @Test
    fun anErrorOfTmdbIsNotAnEmptyAnswer() {
        assertFailsWith<IllegalStateException> { TmdbCatalog.parse("""{"status_code":25,"status_message":"Your request count is over the allowed limit."}""", true) }
        assertTrue(TmdbCatalog.parse("""{"page":1,"results":[]}""", true).isEmpty())
        val multi = TmdbCatalog.parse(
            """{"results":[{"media_type":"person","id":1,"name":"Someone"},{"media_type":"tv","id":2,"name":"A show","original_name":"一","first_air_date":"2011-04-17",
                "genre_ids":[18],"vote_average":8.4,"vote_count":10,"original_language":"zh"},{"media_type":"movie","id":3,"title":"Not out","release_date":""}]}""", null,
        )
        assertEquals(listOf("tv:2", "movie:3"), multi.map { it.key })
        assertEquals(listOf("A show", "一"), multi[0].names)
        assertEquals(2011, multi[0].title.year)
        assertEquals(null, multi[1].date)
    }

    @Test
    fun eachProfileHasItsOwnFileAndOldOnesStillOpen() {
        val folder = Files.createTempDirectory("reco").toFile()
        try {
            assertEquals("recommendations.json", RecommendationCache.file(folder, Profile.MAIN).name)
            assertNotEquals(RecommendationCache.file(folder, "a"), RecommendationCache.file(folder, "b"))
            assertEquals(folder, RecommendationCache.file(folder, "../../x").parentFile)

            // As the versions before profiles wrote it
            val file = File(folder, "recommendations.json")
            file.writeText(
                """{"seeds":-12,"language":"en","builtAt":1766000000000,"items":[{"title":{"id":5,"movie":true,"name":"Old","year":1999,"posterPath":"/a.jpg","backdropPath":null},
                    "score":3.5,"because":"Else"}],"found":{"else|1999|true":{"id":6,"movie":true,"name":"Else","year":1999,"posterPath":null,"backdropPath":null},"none||null":null}}""",
            )
            val old = RecommendationCache.read(file)
            assertEquals(listOf("Old"), old.feed(me, TasteLibrary()).items.map { it.title.name })
            assertTrue(old.isDue(0, 0, "en", 0))
            // Nothing is known of their genres and ages
            assertTrue(old.feed(me.copy(hiddenGenres = setOf(horror)), TasteLibrary()).isEmpty)
            file.writeText("{\"items\": [{")
            assertEquals(RecommendationCache(), RecommendationCache.read(file))

            val result = build(library(*comedies))
            val cache = RecommendationCache(RecommendationCache.VERSION, 1, 2, 12, "fr", 3, 0, result.items, result.rows, result.memory, result.calls)
            cache.write(file)
            assertEquals(cache, RecommendationCache.read(file))
            assertFalse(cache.isDue(1, 2, "fr", 3))
            assertTrue(cache.isDue(1, 2, "fr", 4) && cache.isDue(2, 2, "fr", 3) && cache.isDue(1, 2, "en", 3))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun aSavedListFollowsThePreferences() {
        val result = build(library(*comedies, 3000, 3001, 3002))
        val cache = RecommendationCache(RecommendationCache.VERSION, items = result.items, rows = result.rows)
        assertTrue(cache.feed(me.copy(hiddenGenres = setOf(comedy)), TasteLibrary()).let { feed -> (feed.items + feed.rows.flatMap { it.items }).none { comedy in it.genres } })
        // Checked for nobody, or for someone older
        assertTrue(cache.feed(me.copy(maxAge = 12), TasteLibrary()).isEmpty && cache.copy(maxAge = 16).feed(me.copy(maxAge = 12), TasteLibrary()).isEmpty)
        assertEquals(result.items, cache.copy(maxAge = 10).feed(me.copy(maxAge = 12), TasteLibrary()).items)
        val seen = result.items.first()
        val library = TasteLibrary(history = listOf(watched(titles.first { it.key == seen.title.key })))
        assertTrue(cache.feed(me, library).items.none { it.title.key == seen.title.key })
    }

    @Test
    fun aBadListDoesNotReplaceAGoodOne() {
        val good = build(library(*comedies))
        val cache = RecommendationCache(RecommendationCache.VERSION, preferences = 1, items = good.items)
        assertTrue(cache.isReplacedBy(good, 1))
        assertFalse(cache.isReplacedBy(good.copy(items = good.items.take(3)), 1))
        assertFalse(cache.isReplacedBy(good.copy(failed = good.calls / 2), 1))
        // A stricter profile can have a short one
        assertTrue(cache.isReplacedBy(good.copy(items = good.items.take(3)), 2))
    }

    @Test
    fun picksTheRightOneOfSeveral() {
        val results = listOf(catalogTitle(1, "Oldboy", year = 2013), catalogTitle(2, "Oldboy", year = 2003, original = "올드보이", language = "ko"))
        fun pick(name: String, year: Int?, id: Int? = null) = CatalogSession.pickFound(results, Opinion(name, year, true, id, 1.0, 1.0))?.title?.id
        assertEquals(2, pick("Oldboy", 2003))
        assertEquals(2, pick("올드보이", null))
        assertEquals(2, pick("Whatever", null, 2))
        assertEquals(null, pick("Something else", 1980))
    }
}
