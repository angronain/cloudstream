package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.TitleCandidate
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse
import com.lagradost.cloudstream4.desktop.plugins.HealthState
import com.lagradost.cloudstream4.desktop.plugins.UseResult
import com.lagradost.cloudstream4.desktop.ui.Playable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A site with [pages], by url. Its cards are made from them */
internal open class FakeSite(
    override var name: String, vararg pages: suspend MainAPI.() -> LoadResponse, override var lang: String = "en",
    override val supportedTypes: Set<TvType> = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime),
) : MainAPI() {
    override var mainUrl = "https://${name.lowercase()}.example"
    val pages: Map<String, LoadResponse> = runBlocking { pages.map { it(this@FakeSite) }.associateBy { it.url } }
    val calls = CopyOnWriteArrayList<String>()
    var links: Map<String, List<ExtractorLink>> = emptyMap()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        calls += "search"
        return newSearchResponseList(pages.values.map { page -> newMovieSearchResponse(page.name, page.url, page.type) as SearchResponse })
    }

    override suspend fun load(url: String): LoadResponse? {
        calls += "load"
        return pages[url]
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        calls += "links"
        subtitleCallback(newSubtitleFile("English", "$mainUrl/$data.srt"))
        links[data].orEmpty().forEach(callback)
        return true
    }
}

internal fun movie(name: String, year: Int?, cast: List<String> = emptyList(), rating: String? = null, minutes: Int? = null): suspend MainAPI.() -> LoadResponse = {
    newMovieLoadResponse(name, "$mainUrl/$name-$year", TvType.Movie, "$name-$year") {
        this.year = year
        this.contentRating = rating
        this.duration = minutes
        addActors(cast)
    }
}

internal fun show(name: String, year: Int?, vararg seasons: Int): suspend MainAPI.() -> LoadResponse = {
    newTvSeriesLoadResponse(
        name, "$mainUrl/$name-$year", TvType.TvSeries,
        seasons.flatMapIndexed { s, count -> (1..count).map { e -> newEpisode("$name-s${s + 1}e$e", { season = s + 1; episode = e }, fix = false) } },
    ) { this.year = year }
}

internal object NoLookup : TitleLookup.Source {
    override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean) = emptyList<TitleCandidate>()
    override suspend fun otherNames(candidate: TitleCandidate) = emptyList<String>()
    override suspend fun byImdbId(imdbId: String): TitleCandidate? = null
    override suspend fun byId(id: Int, movie: Boolean): Pair<TitleCandidate, String?> = error("Not found")
    override suspend fun imdbId(candidate: TitleCandidate): String? = null
    override val isTranslated = false
}

class OtherExtensionsTest {
    init {
        TestHome.use()
    }

    private val dir = Files.createTempDirectory("others").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val health = ExtensionHealth(JsonFileStore(java.io.File(dir, "health.json")), { _, _ -> true }, waitMs = 10)
    private val own = FakeSite("Own")
    private val quick = OtherExtensions.Limits(answerMs = 400, extensionMs = 900, totalMs = 5_000)

    @AfterTest
    fun clean() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun others(vararg sites: MainAPI, lookup: TitleLookup.Source = NoLookup, limits: OtherExtensions.Limits = quick) =
        OtherExtensions({ listOf(own) + sites }, lookup, health, limits = limits)

    private val heat = WantedTitle.of(MediaEntry("Heat", "own/heat", "Own", type = TvType.Movie, year = 1995), Playable("d", "Heat"), null)
    private fun episode(season: Int, number: Int, name: String = "Dark", year: Int = 2017) =
        WantedTitle.of(MediaEntry(name, "own/$name", "Own", type = TvType.TvSeries, year = year), Playable("d", "x", season, number), null)

    private fun OtherExtensions.all(title: WantedTitle, byHand: Boolean = false) = runBlocking {
        val search = search(scope, title, AppData.library, byHand = byHand)
        generateSequence { runBlocking { search.next() } }.toList()
    }

    @Test
    fun findsTheMovieAmongOthersOfItsName() {
        val site = FakeSite("Other", movie("Heat", 1986), show("Heat", 1995, 3), movie("Heat 2", 1995), movie("Heat", 1995))
        val match = others(site).all(heat).single()
        assertEquals("Heat-1995", match.data)
        assertTrue(match.sure)
        // Only another one of that name
        assertEquals(emptyList(), others(FakeSite("Other", movie("Heat", 1986), show("Heat", 1995, 3))).all(heat))
    }

    @Test
    fun whatIsNotSureIsOffered() {
        // Two of the name and year, and one without a year
        val two = FakeSite("Two", movie("Heat", 1995), { newMovieLoadResponse("Heat", "$mainUrl/other", TvType.Movie, "other") { year = 1995 } })
        assertEquals(listOf(false, false), others(two).all(heat).map { it.sure })
        assertEquals(listOf(false), others(FakeSite("No year", movie("Heat", null))).all(heat).map { it.sure })
        // TMDB knows another movie of that name and year
        val lookup = object : TitleLookup.Source by NoLookup {
            override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean) =
                listOf(1, 2).map { TitleCandidate(it, true, listOf("Heat"), 1995, votes = 50) }
        }
        assertEquals(listOf(false), others(FakeSite("Other", movie("Heat", 1995)), lookup = lookup).all(heat).map { it.sure })
    }

    @Test
    fun findsTheEpisode() {
        val site = FakeSite("Other", show("Dark", 2017, 10, 8, 8))
        val match = others(site).all(episode(2, 3)).single()
        assertEquals("Dark-s2e3", match.data)
        assertEquals(2 to 3, match.season to match.episode)
        assertTrue(match.sure)
        assertEquals(emptyList(), others(FakeSite("Other", show("Dark", 2017, 10))).all(episode(2, 3)))
        assertEquals(emptyList(), others(FakeSite("Other", movie("Dark", 2017))).all(episode(1, 1)))
    }

    @Test
    fun theDubStaysTheDub() {
        val site = FakeSite("Other", {
            newAnimeLoadResponse("Naruto", "$mainUrl/n", TvType.Anime) {
                year = 2002
                addEpisodes(DubStatus.Subbed, listOf(newEpisode("sub", { episode = 1 }, fix = false)))
                addEpisodes(DubStatus.Dubbed, listOf(newEpisode("dub", { episode = 1 }, fix = false)))
            }
        })
        val subOnly = FakeSite("Sub", {
            newAnimeLoadResponse("Naruto", "$mainUrl/n", TvType.Anime) {
                year = 2002
                addEpisodes(DubStatus.Subbed, listOf(newEpisode("sub", { episode = 1 }, fix = false)))
            }
        })
        val media = MediaEntry("Naruto", "own/n", "Own", type = TvType.Anime, year = 2002)
        fun wanted(dub: DubStatus) = WantedTitle.of(media, Playable("d", "x", null, 1), TitleFacts.of(media).copy(episodes = mapOf(dub to listOf(EpisodeFacts("d", null, 1)))))
        assertEquals("dub", others(site).all(wanted(DubStatus.Dubbed)).single().data)
        assertEquals("sub", others(site).all(wanted(DubStatus.Subbed)).single().data)
        assertFalse(others(subOnly).all(wanted(DubStatus.Dubbed)).single().sure)
    }

    @Test
    fun aHangingExtensionDoesNotHoldUpTheOthers() {
        val hanging = object : FakeSite("Hangs", movie("Heat", 1995)) {
            // Blocks without noticing that it is cancelled, as many do
            override suspend fun search(query: String, page: Int): SearchResponseList? {
                Thread.sleep(20_000)
                return null
            }
        }
        val broken = object : FakeSite("Broken") {
            override suspend fun search(query: String, page: Int): SearchResponseList? = throw IllegalStateException("changed")
        }
        val start = System.currentTimeMillis()
        val one = OtherExtensions.Limits(atOnce = 1, answerMs = 400, extensionMs = 900, totalMs = 5_000)
        assertEquals("Good", others(hanging, broken, FakeSite("Good", movie("Heat", 1995)), limits = one).all(heat).single().extension)
        assertTrue(System.currentTimeMillis() - start < 4_000)
        // Nothing but hanging ones: the time is up
        val slow = (1..30).map { i -> object : FakeSite("Hangs $i") {
            override suspend fun search(query: String, page: Int): SearchResponseList? = null.also { Thread.sleep(3_000) }
        } }
        val again = System.currentTimeMillis()
        assertEquals(emptyList(), others(*slow.toTypedArray(), limits = one.copy(totalMs = 1_000)).all(heat))
        assertTrue(System.currentTimeMillis() - again < 2_500)
    }

    @Test
    fun aFewAtATimeAndNoneOnceOneIsFound() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        val sites = (1..12).map { i ->
            object : FakeSite("Site $i", movie("Heat", if (i == 5) 1995 else 1986)) {
                override suspend fun search(query: String, page: Int): SearchResponseList? {
                    most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                    Thread.sleep(40)
                    now.decrementAndGet()
                    return super.search(query, page)
                }
            }
        }
        runBlocking {
            val search = others(*sites.toTypedArray()).search(scope, heat, AppData.library)
            Thread.sleep(200)
            assertEquals(0, sites.sumOf { it.calls.size }, "asked before it was needed")
            assertEquals("Site 5", search.next()?.extension)
            Thread.sleep(400)
            val asked = sites.count { it.calls.isNotEmpty() }
            assertTrue(asked in 5..8, "$asked asked")
            assertEquals(3, most.get())
            // That one did not play
            assertNull(search.next())
            assertTrue(sites.all { it.calls.isNotEmpty() })
        }
    }

    @Test
    fun onlyExtensionsThatFit() {
        val french = FakeSite("French", movie("Heat", 1995), lang = "fr")
        val adult = FakeSite("Adult", movie("Heat", 1995), supportedTypes = setOf(TvType.Movie, TvType.NSFW))
        val music = FakeSite("Live", movie("Heat", 1995), supportedTypes = setOf(TvType.Live))
        val worked = FakeSite("Worked", lang = "en-US")
        val stopped = FakeSite("Stopped")
        val unknown = FakeSite("Unknown")
        health.record(worked, ExtensionUse.Search, UseResult.Worked, 10, "x")
        repeat(3) { health.record(stopped, ExtensionUse.Page, UseResult.Failed, 10, "$it", IllegalStateException()) }
        assertEquals(HealthState.Stopped, health.overall(stopped))
        val others = others(stopped, french, adult, music, unknown, worked)
        assertEquals(listOf("Worked", "Unknown", "Stopped"), others.candidates(heat).map { it.name })
        // By hand in another language too, said so and never sure
        assertEquals(listOf("Worked", "Unknown", "Stopped", "French"), others.candidates(heat, byHand = true).map { it.name })
        val match = others(french).all(heat, byHand = true).single()
        assertEquals("fr", match.language)
        assertFalse(match.sure)
        assertEquals(emptyList(), others(french).all(heat))
    }

    @Test
    fun oneThatIsRemovedMeanwhileIsNotAsked() {
        val site = FakeSite("Other", movie("Heat", 1995))
        // There when the list is made, gone before its page is loaded
        val others = OtherExtensions({ if (site.calls.isEmpty()) listOf(own, site) else listOf(own) }, NoLookup, health, limits = quick)
        assertEquals(emptyList(), others.all(heat))
        assertEquals(listOf("search"), site.calls.toList())
    }

    @Test
    fun aProfileWithAnAgeLimit() = runBlocking {
        val kid = Profiles.create(Profile("", "Kid", maxAge = 7))
        try {
            val media = MediaEntry("Heat", "u", "Other", type = TvType.Movie)
            // The page itself says it is not for children, TMDB is not even asked
            assertFalse(OtherExtensions.isAllowed(media, "R", kid.id))
            assertFalse(OtherExtensions.isAllowed(media, null, "deleted"))
            assertTrue(OtherExtensions.isAllowed(media, "R", Profile.MAIN))
        } finally {
            Profiles.delete(kid.id)
        }
        // What the profile may not see is neither played nor offered
        val asked = CopyOnWriteArrayList<String?>()
        val site = FakeSite("Other", movie("Heat", 1995, rating = "R"))
        val others = OtherExtensions({ listOf(own, site) }, NoLookup, health, { _, rating, _ -> asked += rating; false }, quick)
        assertEquals(emptyList(), others.all(heat))
        assertEquals(emptyList(), others.all(heat, byHand = true))
        assertEquals(listOf<String?>("R", "R"), asked.toList())
    }

    @Test
    fun remembersWhereAShowWorked() = runBlocking {
        val library = AppData.library
        val site = FakeSite("Other", show("Dark", 2017, 10, 8))
        val others = others(site)
        val first = others.all(episode(1, 1)).single()
        library.otherSources.worked("own/Dark", first)
        val known = assertNotNull(library.otherSources.of("own/Dark"))
        assertTrue(known.isNeeded())
        assertFalse(known.isNeeded(System.currentTimeMillis() + 13L * 60 * 60 * 1000))
        site.calls.clear()
        assertEquals("Dark-s1e2", others.open(known, episode(1, 2), library)?.data)
        assertEquals(listOf("load"), site.calls.toList(), "searched for a page that is known")
        // The own extension works again
        library.otherSources.ownWorked("own/Dark")
        assertFalse(library.otherSources.of("own/Dark")!!.isNeeded())
        // The person went back from it
        library.otherSources.refuse("own/Dark", first.extension, first.url)
        assertNull(library.otherSources.of("own/Dark"))
        assertEquals(listOf(false), others.all(episode(1, 2)).map { it.sure })
        // Until they pick it themselves
        library.otherSources.worked("own/Dark", first, byHand = true)
        assertEquals(listOf(true), others.all(episode(1, 2)).map { it.sure })
    }

    @Test
    fun rememberedAfterARestart() {
        val file = java.io.File(dir, "memory.json")
        OtherSources(JsonFileStore(file)).apply {
            worked("a", OtherMatch("Other", "u", "Dark", "d", dub = DubStatus.Dubbed), byHand = true)
            refuse("b", "Bad", "u")
        }
        JsonFileStore.flushAll()
        OtherSources(JsonFileStore(file)).run {
            assertEquals("Other", of("a")?.extension)
            assertEquals(DubStatus.Dubbed, of("a")?.dub)
            assertTrue(of("a")!!.byHand)
            assertTrue(isRefused("b", "Bad", "u"))
        }
    }

    @Test
    fun linksForADownload() = runBlocking {
        val link = newExtractorLink("S", "S", "https://x.example/1", ExtractorLinkType.VIDEO)
        val empty = FakeSite("Empty", movie("Heat", 1995))
        val good = FakeSite("Good", movie("Heat", 1995)).apply { links = mapOf("Heat-1995" to listOf(link)) }
        val unsure = FakeSite("Unsure", movie("Heat", null)).apply { links = mapOf("Heat-null" to listOf(link)) }
        val media = MediaEntry("Heat", "own/heat", "Own", type = TvType.Movie, year = 1995)
        val found = others(unsure, empty, good).tryEach(media, Playable("d", "Heat"), AppData.library) { it }
        assertEquals("Good", found?.match?.extension)
        assertEquals(1, found?.links?.size)
        assertEquals(1, found?.subtitles?.size)
        assertFalse("links" in unsure.calls)
        // It did not work there either
        assertNull(others(good).tryEach(media, Playable("d", "Heat"), AppData.library) { null })
        try {
            AppData.updateSettings { it.copy(otherExtensions = false) }
            assertNull(others(good).tryEach(media, Playable("d", "Heat"), AppData.library) { it })
        } finally {
            AppData.updateSettings { it.copy(otherExtensions = true) }
        }
    }
}
