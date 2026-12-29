package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.connections
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.ui.Playable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Videos and downloads over several connections, from a web server on this computer */
class SeveralConnectionsTest {
    private val folder = Files.createTempDirectory("cloudstream-several").toFile()
    private val show = MediaEntry("Show", "https://example.com/show", "None", type = TvType.TvSeries)
    private val video = fakeMp4(1440, 20 shl 20)
    private val servers = ArrayList<CappedServer>()

    init {
        TestHome.use()
        AppData.updateSettings { it.copy(downloadDirectory = folder.path, severalConnections = true) }
        DownloadManager.reconnectDelayMs = 20
        DownloadManager.freeBytes = { 500L shl 30 }
        connections.forgetForTests()
    }

    @AfterTest
    fun stop() {
        StreamProxy.endPlayback()
        DownloadManager.pauseAll()
        DownloadManager.downloads.value.forEach { DownloadManager.delete(it.id) }
        servers.forEach { it.close() }
        connections.forgetForTests()
        AppData.updateSettings { it.copy(downloadDirectory = "") }
        VpnGuard.isOn = { AppData.settings.value.vpnOnly }
        folder.deleteRecursively()
    }

    private fun server(server: CappedServer) = server.also {
        servers += it
        it.files["/v.mp4"] = video
    }

    private fun download(id: String, server: CappedServer, path: String = "/v.mp4") {
        val link = runBlocking { newExtractorLink("Source", "Source", server.url(path), if (path.endsWith("m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) }
        DownloadManager.enqueue(show, Playable(id, "Show · $id", 1, 1, runtimeMs = 24 * 60_000L), link)
    }

    private fun await(id: String, condition: (DownloadItem) -> Boolean): DownloadItem = runBlocking {
        withTimeout(30_000) { DownloadManager.downloads.first { list -> list.any { it.id == id && condition(it) } }.first { it.id == id } }
    }

    private fun finished(id: String) = await(id) { it.status == DownloadStatus.Completed || it.status == DownloadStatus.Failed }
    private fun files() = folder.walk().filter { it.isFile }.map { it.name }.toList().sorted()

    private fun assertDownloaded(id: String) {
        val item = finished(id)
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(video, item.file.readBytes())
        assertEquals(listOf("$id.mp4"), files())
    }

    @Test
    fun aFileComesInParts() {
        val server = server(CappedServer(perConnection = 12 shl 20))
        download("parts", server)
        assertDownloaded("parts")
        assertTrue(server.peak.get() in 2..6, "${server.peak}")
    }

    @Test
    fun partsArePausedAndResumed() {
        val server = server(CappedServer(perConnection = 8 shl 20))
        download("paused", server)
        await("paused") { it.downloadedBytes > 6 shl 20 }
        DownloadManager.pause("paused")
        awaitQuiet(server)
        Thread.sleep(300)
        assertEquals(listOf("paused.mp4.parts", "paused.mp4.parts.map"), files())
        val before = server.asked.size
        download("paused", server)
        assertDownloaded("paused")
        // Nothing that was there is loaded again
        assertTrue(server.asked.drop(before).none { it.range == null || it.range.startsWith("bytes=0-") })
    }

    @Test
    fun aFileBegunWithOneConnectionGoesOnWithSeveral() {
        val server = server(CappedServer(perConnection = 8 shl 20))
        AppData.updateSettings { it.copy(severalConnections = false) }
        download("old", server)
        await("old") { it.downloadedBytes > 2 shl 20 }
        DownloadManager.pause("old")
        awaitQuiet(server)
        Thread.sleep(300)
        assertEquals(listOf("old.mp4.part"), files())
        assertEquals(1, server.peak.get())
        AppData.updateSettings { it.copy(severalConnections = true) }
        download("old", server)
        assertDownloaded("old")
        assertTrue(server.peak.get() > 1)
        assertEquals(1, server.asked.count { it.range == null })
    }

    @Test
    fun aFullDiskPausesTheParts() {
        val server = server(CappedServer(perConnection = 12 shl 20))
        val huge = fakeMp4(1440, 90 shl 20)
        server.files["/v.mp4"] = huge
        var asked = 0
        // Enough before it starts, not when it is looked at again
        DownloadManager.freeBytes = { if (++asked <= 2) 500L shl 30 else 1L shl 30 }
        download("full", server)
        val item = await("full") { it.status == DownloadStatus.Paused }
        assertTrue(item.downloadedBytes > 50 shl 20)
        awaitQuiet(server)
        assertTrue(files().none { it.endsWith(".mp4") })
    }

    @Test
    fun brokenConnectionsArePickedUp() {
        val server = server(CappedServer(perConnection = 12 shl 20))
        // The second one never works, and the first is hung up on when it is asked for more
        server.hangUp = { server.asked.size == 2 || server.asked.size == 4 }
        download("broken", server)
        assertDownloaded("broken")
    }

    @Test
    fun aHostThatWantsOneConnectionGetsOne() {
        val server = server(CappedServer(perConnection = 20 shl 20, mostConnections = 1))
        download("one", server)
        assertDownloaded("one")
        assertEquals(1, server.asked.count { it.code == 429 })
    }

    @Test
    fun withoutRangesTheFirstConnectionGoesOn() {
        val server = server(CappedServer(perConnection = 20 shl 20, hasRanges = false))
        download("whole", server)
        assertDownloaded("whole")
        assertEquals(2, server.asked.size)
    }

    private fun get(url: String, from: Int? = null): HttpURLConnection =
        (URI(url).toURL().openConnection() as HttpURLConnection).apply { if (from != null) setRequestProperty("Range", "bytes=$from-") }

    private fun awaitQuiet(server: CappedServer) = runBlocking { withTimeout(30_000) { while (server.active.get() > 0) kotlinx.coroutines.delay(20) } }

    @Test
    fun theProxyLoadsAhead() {
        val server = server(CappedServer(perConnection = 12 shl 20))
        val url = StreamProxy.proxy(server.url("/v.mp4"), emptyMap(), null, ahead = true)
        assertContentEquals(video, get(url).inputStream.readBytes())
        assertTrue(server.peak.get() in 2..6, "${server.peak}")
        // A seek
        val seek = get(url, from = 7_000_001)
        assertEquals(206, seek.responseCode)
        assertEquals("bytes 7000001-${video.size - 1}/${video.size}", seek.getHeaderField("Content-Range"))
        assertContentEquals(video.copyOfRange(7_000_001, video.size), seek.inputStream.readBytes())
        awaitQuiet(server)
    }

    @Test
    fun nothingGoesOnAfterThePlayerClosed() {
        val server = server(CappedServer(perConnection = 2 shl 20))
        val url = StreamProxy.proxy(server.url("/v.mp4"), emptyMap(), null, ahead = true)
        val input = get(url).inputStream
        input.readNBytes(3 shl 20)
        assertTrue(server.active.get() > 1)
        StreamProxy.endPlayback()
        awaitQuiet(server)
        input.close()
    }

    @Test
    fun aRefusedConnectionDoesNotBreakTheVideo() {
        for (host in listOf(CappedServer(perConnection = 20 shl 20, mostConnections = 1), CappedServer(perConnection = 20 shl 20, hasRanges = false))) {
            connections.forgetForTests()
            val url = StreamProxy.proxy(server(host).url("/v.mp4"), emptyMap(), null, ahead = true)
            assertContentEquals(video, get(url).inputStream.readBytes())
            assertTrue(host.asked.count { it.code != 206 } <= 2)
        }
    }

    private fun CappedServer.stream(count: Int, size: Int, head: String = "", end: String = "#EXT-X-ENDLIST\n"): ByteArray {
        val segments = List(count) { Random(it).nextBytes(size).also { bytes -> bytes[0] = 0x47; bytes[1] = 0 } }
        segments.forEachIndexed { i, bytes -> files["/s$i.ts"] = bytes }
        files["/l.m3u8"] = ("#EXTM3U\n$head" + segments.indices.joinToString("") { "#EXTINF:100,\ns$it.ts\n" } + end).toByteArray()
        return segments.reduce { a, b -> a + b }
    }

    @Test
    fun segmentsComeInOrder() {
        val server = server(CappedServer(perConnection = 2 shl 20))
        val all = server.stream(16, 300_000)
        download("hls", server, "/l.m3u8")
        val item = finished("hls")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(all, item.file.readBytes())
        assertEquals(listOf("hls.ts"), files())
        assertTrue(server.peak.get() in 2..6, "${server.peak}")
        assertEquals(16, server.asked.count { it.path.endsWith(".ts") })
    }

    private fun CappedServer.play(): Pair<List<String>, ByteArray> {
        val url = StreamProxy.proxy(url("/l.m3u8"), emptyMap(), null, ahead = true)
        val listed = get(url).inputStream.readBytes().decodeToString().lines().filter { it.startsWith("http") }
        return listed to listed.map { get(it).inputStream.readBytes() }.reduce { a, b -> a + b }
    }

    @Test
    fun theNextSegmentsAreThereAlready() {
        val server = server(CappedServer(perConnection = 2 shl 20))
        val all = server.stream(12, 300_000)
        val (listed, played) = server.play()
        assertContentEquals(all, played)
        assertTrue(server.peak.get() in 2..6)
        assertEquals(12, server.asked.count { it.path.endsWith(".ts") })
        // Back to the start and somewhere else
        assertContentEquals(server.files["/s0.ts"], get(listed[0]).inputStream.readBytes())
        assertContentEquals(server.files["/s9.ts"], get(listed[9]).inputStream.readBytes())
        StreamProxy.endPlayback()
        awaitQuiet(server)
    }

    @Test
    fun aLiveStreamIsOnlyLoadedAsFarAsItIsListed() {
        val server = server(CappedServer(perConnection = 4 shl 20))
        val all = server.stream(5, 200_000, end = "")
        server.files["/s5.ts"] = ByteArray(1000)
        assertContentEquals(all, server.play().second)
        Thread.sleep(200)
        assertEquals(5, server.asked.count { it.path.endsWith(".ts") })
    }

    @Test
    fun encryptedSegmentsAreGivenToThePlayerAsTheyAre() {
        val server = server(CappedServer(perConnection = 2 shl 20))
        val all = server.stream(6, 100_000, head = "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n")
        assertContentEquals(all, server.play().second)
        assertEquals(6, server.asked.count { it.path.endsWith(".ts") })
    }

    @Test
    fun playlistsTellWhatCanBeLoadedAhead() {
        val base = "https://a.example/x/l.m3u8"
        val head = "#EXTM3U\n#EXTINF:4,\n1.ts\n#EXTINF:4,\n../2.ts?a=b\n"
        assertEquals(listOf("https://a.example/x/1.ts", "https://a.example/2.ts?a=b"), HlsPlaylist.segments(base, head))
        assertEquals(2, HlsPlaylist.segments(base, "#EXT-X-KEY:METHOD=NONE\n$head")?.size)
        assertEquals(2, HlsPlaylist.segments(base, "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n$head")?.size)
        assertNull(HlsPlaylist.segments(base, "#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:10@0\n1.ts\n"))
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nhigh.m3u8\n"
        assertNull(HlsPlaylist.segments(base, master))
        assertEquals(setOf("https://a.example/x/low.m3u8", "https://a.example/x/high.m3u8"), HlsPlaylist.variants(base, master))
        assertEquals(emptySet(), HlsPlaylist.variants(base, head))
    }

    @Test
    fun downloadsWaitForAVpn() {
        val server = server(CappedServer())
        VpnGuard.isOn = { true }
        VpnGuard.isVpnRoute = { false }
        VpnGuard.forget()
        try {
            download("vpn", server)
            runBlocking { withTimeout(5_000) { DownloadManager.waitsForVpn.first { it } } }
            Thread.sleep(300)
            assertEquals(0, server.asked.size)
            VpnGuard.goOnWithout(Use.Download)
            assertDownloaded("vpn")
        } finally {
            VpnGuard.isVpnRoute = com.lagradost.cloudstream4.desktop.net.Routes::isThroughVpn
            VpnGuard.isOn = { AppData.settings.value.vpnOnly }
            VpnGuard.forget()
        }
    }
}
