package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.lagradost.cloudstream4.desktop.player.LinkChecker
import com.lagradost.cloudstream4.desktop.player.LinkHealth
import com.lagradost.cloudstream4.desktop.player.LinkProbes
import com.lagradost.cloudstream4.desktop.player.LinkStatus
import com.lagradost.cloudstream4.desktop.player.mp4DurationMs
import com.lagradost.cloudstream4.desktop.ui.PlayerState
import com.lagradost.cloudstream4.desktop.ui.PlayerViewModel
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun box(type: String, content: ByteArray): ByteArray = ByteArrayOutputStream().also {
    DataOutputStream(it).run {
        writeInt(content.size + 8)
        writeBytes(type)
        write(content)
    }
}.toByteArray()

private fun mp4(seconds: Int, fragmented: Boolean = false): ByteArray {
    val header = ByteArrayOutputStream().also {
        DataOutputStream(it).run {
            writeInt(0); writeInt(0); writeInt(0)
            writeInt(1000); writeInt(seconds * 1000)
            write(ByteArray(80))
        }
    }.toByteArray()
    val extra = if (fragmented) box("mvex", ByteArray(8)) else ByteArray(0)
    return box("ftyp", ByteArray(16)) + box("moov", box("mvhd", header) + extra) + box("mdat", ByteArray(200_000))
}

private fun mediaPlaylist(segments: Int, end: Boolean = true) = buildString {
    append("#EXTM3U\n#EXT-X-TARGETDURATION:5\n")
    repeat(segments) { append("#EXTINF:5.0,\nsegment$it.ts\n") }
    if (end) append("#EXT-X-ENDLIST\n")
}

/** A web server on this computer that counts what it is asked */
private class TestServer : AutoCloseable {
    val requests = ConcurrentHashMap<String, AtomicInteger>()
    val headers = ConcurrentHashMap<String, Map<String, List<String>>>()
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = threads
        start()
    }

    fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

    fun on(path: String, answer: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            requests.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            headers[path] = exchange.requestHeaders.toMap()
            runCatching { answer(exchange) }
            exchange.close()
        }
    }

    fun serve(path: String, body: ByteArray, code: Int = 200, type: String = "video/mp4") = on(path) { exchange ->
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(code, body.size.toLong())
        exchange.responseBody.write(body)
    }

    fun count(path: String) = requests[path]?.get() ?: 0

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }
}

class LinkCheckerTest {
    private val server = TestServer()
    private val checker = LinkChecker(OkHttpClient(), timeoutMs = 1_500)

    @AfterTest
    fun stop() = server.close()

    private fun check(path: String, headers: Map<String, String> = emptyMap(), playlist: Boolean = false): LinkHealth =
        runBlocking { withTimeout(10_000) { checker.check(server.url(path), headers, playlist) } }

    @Test
    fun video() {
        server.serve("/video", mp4(5400))
        val health = check("/video", mapOf("Referer" to "https://example.com/", "X-Token" to "abc"))
        assertEquals(LinkStatus.Works, health.status)
        assertEquals(5_400_000L, health.durationMs)
        assertEquals("bytes=0-65535", server.headers["/video"]!!["Range"]!!.single())
        assertEquals("abc", server.headers["/video"]!!["X-token"]!!.single())
        assertEquals("https://example.com/", server.headers["/video"]!!["Referer"]!!.single())
    }

    @Test
    fun placeholderClip() {
        server.serve("/removed", mp4(15))
        assertEquals(15_000L, check("/removed").durationMs)
    }

    @Test
    fun refused() {
        server.serve("/403", ByteArray(0), code = 403)
        server.serve("/500", "oops".toByteArray(), code = 500)
        assertEquals(LinkStatus.Dead, check("/403").status)
        assertEquals(LinkStatus.Dead, check("/500").status)
    }

    @Test
    fun tooManyRequestsSaysNothingAboutTheLink() {
        server.serve("/429", ByteArray(0), code = 429)
        val health = check("/429")
        assertEquals(LinkStatus.Unknown, health.status)
        assertTrue(health.hostIsBusy)
    }

    @Test
    fun nothingListens() {
        val address = server.url("/gone")
        server.close()
        assertEquals(LinkStatus.Dead, runBlocking { checker.check(address, emptyMap()) }.status)
    }

    @Test
    fun webPage() {
        server.serve("/page", "\n<!DOCTYPE html><html><body>Removed</body></html>".toByteArray(), type = "text/html")
        assertEquals(LinkStatus.Dead, check("/page").status)
        // Some hosts call their videos pages
        server.serve("/mislabelled", mp4(5400), type = "text/html")
        assertEquals(LinkStatus.Works, check("/mislabelled").status)
    }

    @Test
    fun hanging() {
        server.on("/hang") { Thread.sleep(20_000) }
        val startedAt = System.currentTimeMillis()
        assertEquals(LinkStatus.Unknown, check("/hang").status)
        assertTrue(System.currentTimeMillis() - startedAt < 5_000)
    }

    @Test
    fun endlessBodyIsNotDownloaded() {
        val sent = AtomicLong()
        val hungUp = java.util.concurrent.CountDownLatch(1)
        server.on("/endless") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val block = ByteArray(16 * 1024) { 1 }
            try {
                while (true) {
                    exchange.responseBody.write(block)
                    sent.addAndGet(block.size.toLong())
                }
            } catch (e: java.io.IOException) {
                hungUp.countDown()
            }
        }
        assertEquals(LinkStatus.Works, check("/endless").status)
        assertTrue(hungUp.await(5, java.util.concurrent.TimeUnit.SECONDS), "still sending")
        // What fits in the network buffers on top of what is read
        assertTrue(sent.get() < 20L * 1024 * 1024, "sent ${sent.get()}")
    }

    @Test
    fun aSlowVideoIsJudgedByWhatCame() {
        server.on("/slow") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(mp4(5400).copyOf(1_000))
            exchange.responseBody.flush()
            Thread.sleep(20_000)
        }
        assertEquals(LinkStatus.Works, check("/slow").status)
    }

    @Test
    fun hlsMediaPlaylist() {
        server.serve("/short.m3u8", mediaPlaylist(3).toByteArray(), type = "application/vnd.apple.mpegurl")
        val health = check("/short.m3u8", playlist = true)
        assertEquals(LinkStatus.Works, health.status)
        assertEquals(15_000L, health.durationMs)
        assertFalse(health.live)
        assertNull(server.headers["/short.m3u8"]!!["Range"])
        // Longer than the first bytes of a video would be
        server.serve("/long.m3u8", mediaPlaylist(10_000).toByteArray())
        assertEquals(50_000_000L, check("/long.m3u8", playlist = true).durationMs)
    }

    @Test
    fun hlsLive() {
        server.serve("/live.m3u8", mediaPlaylist(3, end = false).toByteArray())
        val health = check("/live.m3u8", playlist = true)
        assertTrue(health.live)
        assertNull(health.durationMs)
    }

    @Test
    fun hlsMaster() {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n%s\n#EXT-X-STREAM-INF:BANDWIDTH=2\nother.m3u8\n"
        server.serve("/hls/master.m3u8", master.format("low/index.m3u8?t=1").toByteArray())
        server.serve("/hls/low/index.m3u8", mediaPlaylist(720).toByteArray())
        assertEquals(LinkHealth(LinkStatus.Works, 3_600_000L, reason = "playlist"), check("/hls/master.m3u8", playlist = true))
        server.serve("/broken.m3u8", master.format("/nothing.m3u8").toByteArray())
        assertEquals(LinkStatus.Dead, check("/broken.m3u8", playlist = true).status)
        assertEquals(0, server.count("/hls/other.m3u8"))
    }

    @Test
    fun mp4Lengths() {
        assertEquals(15_000L, mp4DurationMs(mp4(15).copyOf(1_000)))
        assertNull(mp4DurationMs(mp4(15, fragmented = true)))
        assertNull(mp4DurationMs(mp4(15).copyOf(60)))
        assertNull(mp4DurationMs(ByteArray(1_000) { 0x47 }))
        assertNull(HlsPlaylist.durationMs(mediaPlaylist(3, end = false)))
    }
}

class LinkProbesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun stop() = scope.cancel()

    private fun link(url: String): ExtractorLink = runBlocking { newExtractorLink("Test", "Test", url, ExtractorLinkType.VIDEO) }

    /** Checks [links] to the end and returns how often each was checked, and how many at once overall and per host */
    private fun run(links: List<ExtractorLink>, result: LinkHealth): Triple<List<String>, Int, Int> = runBlocking {
        val checked = CopyOnWriteArrayList<String>()
        val results = AtomicInteger()
        val now = ConcurrentHashMap<String, AtomicInteger>()
        val most = AtomicInteger()
        val mostPerHost = AtomicInteger()
        lateinit var probes: LinkProbes
        probes = LinkProbes(scope, check = {
            checked += it.url
            val host = it.url.substringAfter("://").substringBefore('/')
            val here = now.getOrPut(host) { AtomicInteger() }
            mostPerHost.accumulateAndGet(here.incrementAndGet(), ::maxOf)
            most.accumulateAndGet(now.values.sumOf { count -> count.get() }, ::maxOf)
            delay(30)
            here.decrementAndGet()
            result
        }, onResult = { _, _ ->
            results.incrementAndGet()
            probes.start(links)
        })
        probes.start(links)
        withTimeout(10_000) { while (results.get() < links.size) delay(10) }
        Triple(checked.toList(), most.get(), mostPerHost.get())
    }

    @Test
    fun eachOnceAndAFewAtATime() {
        val links = (0 until 30).map { link("https://host${it % 10}.example/$it") }
        val (checked, most, mostPerHost) = run(links, LinkHealth(LinkStatus.Works))
        assertEquals(links.map { it.url }.toSet(), checked.toSet())
        assertEquals(30, checked.size)
        assertTrue(most <= 5, "$most at once")
        assertTrue(mostPerHost <= 2, "$mostPerHost per host")
    }

    @Test
    fun aBusyHostIsLeftAlone() {
        val links = (0 until 20).map { link("https://busy.example/$it") }
        val (checked, _, _) = run(links, LinkHealth(LinkStatus.Unknown, hostIsBusy = true))
        assertTrue(checked.size <= 3, "${checked.size} checked")
    }

    @Test
    fun aLinkThatPlaysIsNotChecked() = runBlocking {
        val results = CopyOnWriteArrayList<String>()
        val links = listOf(link("https://a.example/1"), link("https://b.example/2"))
        val probes = LinkProbes(scope, check = { delay(200); LinkHealth(LinkStatus.Works) }, onResult = { l, _ -> results += l.url })
        probes.playing(links[0].url)
        probes.start(links)
        // Its check already runs, playing stops it
        probes.playing(links[1].url)
        probes.start(links)
        delay(500)
        assertTrue(results.isEmpty())
    }
}

/** The view model with an extension whose links are on this computer */
class LinkSelectionTest {
    private val server = TestServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val apiName = "LinkSelectionTest"
    private var api: MainAPI? = null

    private class TestApi(override var name: String, val links: List<ExtractorLink>) : MainAPI() {
        override var mainUrl = "https://example.com"
        override suspend fun loadLinks(
            data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            links.forEach(callback)
            return true
        }
    }

    init {
        // Never the library of whoever runs the tests
        System.setProperty("user.home", home.path)
        assumeTrue("AppData was loaded from the real home folder", AppDirs.dataDir.path.startsWith(home.path))
    }

    @AfterTest
    fun stop() {
        scope.cancel()
        server.close()
        api?.let(APIHolder::removePluginMapping)
        AppData.updateSettings { it.copy(maxQuality = 0) }
    }

    private fun link(path: String, quality: Int) = runBlocking {
        newExtractorLink("Source $path", path, server.url(path), ExtractorLinkType.VIDEO) { this.quality = quality }
    }

    private fun open(vararg links: ExtractorLink, data: String): PlayerViewModel {
        api = TestApi(apiName, links.toList()).also(APIHolder::addPluginMapping)
        return PlayerViewModel(scope, apiName, data, "https://example.com/$data", ExpectedLength(TvType.Movie)).also { it.loadLinksOnce() }
    }

    private fun PlayerViewModel.await(condition: (PlayerState) -> Boolean): PlayerState =
        runBlocking { withTimeout(15_000) { state.first(condition) } }

    @Test
    fun skipsDeadLinksAndPlaceholders() {
        server.serve("/dead", ByteArray(0), code = 403)
        server.serve("/removed", mp4(15))
        server.serve("/good", mp4(5400))
        server.serve("/backup", mp4(5400))
        val good = link("/good", 1080)
        val backup = link("/backup", 720)
        val viewModel = open(link("/dead", 1080), link("/removed", 1080), good, backup, data = "skips")
        assertEquals(good.url, viewModel.await { it.selectedLink != null }.selectedLink?.url)
        assertFalse(viewModel.isTooShort(good, 5_400_000))
        assertTrue(viewModel.isTooShort(good, 15_000))

        assertTrue(viewModel.nextLink())
        assertEquals(backup.url, viewModel.await { it.selectedLink != null }.selectedLink?.url)
        // Nothing else works, the dead one gets its try, then the placeholder plays rather than an error
        assertTrue(viewModel.nextLink())
        assertEquals("/dead", viewModel.await { it.selectedLink != null }.selectedLink?.name)
        assertTrue(viewModel.nextLink())
        val last = viewModel.await { it.selectedLink?.name == "/removed" }
        assertTrue(last.selectedLink!!.url in last.trusted)
        assertNull(last.error)
        assertFalse(viewModel.nextLink())
        assertTrue(viewModel.state.value.error != null)
        listOf("/dead", "/removed", "/good", "/backup").forEach { assertTrue(server.count(it) <= 1, it) }
    }

    @Test
    fun theOnlyVideoPlaysHoweverShort() {
        server.serve("/only", mp4(40).copyOf(60))
        val viewModel = open(link("/only", 1080), data = "only")
        val link = viewModel.await { it.selectedLink != null }.selectedLink!!
        assertFalse(link.url in viewModel.state.value.trusted)
        // Its length was only known once it played
        assertFalse(viewModel.nextLink(placeholderMs = 40_000))
        assertEquals(link, viewModel.state.value.selectedLink)
        assertTrue(link.url in viewModel.state.value.trusted)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun aHangingLinkDoesNotHoldUpAWorkingOne() {
        server.on("/hang") { Thread.sleep(20_000) }
        server.serve("/good", mp4(5400))
        val viewModel = open(link("/hang", 1080), link("/good", 720), data = "hang")
        val startedAt = System.currentTimeMillis()
        assertEquals("/good", viewModel.await { it.selectedLink != null }.selectedLink?.name)
        assertTrue(System.currentTimeMillis() - startedAt < 4_500)
    }

    @Test
    fun respectsTheQualityLimitAndTheUsersPick() {
        AppData.updateSettings { it.copy(maxQuality = 1080) }
        server.serve("/4k", mp4(5400))
        server.serve("/hd", mp4(5400))
        val large = link("/4k", 2160)
        val viewModel = open(large, link("/hd", 1080), data = "limit")
        assertEquals("/hd", viewModel.await { it.selectedLink != null }.selectedLink?.name)
        viewModel.selectLink(large)
        assertEquals(large, viewModel.state.value.selectedLink)
        assertTrue(large.url in viewModel.state.value.trusted)
    }

    private companion object {
        val home = Files.createTempDirectory("cloudstream-test").toFile().apply { deleteOnExit() }
    }
}
