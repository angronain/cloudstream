package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.TestServer
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Connection
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.mp4
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.PlayerState
import com.lagradost.cloudstream4.desktop.ui.PlayerViewModel
import com.lagradost.cloudstream4.desktop.ui.expectedLength
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The player's side: when it goes to another extension, and how it gets back */
class PlayerFailoverTest {
    init {
        TestHome.use()
        assumeTrue("There is no network interface", Connection.hasNetwork())
    }

    private val server = TestServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("player-failover").toFile()
    private val health = ExtensionHealth(JsonFileStore(File(dir, "health.json")), { _, _ -> true }, waitMs = 10)
    private val library = AppData.library
    private var own: FakeSite? = null

    @AfterTest
    fun stop() {
        scope.cancel()
        server.close()
        own?.let(APIHolder::removePluginMapping)
        dir.deleteRecursively()
        AppData.updateSettings { it.copy(otherExtensions = true) }
    }

    private fun link(path: String, quality: Int = 1080) = runBlocking {
        newExtractorLink("Source", path, server.url(path), ExtractorLinkType.VIDEO) { this.quality = quality }
    }

    private fun good(path: String, seconds: Int = 5400, quality: Int = 1080) = link(path, quality).also { server.serve(path, mp4(seconds)) }
    private fun dead(path: String) = link(path).also { server.serve(path, ByteArray(0), code = 403) }

    private fun ownSite(vararg links: ExtractorLink) = FakeSite("Own ${dir.name}").also {
        it.links = mapOf("d" to links.toList())
        own = it
        APIHolder.addPluginMapping(it)
    }

    private fun other(name: String, vararg links: ExtractorLink, year: Int? = 1995) =
        FakeSite(name, movie("Heat", year)).also { it.links = mapOf("Heat-$year" to links.toList()) }

    private val media get() = MediaEntry("Heat", "own/${dir.name}", own!!.name, type = TvType.Movie, year = 1995)

    private fun open(vararg sites: FakeSite, silentMs: Long = 30_000, playable: Playable = Playable("d", "Heat"), media: MediaEntry = this.media): PlayerViewModel {
        val others = OtherExtensions({ listOf(own!!) + sites }, NoLookup, health, limits = OtherExtensions.Limits(answerMs = 1_000, extensionMs = 2_000, totalMs = 6_000))
        return PlayerViewModel(
            scope, media.apiName, playable.data, media.url, expectedLength(media, playable), WantedTitle.of(media, playable, null), others, health, silentMs,
        ).also { it.loadLinksOnce() }
    }

    private fun PlayerViewModel.await(condition: (PlayerState) -> Boolean): PlayerState = runBlocking { withTimeout(20_000) { state.first(condition) } }

    /** Every link of the title's own extension fails */
    private fun PlayerViewModel.failOwn() {
        while (true) {
            val s = await { it.selectedLink != null }
            if (s.continuingWith != null) return
            nextLink()
        }
    }

    @Test
    fun goesOnInAnotherExtension() {
        ownSite(dead("/dead"))
        val wrong = other("Wrong", good("/wrong"), year = 1986)
        val viewModel = open(wrong, other("Other", good("/good")))
        viewModel.failOwn()
        val s = viewModel.state.value
        assertEquals("Other", s.continuingWith)
        assertEquals("Other · /good · 1080p", s.labelOf(s.selectedLink!!))
        assertNull(s.error)
        assertFalse("links" in wrong.calls)
        // Its subtitles come before those of the one that does not play
        assertEquals("https://other.example/Heat-1995.srt", s.subtitles.first().url)
        viewModel.settled()
        assertEquals("Other", library.otherSources.of(media.url)?.extension)
        assertFalse(viewModel.await { !it.isLoadingLinks }.elsewhere.isLooking)
    }

    @Test
    fun oneAfterAnotherUntilNoneIsLeft() {
        ownSite()
        val viewModel = open(other("A", dead("/a")), other("B"), other("C", good("/c")))
        val tried = ArrayList<String?>()
        var end: PlayerState
        while (true) {
            end = viewModel.await { it.selectedLink != null || it.error != null }
            if (end.error != null) break
            tried += end.continuingWith
            viewModel.nextLink()
        }
        // The dead one gets its try as well
        assertEquals(listOf("A", "C"), tried.map { it!! }.sorted())
        assertFalse(end.isLoadingLinks)
        assertFalse(end.elsewhere.isLooking)
        assertEquals("None of the links could be played", end.error)
    }

    @Test
    fun offersWhatItIsNotSureOf() {
        ownSite()
        val viewModel = open(other("No year", good("/maybe"), year = null))
        val end = viewModel.await { it.error != null }
        assertNull(end.selectedLink)
        val match = end.elsewhere.candidates.single()
        assertFalse(match.sure)
        viewModel.playFrom(match)
        assertEquals("No year", viewModel.await { it.selectedLink != null }.continuingWith)
        viewModel.settled()
        assertTrue(library.otherSources.of(media.url)!!.byHand)
    }

    @Test
    fun asBeforeWhenItIsOff() {
        AppData.updateSettings { it.copy(otherExtensions = false) }
        ownSite()
        val site = other("Other", good("/good"))
        val viewModel = open(site)
        assertEquals("No playable links found", viewModel.await { it.error != null }.error)
        assertTrue(site.calls.isEmpty())
        // By hand it still can
        viewModel.lookElsewhere()
        val match = viewModel.await { it.elsewhere.candidates.isNotEmpty() }.elsewhere.candidates.single()
        viewModel.playFrom(match)
        assertEquals("Other", viewModel.await { it.selectedLink != null }.continuingWith)
    }

    @Test
    fun byHandAndBackWhenNothingPlaysThere() {
        ownSite(good("/own"))
        val viewModel = open(other("Empty"), other("Dead", dead("/dead")))
        val first = viewModel.await { it.selectedLink != null }.selectedLink!!
        viewModel.settled()
        viewModel.lookElsewhere()
        val found = viewModel.await { it.elsewhere.candidates.size == 2 }
        assertEquals(first, found.selectedLink, "the video goes on meanwhile")
        for (match in found.elsewhere.candidates) {
            viewModel.playFrom(match)
            var s = viewModel.await { it.selectedLink != null }
            // The dead one gets its try
            if (s.continuingWith != null) {
                viewModel.nextLink()
                s = viewModel.await { it.selectedLink != null }
            }
            assertEquals(first, s.selectedLink)
            assertEquals(match.extension, s.elsewhere.nothingIn)
        }
        assertTrue(viewModel.state.value.elsewhere.candidates.isEmpty())
    }

    @Test
    fun goingBackStaysBack() {
        val site = ownSite()
        val viewModel = open(other("Other", good("/good")))
        viewModel.failOwn()
        viewModel.settled()
        site.links = mapOf("d" to listOf(good("/own")))
        viewModel.goBack()
        val s = viewModel.await { it.selectedLink != null && it.continuingWith == null }
        assertEquals("/own", s.selectedLink?.name)
        viewModel.settled()
        assertNull(library.otherSources.of(media.url))
        // It fails too: the person said no to the other one
        viewModel.nextLink()
        assertNotNull(viewModel.await { it.error != null })
        assertTrue(library.otherSources.isRefused(media.url, "Other", "https://other.example/Heat-1995"))
    }

    @Test
    fun stopped() {
        ownSite()
        val site = object : FakeSite("Hangs") {
            override suspend fun search(query: String, page: Int): SearchResponseList? = null.also { Thread.sleep(3_000) }
        }
        val viewModel = open(site)
        viewModel.await { it.elsewhere.isLooking && it.elsewhere.asking == listOf("Hangs") }
        viewModel.stopLooking()
        val s = viewModel.await { it.error != null }
        assertFalse(s.isLoadingLinks)
        assertFalse(s.elsewhere.isLooking)
    }

    @Test
    fun nothingIsAskedOnceThePlayerIsClosed() {
        ownSite()
        val slow = object : FakeSite("Slow", movie("Heat", 1995)) {
            override suspend fun search(query: String, page: Int): SearchResponseList? {
                Thread.sleep(600)
                return super.search(query, page)
            }
        }
        val viewModel = open(slow)
        viewModel.await { it.elsewhere.asking.isNotEmpty() }
        viewModel.close()
        Thread.sleep(1_200)
        assertEquals(listOf("search"), slow.calls.toList())
        assertNull(viewModel.state.value.selectedLink)
        assertNull(library.otherSources.of(media.url))
    }

    @Test
    fun anExtensionThatHangsIsNotWaitedForAlone() {
        own = object : FakeSite("Own ${dir.name}") {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                Thread.sleep(15_000)
                return false
            }
        }.also(APIHolder::addPluginMapping)
        val viewModel = open(other("Other", good("/good")), silentMs = 1_000)
        val start = System.currentTimeMillis()
        assertEquals("Other", viewModel.await { it.selectedLink != null }.continuingWith)
        assertTrue(System.currentTimeMillis() - start < 9_000)
    }

    @Test
    fun aVideoOfAnotherLengthIsNotIt() {
        ownSite()
        library.saveProgress(WatchProgress(media, null, "d", null, null, 60_000, 5_400_000))
        val viewModel = open(other("Long", good("/long", 9_000)), other("Same", good("/same", 5_500)))
        assertEquals("Same", viewModel.await { it.selectedLink != null }.continuingWith)
        val link = viewModel.state.value.selectedLink!!
        assertFalse(viewModel.isTooShort(link, 5_500_000))
        assertTrue(viewModel.isTooShort(link, 9_000_000))
    }

    @Test
    fun aVideoThatIsCutOff() {
        val hour = 60 * 60_000L
        assertTrue(endedEarly(hour / 3, hour))
        assertFalse(endedEarly(hour - 5 * 60_000, hour))
        assertFalse(endedEarly(20_000, 100_000))
        // Another link ends there too
        assertFalse(endedEarly(hour / 3, hour, lastCutMs = hour / 3 + 5_000))
        assertTrue(endedEarly(hour / 2, hour, lastCutMs = hour / 3))
        // Streams of unknown length
        assertFalse(endedEarly(hour, 0))
    }

    @Test
    fun theNextEpisodeGoesOnThere() {
        val site = ownSite()
        val show = MediaEntry("Dark", "own/show-${dir.name}", site.name, type = TvType.TvSeries, year = 2017)
        val other = FakeSite("Other", show("Dark", 2017, 10)).also { it.links = mapOf("Dark-s1e1" to listOf(good("/e1")), "Dark-s1e2" to listOf(good("/e2"))) }
        val first = open(other, playable = Playable("o1", "E1", 1, 1), media = show)
        val s = first.await { it.selectedLink != null }
        first.settled()
        // As the player saves it: with the title the person opened
        val source = SavedSource.from(s.selectedLink!!).copy(extension = s.continuingWith)
        library.saveProgress(WatchProgress(show, "E1", "o1", 1, 1, 60_000, 5_400_000), source)
        assertEquals(1, library.history.value.count { it.media.name == "Dark" })
        first.close()

        // Its own extension only fails after a while, that is not waited for. And the page is known, so nothing is searched
        other.calls.clear()
        val second = open(other, playable = Playable("o2", "E2", 1, 2), media = show)
        assertEquals("/e2", second.await { it.selectedLink != null }.selectedLink?.name)
        assertEquals(listOf("load", "links"), other.calls.toList())
        second.close()

        // The first one again: its link starts right away
        val again = open(other, playable = Playable("o1", "E1", 1, 1), media = show)
        assertEquals("Other", again.await { it.selectedLink != null }.continuingWith)
        again.close()

        // The own one works again, it goes first the next time
        site.links = mapOf("o3" to listOf(good("/own3")))
        library.otherSources.ownWorked(show.url)
        val third = open(other, playable = Playable("o3", "E3", 1, 3), media = show)
        assertNull(third.await { it.selectedLink != null }.continuingWith)
    }
}
