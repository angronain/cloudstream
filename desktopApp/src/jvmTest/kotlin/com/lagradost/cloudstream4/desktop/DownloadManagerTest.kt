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
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private fun box(type: String, content: ByteArray): ByteArray = ByteArrayOutputStream().also {
    DataOutputStream(it).run {
        writeInt(content.size + 8)
        writeBytes(type)
        write(content)
    }
}.toByteArray()

/** Enough of an MP4 file to tell its length */
internal fun fakeMp4(seconds: Int, size: Int, indexLast: Boolean = false): ByteArray {
    val header = ByteArrayOutputStream().also {
        DataOutputStream(it).run {
            writeInt(0); writeInt(0); writeInt(0)
            writeInt(1000); writeInt(seconds * 1000)
            write(ByteArray(80))
        }
    }.toByteArray()
    val index = box("moov", box("mvhd", header))
    val pictures = box("mdat", Random(size).nextBytes(size))
    return box("ftyp", ByteArray(16)) + if (indexLast) pictures + index else index + pictures
}

/** Real downloads from a web server on this computer */
class DownloadManagerTest {
    private val requests = CopyOnWriteArrayList<Pair<String, String?>>()
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = threads
        start()
    }
    private val folder = Files.createTempDirectory("cloudstream-downloads").toFile()
    private val show = MediaEntry("Show", "https://example.com/show", API, type = TvType.TvSeries)
    private val links = HashMap<String, List<ExtractorLink>>()
    private val loaded = CopyOnWriteArrayList<String>()
    private val api = object : MainAPI() {
        override var name = API
        override var mainUrl = "https://example.com"
        override suspend fun loadLinks(
            data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            loaded += data
            links[data].orEmpty().forEach(callback)
            return true
        }
    }

    init {
        // Never the downloads of whoever runs the tests
        System.setProperty("user.home", home.path)
        assumeTrue("AppData was loaded from the real home folder", AppDirs.dataDir.path.let { it.startsWith(home.path) || "cloudstream-test" in it || "test-home" in it })
        AppData.updateSettings { it.copy(downloadDirectory = folder.path) }
        APIHolder.addPluginMapping(api)
        DownloadManager.reconnectDelayMs = 20
        DownloadManager.freeBytes = { 500L shl 30 }
    }

    @AfterTest
    fun stop() {
        DownloadManager.pauseAll()
        DownloadManager.downloads.value.forEach { DownloadManager.delete(it.id) }
        server.stop(0)
        threads.shutdownNow()
        APIHolder.removePluginMapping(api)
        AppData.updateSettings { it.copy(downloadDirectory = "", maxQuality = 0) }
        folder.deleteRecursively()
    }

    private fun on(path: String, answer: (HttpExchange) -> Unit) = server.createContext(path) { exchange ->
        requests += path to exchange.requestHeaders.getFirst("Range")
        runCatching { answer(exchange) }
        exchange.close()
    }

    /** [dropAt] ends the connection there, [pace] waits between blocks */
    private fun HttpExchange.sendVideo(body: ByteArray, dropAt: Int? = null, pace: Long = 0) {
        val from = requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt()
        if (from != null) responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
        sendResponseHeaders(if (from != null) 206 else 200, (body.size - (from ?: 0)).toLong())
        val end = dropAt ?: body.size
        for (start in (from ?: 0) until end step 50_000) {
            responseBody.write(body, start, minOf(50_000, end - start))
            if (pace > 0) {
                responseBody.flush()
                Thread.sleep(pace)
            }
        }
    }

    private fun serve(path: String, body: ByteArray, type: String = "video/mp4") = on(path) { exchange ->
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(200, if (body.isEmpty()) -1 else body.size.toLong())
        exchange.responseBody.write(body)
    }

    private fun link(path: String, quality: Int = 1080, hls: Boolean = false) = runBlocking {
        newExtractorLink("Source $path", path, "http://127.0.0.1:${server.address.port}$path", if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
            this.quality = quality
        }
    }

    private fun episode(data: String, number: Int = 1, vararg from: ExtractorLink): Playable {
        links[data] = from.toList()
        return Playable(data, "Show · Episode $number", 1, number, runtimeMs = 24 * 60_000L)
    }

    private fun await(id: String, condition: (DownloadItem) -> Boolean): DownloadItem = runBlocking {
        withTimeout(15_000) { DownloadManager.downloads.first { list -> list.any { it.id == id && condition(it) } }.first { it.id == id } }
    }

    private fun finished(id: String) = await(id) { it.status == DownloadStatus.Completed || it.status == DownloadStatus.Failed }

    private fun asked(path: String) = requests.count { it.first == path }

    /** Everything in the download folder */
    private fun files() = folder.walk().filter { it.isFile }.map { it.name }.toList().sorted()

    @Test
    fun aFileIsDownloaded() {
        val video = fakeMp4(1440, 700_000)
        on("/video") { it.sendVideo(video) }
        DownloadManager.enqueue(show, episode("file", 1, link("/video")))
        val item = finished("file")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(video, item.file.readBytes())
        assertEquals(listOf("Episode 1.mp4"), files())
        assertEquals("Source /video", item.source?.source)
        assertEquals("", item.source?.url)
    }

    @Test
    fun aDroppedConnectionIsPickedUp() {
        val video = fakeMp4(1440, 900_000)
        on("/drops") { it.sendVideo(video, dropAt = if (asked("/drops") == 1) 400_000 else null) }
        DownloadManager.enqueue(show, episode("drops", 1, link("/drops")))
        val item = finished("drops")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(video, item.file.readBytes())
        val ranges = requests.map { it.second }
        assertEquals(2, ranges.size)
        assertTrue(ranges[1]!!.removePrefix("bytes=").removeSuffix("-").toInt() in 1..400_000, "$ranges")
    }

    @Test
    fun pausedAndResumed() {
        val video = fakeMp4(1440, 1_500_000)
        on("/slow") { it.sendVideo(video, pace = if (asked("/slow") == 1) 30 else 0) }
        DownloadManager.enqueue(show, episode("slow", 1, link("/slow")))
        await("slow") { it.downloadedBytes > 200_000 }
        DownloadManager.pause("slow")
        // Right away, while the first one may still be writing
        DownloadManager.resume("slow")
        val item = finished("slow")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(video, item.file.readBytes())
        assertTrue(requests.last().second != null)
    }

    @Test
    fun anotherFileUnderTheSameLinkStartsOver() {
        val first = fakeMp4(1440, 1_500_000)
        val second = fakeMp4(1440, 900_000)
        on("/changes") { if (asked("/changes") == 1) it.sendVideo(first, pace = 30) else it.sendVideo(second) }
        DownloadManager.enqueue(show, episode("changes", 1, link("/changes")))
        await("changes") { it.downloadedBytes > 200_000 }
        DownloadManager.pause("changes")
        DownloadManager.resume("changes")
        val item = finished("changes")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(second, item.file.readBytes())
    }

    @Test
    fun aHostThatIsGoneDoesNotMixItsFileWithTheNext() {
        val other = fakeMp4(1440, 600_000)
        on("/dies") { if (asked("/dies") == 1) it.sendVideo(fakeMp4(1440, 900_000), dropAt = 300_000) else it.sendResponseHeaders(403, -1) }
        on("/other") { it.sendVideo(other) }
        DownloadManager.enqueue(show, episode("dies", 1, link("/dies"), link("/other", 720)))
        val item = finished("dies")
        assertContentEquals(other, item.file.readBytes())
        assertEquals(listOf("Episode 1.mp4"), files())
    }

    @Test
    fun placeholdersPagesAndEmptyFilesAreNotDownloads() {
        val video = fakeMp4(1440, 300_000)
        serve("/removed", fakeMp4(15, 400_000))
        serve("/page", "<html><body>Gone</body></html>".toByteArray(), "text/html")
        serve("/empty", ByteArray(0))
        on("/real") { it.sendVideo(video) }
        val bad = arrayOf(link("/removed"), link("/page"), link("/empty"))
        DownloadManager.enqueue(show, episode("good", 1, *bad, link("/real", 480)))
        val item = finished("good")
        assertEquals(DownloadStatus.Completed, item.status, item.error)
        assertContentEquals(video, item.file.readBytes())

        DownloadManager.enqueue(show, episode("bad", 2, *bad))
        val failed = finished("bad")
        assertEquals(DownloadStatus.Failed, failed.status)
        assertFalse(failed.error.isNullOrBlank())
        assertEquals(listOf("Episode 1.mp4"), files())
    }

    private fun playlist(segments: Int) = (listOf("#EXTM3U", "#EXT-X-TARGETDURATION:10") +
        (0 until segments).flatMap { listOf("#EXTINF:10.0,", "/segment$it.ts") } + "#EXT-X-ENDLIST").joinToString("\n").toByteArray()

    private fun segment(index: Int) = Random(index).nextBytes(20_000).also { it[0] = 0x47 }

    private fun serveSegments(count: Int, pace: Long = 0) = repeat(count) { index ->
        on("/segment$index.ts") {
            Thread.sleep(pace)
            it.sendResponseHeaders(200, 20_000)
            it.responseBody.write(segment(index))
        }
    }

    @Test
    fun aStreamIsPausedAndResumedWithoutLosingOrRepeatingAnything() {
        serve("/index.m3u8", playlist(60), "application/vnd.apple.mpegurl")
        serveSegments(60, pace = 5)
        DownloadManager.enqueue(show, episode("hls", 1, link("/index.m3u8", hls = true)))
        await("hls") { it.segmentsDone >= 20 }
        DownloadManager.pause("hls")
        Thread.sleep(150)
        assertEquals(DownloadStatus.Paused, DownloadManager.forEpisode("hls")!!.status)
        // As after a crash: more was written than was counted
        val item = DownloadManager.forEpisode("hls")!!
        File(item.filePath + ".part").appendBytes(ByteArray(5_000) { 9 })
        DownloadManager.resume("hls")
        val done = finished("hls")
        assertEquals(DownloadStatus.Completed, done.status, done.error)
        assertContentEquals((0 until 60).map(::segment).reduce(ByteArray::plus), done.file.readBytes())
        assertEquals(1, asked("/segment0.ts"))
        assertEquals("ts", done.file.extension)
    }

    @Test
    fun aShortStreamIsNotEvenStarted() {
        serve("/short.m3u8", playlist(2))
        serveSegments(2)
        DownloadManager.enqueue(show, episode("short", 1, link("/short.m3u8", hls = true)))
        assertEquals(DownloadStatus.Failed, finished("short").status)
        assertEquals(0, asked("/segment0.ts"))
    }

    @Test
    fun theQualityLimitIsRespected() {
        AppData.updateSettings { it.copy(maxQuality = 720) }
        on("/4k") { it.sendVideo(fakeMp4(1440, 100_000)) }
        on("/hd") { it.sendVideo(fakeMp4(1440, 100_000)) }
        DownloadManager.enqueue(show, episode("limit", 1, link("/4k", 2160), link("/hd", 720)))
        assertEquals("/hd", finished("limit").source?.name)
        assertEquals(0, asked("/4k"))
    }

    @Test
    fun theHostThatWorkedIsTriedFirst() {
        serve("/gone", ByteArray(0))
        on("/works") { it.sendVideo(fakeMp4(1440, 100_000)) }
        val both = arrayOf(link("/gone"), link("/works"))
        DownloadManager.enqueue(show, episode("first", 1, *both))
        finished("first")
        DownloadManager.enqueue(show, episode("second", 2, *both))
        assertEquals(DownloadStatus.Completed, finished("second").status)
        assertEquals(1, asked("/gone"))
    }

    @Test
    fun aSeasonGoesTwoAtATimeInOrder() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        on("/season") {
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            it.sendVideo(fakeMp4(1440, 200_000), pace = 20)
            now.decrementAndGet()
        }
        val episodes = (1..8).map { episode("season$it", it, link("/season")) }
        assertEquals(8, DownloadManager.enqueueAll(show, episodes))
        // All that is there already
        assertEquals(0, DownloadManager.enqueueAll(show, episodes))
        await("season1") { it.status == DownloadStatus.Downloading }
        assertTrue(loaded.size <= 3, "links of $loaded were loaded at once")
        episodes.forEach { assertEquals(DownloadStatus.Completed, finished(it.data).status) }
        assertEquals(2, most.get())
        assertEquals(setOf("season1", "season2"), loaded.take(2).toSet())
        assertEquals(8, loaded.size)
        assertEquals(8, files().size)
    }

    @Test
    fun waitingOnesArePausedOrCancelledTogether() {
        on("/long") { it.sendVideo(fakeMp4(1440, 2_000_000), pace = 100) }
        DownloadManager.enqueueAll(show, (1..5).map { episode("wait$it", it, link("/long")) })
        await("wait1") { it.downloadedBytes > 0 }
        await("wait2") { it.downloadedBytes > 0 }
        DownloadManager.pauseAll()
        runBlocking { delay(400) }
        assertTrue(DownloadManager.downloads.value.all { it.status == DownloadStatus.Paused })
        assertEquals(setOf("wait1", "wait2"), loaded.toSet())
        DownloadManager.resumeAll()
        await("wait1") { it.status == DownloadStatus.Downloading }
        await("wait2") { it.status == DownloadStatus.Downloading }
        DownloadManager.cancelQueued()
        assertEquals(setOf("wait1", "wait2"), DownloadManager.downloads.value.map { it.id }.toSet())
    }

    @Test
    fun aFullDiskStopsTheQueue() {
        val gb = 1L shl 30
        DownloadManager.freeBytes = { 4 * gb }
        on("/full") { it.sendVideo(fakeMp4(1440, 2_000_000), pace = 50) }
        val episodes = (1..10).map { episode("full$it", it, link("/full")) }
        // 1 GB may be used, an episode is taken for 300 MB
        assertEquals(3, DownloadManager.enqueueAll(show, episodes))
        assertNotEquals(null, DownloadManager.notice.value)
        await("full1") { it.status == DownloadStatus.Downloading }
        DownloadManager.pauseAll()

        DownloadManager.freeBytes = { 2 * gb }
        DownloadManager.resumeAll()
        await("full1") { it.status == DownloadStatus.Paused && it.error != null }
        await("full3") { it.status == DownloadStatus.Paused && it.error != null }
        assertTrue(DownloadManager.notice.value!!.isNotBlank())
        assertEquals(3, DownloadManager.downloads.value.size)
    }

    @Test
    fun automaticDownloads() {
        serve("/nothing", ByteArray(0))
        on("/fine") { it.sendVideo(fakeMp4(1440, 100_000)) }
        val fails = episode("auto1", 1, link("/nothing"))
        val works = episode("auto2", 2, link("/fine"))
        assertEquals(2, DownloadManager.enqueueAutomatic(show, listOf(fails, works)))
        assertEquals(DownloadStatus.Failed, finished("auto1").status)
        assertTrue(finished("auto2").automatic)
        // Not again right after it failed, nor at the next start
        assertEquals(0, DownloadManager.enqueueAutomatic(show, listOf(fails, works)))
        DownloadManager.resumeAutomatic(setOf(show.url))
        assertEquals(DownloadStatus.Failed, DownloadManager.forEpisode("auto1")!!.status)
        assertEquals(1, asked("/nothing"))
        // Deleted by the user, so it does not come back by itself
        DownloadManager.delete("auto2")
        assertEquals(0, DownloadManager.enqueueAutomatic(show, listOf(works)))
        // Asked for by hand, so it is not automatic anymore
        assertEquals(1, DownloadManager.enqueueAll(show, listOf(works)))
        assertFalse(finished("auto2").automatic)
    }

    @Test
    fun theDubAndTheSubAreTwoFiles() {
        on("/same") { it.sendVideo(fakeMp4(1440, 100_000)) }
        DownloadManager.enqueue(show, episode("sub", 1, link("/same")))
        finished("sub")
        DownloadManager.enqueue(show, episode("dub", 1, link("/same")))
        finished("dub")
        assertEquals(listOf("Episode 1 (2).mp4", "Episode 1.mp4"), files())
    }

    private companion object {
        const val API = "DownloadManagerTest"
        val home = Files.createTempDirectory("cloudstream-test").toFile().apply { deleteOnExit() }
    }
}
