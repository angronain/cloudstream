package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.downloads.AutoDownloads
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The next episodes of a show from an extension that has no links, so nothing is downloaded for real */
class AutoDownloadsTest {
    private val url = "https://example.com/auto/${System.nanoTime()}"
    private val media = MediaEntry("Anime", url, API, type = TvType.Anime)
    private var online = true
    private val folder = Files.createTempDirectory("cloudstream-auto").toFile()

    private val api = object : MainAPI() {
        override var name = API
        override var mainUrl = "https://example.com"
        override suspend fun load(url: String): LoadResponse {
            if (!online) throw java.net.UnknownHostException("example.com")
            fun list(dub: String): List<Episode> = (1..2).flatMap { season -> (1..3).map { episode(dub, season, it) } } +
                newEpisode("$url/$dub/s2e4") { season = 2; episode = 4; date = System.currentTimeMillis() + 86_400_000L }
            return newAnimeLoadResponse("Anime", url, TvType.Anime) {
                addEpisodes(DubStatus.Subbed, list("sub"))
                addEpisodes(DubStatus.Dubbed, list("dub"))
            }
        }

        private fun episode(dub: String, season: Int, number: Int) =
            newEpisode("$url/$dub/s${season}e$number") { this.season = season; this.episode = number }
    }

    init {
        TestHome.use()
        AppData.updateSettings { it.copy(downloadDirectory = folder.path) }
        APIHolder.addPluginMapping(api)
        DownloadManager.freeBytes = { 500L shl 30 }
    }

    @AfterTest
    fun stop() {
        AutoDownloads.setFollowed(media, false)
        DownloadManager.downloads.value.forEach { DownloadManager.delete(it.id) }
        APIHolder.removePluginMapping(api)
        AppData.removeHistory(url)
        AppData.updateSettings { it.copy(downloadDirectory = "", autoDownloadCount = 2, deleteWatchedDownloads = false) }
        folder.deleteRecursively()
    }

    private fun queued() = DownloadManager.downloads.value.map { it.id.removePrefix("$url/") }.sorted()

    private fun awaitQueued(vararg ids: String) = runBlocking {
        withTimeout(10_000) { DownloadManager.downloads.first { list -> list.map { it.id.removePrefix("$url/") }.containsAll(ids.toList()) } }
        assertEquals(ids.toList().sorted(), queued())
    }

    private fun watch(episode: String, fraction: Float) = AppData.saveProgress(
        WatchProgress(media, "Anime · $episode", "$url/$episode", positionMs = (1_440_000 * fraction).toLong(), durationMs = 1_440_000)
    )

    @Test
    fun offUntilTurnedOn() = runBlocking {
        AutoDownloads.lookUp(media, "$url/sub/s1e1")
        assertEquals(emptyList(), queued())
    }

    @Test
    fun theDubThatIsWatchedAndOnToTheNextSeason() = runBlocking {
        AutoDownloads.setFollowed(media, true)
        AppData.updateSettings { it.copy(autoDownloadCount = 3) }
        AutoDownloads.lookUp(media, "$url/dub/s1e2")
        assertEquals(listOf("dub/s1e3", "dub/s2e1", "dub/s2e2"), queued())
        assertTrue(DownloadManager.downloads.value.all { it.automatic })
        // Episodes that are not out yet are left out
        AutoDownloads.lookUp(media, "$url/sub/s2e2")
        assertEquals(listOf("sub/s2e3"), queued().filter { it.startsWith("sub") })
    }

    @Test
    fun watchingAnEpisodeAndTurningItOn() {
        watch("sub/s1e1", 0.2f)
        AutoDownloads.start()
        // Uses where the user is right away
        AutoDownloads.setFollowed(media, true)
        awaitQueued("sub/s1e2", "sub/s1e3")
        runBlocking { withTimeout(10_000) { DownloadManager.downloads.first { list -> list.all { it.status == DownloadStatus.Failed } } } }
        watch("sub/s1e2", 0.5f)
        Thread.sleep(300)
        assertEquals(listOf("sub/s1e2", "sub/s1e3"), queued())
        watch("sub/s1e2", 0.95f)
        awaitQueued("sub/s1e2", "sub/s1e3", "sub/s2e1")
    }

    @Test
    fun withoutAConnectionItIsTriedAgainLater() = runBlocking {
        AutoDownloads.setFollowed(media, true)
        online = false
        AutoDownloads.lookUp(media, "$url/sub/s1e1")
        assertEquals(emptyList(), queued())
        online = true
        assertTrue(AutoDownloads.isPending(url))
        AutoDownloads.lookUp(media, "$url/sub/s1e1")
        assertEquals(listOf("sub/s1e2", "sub/s1e3"), queued())
        assertFalse(AutoDownloads.isPending(url))
    }

    @Test
    fun nothingIsDeletedThatIsOpenOrByDefault() = runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") {
            val body = fakeMp4(1440, 50_000)
            it.sendResponseHeaders(200, body.size.toLong())
            it.responseBody.write(body)
            it.close()
        }
        server.start()
        val withLinks = object : MainAPI() {
            override var name = "AutoDownloadsLinks"
            override var mainUrl = "https://example.com"
            override suspend fun loadLinks(
                data: String, isCasting: Boolean, subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
                callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
            ): Boolean {
                callback(com.lagradost.cloudstream3.utils.newExtractorLink("A", "A", "http://127.0.0.1:${server.address.port}/v.mp4", com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO))
                return true
            }
        }
        APIHolder.addPluginMapping(withLinks)
        try {
            val show = media.copy(apiName = withLinks.name)
            val episode = com.lagradost.cloudstream4.desktop.ui.Playable("$url/sub/s1e2", "Anime · S1 E2", 1, 2)
            DownloadManager.enqueueAutomatic(show, listOf(episode))
            val item = withTimeout(10_000) { DownloadManager.downloads.first { list -> list.single().status == DownloadStatus.Completed } }.single()
            watch("sub/s1e2", 0.95f)
            AutoDownloads.deleteWatched()
            assertTrue(item.file.exists(), "off by default")
            AppData.updateSettings { it.copy(deleteWatchedDownloads = true) }
            AutoDownloads.opened(show, episode.data)
            AutoDownloads.deleteWatched()
            assertTrue(item.file.exists(), "open in the player")
            AutoDownloads.closed(episode.data)
            assertTrue(item.file.exists(), "just closed")
            AutoDownloads.deleteWatched()
            assertFalse(item.file.exists())
            assertEquals(emptyList(), queued())
        } finally {
            APIHolder.removePluginMapping(withLinks)
            server.stop(0)
        }
    }

    @Test
    fun eachProfileFollowsItsOwnShows() = runBlocking {
        AutoDownloads.setFollowed(media, true)
        val main = AppData.library
        val other = Profiles.create(Profile("", "Other"))
        try {
            Profiles.switchTo(other.id)
            assertFalse(url in AutoDownloads.followed.value)
            AutoDownloads.lookUp(media, "$url/sub/s1e1")
            assertEquals(emptyList(), queued(), "it is only on for the other one")
            // A lookup that was started before the profile changed
            AutoDownloads.lookUp(media, "$url/sub/s1e1", main)
            assertEquals(listOf("sub/s1e2", "sub/s1e3"), queued())
            assertTrue(DownloadManager.downloads.value.all { it.profile == Profile.MAIN })
        } finally {
            Profiles.switchTo(Profile.MAIN)
            assertTrue(Profiles.delete(other.id))
        }
        assertTrue(url in AutoDownloads.followed.value)
    }

    private companion object {
        const val API = "AutoDownloadsTest"
    }
}
