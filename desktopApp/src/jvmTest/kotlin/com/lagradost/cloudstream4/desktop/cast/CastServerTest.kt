package com.lagradost.cloudstream4.desktop.cast

import com.sun.net.httpserver.HttpServer
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A small site to get videos from: answers by path and remembers what it was asked */
class FakeSite : AutoCloseable {
    class Page(val body: ByteArray, val contentType: String?)

    val pages = HashMap<String, Page>()
    /** Path and headers of every request */
    val asked = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
                asked += exchange.requestURI.toString() to headers
                val page = pages[exchange.requestURI.path]
                if (page == null) return@use exchange.sendResponseHeaders(404, -1)
                page.contentType?.let { exchange.responseHeaders.add("Content-Type", it) }
                val range = headers["range"]?.let { CastServer.byteRange(it, page.body.size.toLong()) }
                if (range != null) {
                    exchange.responseHeaders.add("Content-Range", "bytes ${range.first}-${range.second}/${page.body.size}")
                    val part = page.body.copyOfRange(range.first.toInt(), range.second.toInt() + 1)
                    exchange.sendResponseHeaders(206, part.size.toLong())
                    exchange.responseBody.write(part)
                } else {
                    exchange.sendResponseHeaders(200, page.body.size.toLong())
                    exchange.responseBody.write(page.body)
                }
            }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    fun add(path: String, body: String, contentType: String? = null) = pages.set(path, Page(body.toByteArray(), contentType))
    override fun close() = server.stop(0)
}

class CastServerTest {
    private val client = OkHttpClient()
    private val site = FakeSite()
    private val server = CastServer(InetAddress.getLoopbackAddress(), client)

    @AfterTest
    fun close() {
        server.close()
        site.close()
    }

    private fun get(url: String, method: String = "GET", vararg headers: Pair<String, String>): Response = client.newCall(
        Request.Builder().url(url).method(method, null).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
    ).execute()

    private val video = ByteArray(300_000) { (it * 7).toByte() }

    @Test
    fun servesARemoteVideoWithItsHeaders() {
        site.pages["/video"] = FakeSite.Page(video, "video/mp4")
        val url = server.addUrl("${site.url}/video?key=secret", mapOf("Referer" to "https://site.example/", "Cookie" to "a=b", "Accept-Encoding" to "br"))
        assertFalse("secret" in url || "video" in url)
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("video/mp4", it.header("Content-Type"))
            assertEquals("300000", it.header("Content-Length"))
            assertEquals("*", it.header("Access-Control-Allow-Origin"))
            assertContentEquals(video, it.body.bytes())
        }
        val (path, headers) = site.asked.single()
        assertEquals("/video?key=secret", path)
        assertEquals("https://site.example/", headers["referer"])
        assertEquals("a=b", headers["cookie"])
        assertNotEquals("br", headers["accept-encoding"])
    }

    @Test
    fun passesRangesOn() {
        site.pages["/video.mp4"] = FakeSite.Page(video, "video/mp4")
        get(server.addUrl("${site.url}/video.mp4"), headers = arrayOf("Range" to "bytes=1000-1999")).use {
            assertEquals(206, it.code)
            assertEquals("bytes 1000-1999/300000", it.header("Content-Range"))
            assertContentEquals(video.copyOfRange(1000, 2000), it.body.bytes())
        }
    }

    @Test
    fun servesALocalFileInParts() {
        val file = File.createTempFile("cast é", ".mkv").apply { deleteOnExit(); writeBytes(video) }
        val url = server.addUrl(file.toPath().toUri().toString())
        fun part(range: String) = get(url, headers = arrayOf("Range" to range))
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("video/x-matroska", it.header("Content-Type"))
            assertEquals("bytes", it.header("Accept-Ranges"))
            assertContentEquals(video, it.body.bytes())
        }
        part("bytes=299990-").use {
            assertEquals(206, it.code)
            assertEquals("bytes 299990-299999/300000", it.header("Content-Range"))
            assertContentEquals(video.copyOfRange(299_990, 300_000), it.body.bytes())
        }
        part("bytes=-5").use { assertContentEquals(video.copyOfRange(299_995, 300_000), it.body.bytes()) }
        part("bytes=10-10").use { assertContentEquals(video.copyOfRange(10, 11), it.body.bytes()) }
        part("bytes=299999-999999").use { assertEquals("bytes 299999-299999/300000", it.header("Content-Range")) }
        for (bad in listOf("bytes=300000-", "bytes=5-4", "bytes=-0", "bytes=-", "bytes=0-1,5-6", "nonsense")) {
            part(bad).use {
                assertEquals(416, it.code, bad)
                assertEquals("bytes */300000", it.header("Content-Range"))
            }
        }
        get(url, "HEAD").use {
            assertEquals(200, it.code)
            assertEquals("300000", it.header("Content-Length"))
        }
    }

    @Test
    fun rewritesPlaylistsWithOpaqueNames() {
        site.add("/hls/master.m3u8", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",URI=\"audio.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow/index.m3u8?token=abc\n")
        // Said to be a plain file, like some hosts do
        site.add("/hls/low/index.m3u8", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/1.key\"\n#EXTINF:4,\nseg-1.ts\n#EXTINF:4,\n${site.url}/other/seg-2.ts?x=1\n", "application/octet-stream")
        site.add("/hls/low/seg-1.ts", "one", "video/mp2t")
        site.add("/other/seg-2.ts", "two")
        site.add("/keys/1.key", "key")

        val master = get(server.addUrl("${site.url}/hls/master.m3u8", mapOf("Referer" to "https://site.example/"))).use {
            assertEquals(CastServer.HLS, it.header("Content-Type"))
            it.body.string()
        }
        fun assertHidden(playlist: String) = listOf(site.url, "token", "seg-", "keys", "%", "?").forEach { assertFalse(it in playlist, "$it in $playlist") }
        assertHidden(master)
        val variantUrl = master.lines().first { it.startsWith("http") }
        assertTrue(variantUrl.endsWith(".m3u8"))
        val variant = get(variantUrl).use { it.body.string() }
        assertHidden(variant)
        // The same names when a live playlist is read again
        assertEquals(variant, get(variantUrl).use { it.body.string() })
        val segments = variant.lines().filter { it.startsWith("http") }
        assertTrue(segments.all { it.endsWith(".ts") })
        assertEquals(listOf("one", "two"), segments.map { url -> get(url).use { it.body.string() } })
        assertEquals("key", get(Regex("URI=\"([^\"]+)\"").find(variant)!!.groupValues[1]).use { it.body.string() })
        assertTrue(site.asked.all { (_, headers) -> headers["referer"] == "https://site.example/" })
        assertTrue(site.asked.any { it.first == "/hls/low/index.m3u8?token=abc" })
    }

    @Test
    fun refusesEverythingElse() {
        site.add("/video.mp4", "video")
        val url = server.addUrl("${site.url}/video.mp4")
        val (root, token, name) = Regex("(http://[^/]+)/([^/]+)/(.+)").find(url)!!.destructured
        val target = java.net.URLEncoder.encode("${site.url}/video.mp4", "UTF-8")
        listOf(
            "$root/", "$root/$token", "$root/$token/", "$root/$token/other.mp4", "$root/${token.reversed()}/$name", "$root//$name", "$url/", "$url/$name",
            "$root/stream?s=$token&u=$target", "$root/$token/?u=$target", "$root/$token/$target", "$root/$token/..%2F..%2Fetc%2Fpasswd",
        ).forEach { bad -> get(bad).use { assertTrue(it.code in 400..404, bad) } }
        assertEquals(0, server.requestCount)
        assertEquals(emptyList(), site.asked)
        // A target in the query of a real item changes nothing
        get("$url?u=http%3A%2F%2Fother.example%2F").use { assertEquals("video", it.body.string()) }
        assertEquals("/video.mp4", site.asked.single().first)
        get(url, "DELETE").use { assertEquals(405, it.code) }
        get(url, "OPTIONS").use {
            assertEquals(204, it.code)
            assertTrue("Range" in it.header("Access-Control-Allow-Headers")!!)
        }
    }

    @Test
    fun forgetsTheLastVideoAndStops() {
        val url = server.addText("WEBVTT\n", "text/vtt; charset=utf-8", "vtt")
        get(url).use {
            assertEquals("text/vtt; charset=utf-8", it.header("Content-Type"))
            assertEquals("WEBVTT\n", it.body.string())
        }
        assertEquals(1, server.requestCount)
        server.clear()
        get(url).use { assertEquals(404, it.code) }
        server.close()
        assertFails { get(url) }
    }

    @Test
    fun onlyAnswersPrivateAddresses() {
        fun private(address: String) = InetAddress.getByName(address).isPrivate
        listOf("192.168.1.2", "10.1.2.3", "172.16.0.1", "172.31.255.1", "169.254.1.1", "127.0.0.1").forEach { assertTrue(private(it), it) }
        listOf("8.8.8.8", "172.32.0.1", "192.169.0.1", "100.64.0.1", "2001:4860:4860::8888").forEach { assertFalse(private(it), it) }
        CastServer(InetAddress.getLoopbackAddress(), client, allows = { false }).use { closed ->
            get(closed.addText("x", "text/plain", "txt")).use { assertEquals(403, it.code) }
        }
    }

    private inline fun CastServer.use(block: (CastServer) -> Unit) = try { block(this) } finally { close() }

    @Test
    fun answersWhenTheSiteFails() {
        get(server.addUrl("${site.url}/gone.mp4")).use { assertEquals(404, it.code) }
        get(server.addUrl("http://127.0.0.1:1/dead.mp4")).use { assertEquals(502, it.code) }
    }

    @Test
    fun recognisesFormats() {
        fun format(path: String, type: ExtractorLinkType = ExtractorLinkType.VIDEO) = CastProbe.format(site.url + path, emptyMap(), type, client)
        site.add("/a", "x", "video/webm")
        site.add("/b.mkv", "x", "application/octet-stream")
        site.add("/c", "#EXTM3U\n#EXTINF:4,\n1.ts\n", "text/plain")
        site.add("/d.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\ne.m3u8\n")
        site.add("/e.m3u8", "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n")
        assertEquals(CastFormat("video/webm"), format("/a"))
        assertEquals(CastFormat("video/x-matroska"), format("/b.mkv"))
        assertEquals(CastFormat(CastServer.HLS), format("/c"))
        assertEquals(CastFormat(CastServer.HLS, fragmentedMp4 = true), format("/d.m3u8", ExtractorLinkType.M3U8))
        assertEquals(CastFormat("video/mp4"), format("/missing"))
        assertFailsWith<CastUnsupportedException> { format("/a", ExtractorLinkType.DASH) }
        assertEquals(CastFormat("video/x-matroska"), CastProbe.format("file:///tmp/a%20b.mkv", emptyMap(), ExtractorLinkType.VIDEO, client))
    }
}
