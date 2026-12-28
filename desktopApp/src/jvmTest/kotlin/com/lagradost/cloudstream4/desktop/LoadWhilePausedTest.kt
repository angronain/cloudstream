package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.connections
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import java.net.HttpURLConnection
import java.net.URI
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A player that stops reading for a while, with a web server on this computer */
class LoadWhilePausedTest {
    private val video = Random(7).nextBytes(48 shl 20)
    private val servers = ArrayList<CappedServer>()

    init {
        TestHome.use()
        AppData.updateSettings { it.copy(severalConnections = true, loadWhilePaused = true, loadedDiskGb = 1) }
        StreamProxy.endPlayback()
        connections.forgetForTests()
    }

    @AfterTest
    fun stop() {
        StreamProxy.endPlayback()
        servers.forEach { it.close() }
        connections.forgetForTests()
        VpnGuard.isOn = { AppData.settings.value.vpnOnly }
        VpnGuard.isVpnRoute = com.lagradost.cloudstream4.desktop.net.Routes::isThroughVpn
        VpnGuard.forget()
        AppData.updateSettings { it.copy(severalConnections = true, loadWhilePaused = true, loadedDiskGb = 5) }
    }

    private fun server(server: CappedServer = CappedServer(perConnection = 24 shl 20)) = server.also {
        servers += it
        it.files["/v.mp4"] = video
    }

    private fun open(server: CappedServer, path: String = "/v.mp4") = StreamProxy.proxy(server.url(path), emptyMap(), null, ahead = true)
    private fun get(url: String, from: Int = 0) = (URI(url).toURL().openConnection() as HttpURLConnection).apply { setRequestProperty("Range", "bytes=$from-") }
    private fun until(what: String, seconds: Int = 20, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!condition()) if (System.currentTimeMillis() > end) error("Never $what") else Thread.sleep(10)
    }

    /** Up to where all of it is loaded */
    private fun loaded() = StreamProxy.loaded(0f).firstOrNull()?.endInclusive ?: 0f

    @Test
    fun aPausedFileIsLoadedToTheEnd() {
        val server = server()
        val url = open(server)
        val input = get(url).inputStream
        input.readNBytes(1 shl 20)
        Thread.sleep(2_500)
        // As long as it plays it stops 32 MB ahead of what the buffers of the system took
        assertTrue(loaded() in 0.6f..0.9f, "${loaded()}")
        StreamProxy.playerIs(paused = true, lengthMs = 60_000)
        until("loaded") { loaded() == 1f }
        until("quiet") { server.active.get() == 0 }

        // Whatever the player asks for now comes from here, back and forth, also after it went on
        server.close()
        assertContentEquals(video.copyOfRange(1 shl 20, video.size), input.readBytes())
        StreamProxy.playerIs(paused = false, lengthMs = 60_000)
        for (from in listOf(40_000_001, 3, 17_000_000)) {
            val seek = get(url, from)
            assertEquals(206, seek.responseCode)
            assertEquals("bytes $from-${video.size - 1}/${video.size}", seek.getHeaderField("Content-Range"))
            assertEquals("video/mp4", seek.getHeaderField("Content-Type"))
            assertContentEquals(video.copyOfRange(from, video.size), seek.inputStream.readBytes())
        }
        StreamProxy.endPlayback()
        assertEquals(0, StreamProxy.inMemoryBytes + StreamProxy.onDiskBytes)
    }

    @Test
    fun oneConnectionIsEnough() {
        AppData.updateSettings { it.copy(severalConnections = false, loadedDiskGb = 0) }
        val server = server(CappedServer(perConnection = 60 shl 20))
        val url = open(server)
        val input = get(url).inputStream
        input.readNBytes(1 shl 20)
        StreamProxy.playerIs(paused = true, lengthMs = 60_000)
        until("quiet") { server.active.get() == 0 }
        assertEquals(1, server.peak.get())
        assertEquals(1, server.asked.size)
        assertEquals(1f, loaded())
        assertEquals(0, StreamProxy.onDiskBytes)
        assertContentEquals(video.copyOfRange(1 shl 20, video.size), input.readBytes())
    }

    @Test
    fun withTheSettingOffNothingIsKept() {
        AppData.updateSettings { it.copy(loadWhilePaused = false) }
        val server = server()
        val url = open(server)
        val input = get(url).inputStream
        input.readNBytes(1 shl 20)
        StreamProxy.playerIs(paused = true, lengthMs = 60_000)
        Thread.sleep(2_500)
        assertTrue(StreamProxy.inMemoryBytes in (28L shl 20)..(33L shl 20), "${StreamProxy.inMemoryBytes}")
        assertEquals(0, StreamProxy.onDiskBytes)
        assertEquals(emptyList(), StreamProxy.loaded(0f))
        assertContentEquals(video.copyOfRange(1 shl 20, video.size), input.readBytes())
        val before = server.asked.size
        assertContentEquals(video.copyOfRange(5 shl 20, 6 shl 20), get(url, 5 shl 20).inputStream.use { it.readNBytes(1 shl 20) })
        assertTrue(server.asked.size > before)
    }

    @Test
    fun aHostThatIsGoneForAWhileDoesNotEndIt() {
        val server = server()
        var isGone = false
        server.hangUp = { isGone }
        val input = get(open(server)).inputStream
        input.readNBytes(1 shl 20)
        isGone = true
        StreamProxy.playerIs(paused = true, lengthMs = 60_000)
        Thread.sleep(3_500)
        // It is left alone after a few attempts
        val asked = server.asked.size
        assertTrue(asked < 20, "$asked")
        isGone = false
        // The player gets to what is missing before the host is tried again
        assertContentEquals(video.copyOfRange(1 shl 20, video.size), input.readBytes())
    }

    @Test
    fun nothingLoadsWithoutTheVpn() {
        val server = server(CappedServer(perConnection = 6 shl 20))
        var isVpn = true
        VpnGuard.isOn = { true }
        VpnGuard.isVpnRoute = { isVpn }
        VpnGuard.forget()
        val input = get(open(server)).inputStream
        input.readNBytes(1 shl 20)
        StreamProxy.playerIs(paused = true, lengthMs = 60_000)
        Thread.sleep(300)
        isVpn = false
        until("quiet") { server.active.get() == 0 }
        val asked = server.asked.size
        val before = loaded()
        Thread.sleep(1_500)
        assertEquals(asked, server.asked.size)
        assertEquals(before, loaded(), 0.02f)
        isVpn = true
        until("loaded") { loaded() == 1f }
        assertContentEquals(video.copyOfRange(1 shl 20, video.size), input.readBytes())
    }

    @Test
    fun aDownloadGetsTheHostOnceEnoughIsLoaded() {
        val server = server(CappedServer(perConnection = 40 shl 20))
        val input = get(open(server)).inputStream
        input.readNBytes(1 shl 20)
        connections.transfer(server.url("/"), Use.Download).use { download ->
            // It only takes one connection at a time, and the video has it
            download.refused("test")
            assertEquals(0, download.allowed)
            StreamProxy.playerIs(paused = true, lengthMs = 60_000)
            until("left to the download") { download.allowed == 1 }
            until("quiet") { server.active.get() == 0 }
            assertTrue(loaded() in 0.6f..0.95f, "${loaded()}")
            StreamProxy.playerIs(paused = false, lengthMs = 60_000)
            assertEquals(0, download.allowed)
        }
        input.close()
    }

    private fun CappedServer.stream(count: Int, size: Int, head: String = ""): List<ByteArray> {
        val segments = List(count) { Random(it).nextBytes(size).also { bytes -> bytes[0] = 0x47; bytes[1] = 0 } }
        segments.forEachIndexed { i, bytes -> files["/s$i.ts"] = bytes }
        files["/key"] = ByteArray(16) { it.toByte() }
        files["/l.m3u8"] = ("#EXTM3U\n$head" + segments.indices.joinToString("") { "#EXTINF:4,\ns$it.ts\n" } + "#EXT-X-ENDLIST\n").toByteArray()
        return segments
    }

    private fun lines(url: String) = get(url).inputStream.readBytes().decodeToString().lines()

    @Test
    fun aPausedPlaylistIsLoadedToTheEndWithItsKey() {
        val server = server()
        val segments = server.stream(60, 400_000, head = "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n")
        val lines = lines(open(server, "/l.m3u8"))
        val urls = lines.filter { it.startsWith("http") }
        assertContentEquals(segments[0], URI(urls[0]).toURL().readBytes())
        Thread.sleep(1_000)
        // As long as it plays it stops 8 segments ahead
        assertEquals(9, server.asked.count { it.path.endsWith(".ts") })
        StreamProxy.playerIs(paused = true, lengthMs = 240_000)
        until("loaded") { loaded() == 1f }
        until("quiet") { server.active.get() == 0 }
        assertEquals(60, server.asked.count { it.path.endsWith(".ts") })

        server.close()
        for (i in listOf(1, 2, 40, 41, 5, 0, 59)) assertContentEquals(segments[i], URI(urls[i]).toURL().readBytes())
        val key = lines.first { it.startsWith("#EXT-X-KEY") }.substringAfter("URI=\"").substringBefore('"')
        assertContentEquals(ByteArray(16) { it.toByte() }, URI(key).toURL().readBytes())
    }

    @Test
    fun aLiveStreamIsNotLoadedFurther() {
        val server = server()
        server.stream(30, 100_000)
        server.files["/l.m3u8"] = server.files.getValue("/l.m3u8").decodeToString().replace("#EXT-X-ENDLIST\n", "").toByteArray()
        val urls = lines(open(server, "/l.m3u8")).filter { it.startsWith("http") }
        URI(urls[0]).toURL().readBytes()
        StreamProxy.playerIs(paused = true, lengthMs = 0)
        Thread.sleep(1_500)
        assertEquals(9, server.asked.count { it.path.endsWith(".ts") })
        assertEquals(emptyList(), StreamProxy.loaded(0f))
    }

    @Test
    fun patientVideosShareWithDownloads() {
        fun share(use: Use, playbacks: Int = 0, downloads: Int = 0, patient: Int = 0, isPatient: Boolean = false, isLimited: Boolean = false, isWatched: Boolean = false) =
            ConnectionBudget.share(use, playbacks, downloads, 0, isLimited, isWatched, patient, isPatient)
        assertEquals(6, share(Use.Playback, patient = 1, isPatient = true))
        assertEquals(3, share(Use.Playback, patient = 1, downloads = 1, isPatient = true))
        assertEquals(3, share(Use.Download, patient = 1, downloads = 1))
        assertEquals(1, share(Use.Download, patient = 1, downloads = 1, isWatched = true))
        assertEquals(0, share(Use.Playback, patient = 1, downloads = 1, isPatient = true, isLimited = true))
        assertEquals(1, share(Use.Download, patient = 1, downloads = 1, isLimited = true))
        assertEquals(1, share(Use.Playback, patient = 1, isPatient = true, isLimited = true))
    }

    @Test
    fun playlistsTellWhatSegmentsNeed() {
        val base = "https://a.example/x/l.m3u8"
        val list = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXT-X-MAP:URI=\"/i.mp4\"\n#EXTINF:4.5,\n1.ts\n#EXTINF:3,x\n2.ts\n"
        assertEquals(setOf("https://a.example/x/k", "https://a.example/i.mp4"), HlsPlaylist.extras(base, list))
        assertEquals(listOf(4.5, 3.0), HlsPlaylist.seconds(list))
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=8,BANDWIDTH=800\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1600,CODECS=\"a,b\"\nhigh.m3u8\n"
        assertEquals(mapOf("https://a.example/x/low.m3u8" to 100.0, "https://a.example/x/high.m3u8" to 200.0), HlsPlaylist.speeds(base, master))
        assertFalse(HlsPlaylist.isLive("$list#EXT-X-ENDLIST"))
    }
}
