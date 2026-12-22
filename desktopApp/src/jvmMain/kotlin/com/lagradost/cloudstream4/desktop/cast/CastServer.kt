package com.lagradost.cloudstream4.desktop.cast

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gives a TV what is being cast. Unlike StreamProxy it listens on the network, so it is a lot stricter: it only runs
 * while casting, only for private addresses, and only knows the items added to it, each under a random name behind a
 * random token. A request never says what to fetch, only which of these items it wants.
 */
class CastServer(
    address: InetAddress,
    private val client: OkHttpClient = app.baseClient.newBuilder().followRedirects(true).readTimeout(60, TimeUnit.SECONDS).build(),
    /** Who may ask, private addresses only. The tests replace it. */
    private val allows: (InetAddress) -> Boolean = { it.isPrivate },
) {
    private sealed interface Item
    private class Remote(val url: String, val headers: Map<String, String>) : Item
    private class Local(val file: File) : Item
    private class Text(val bytes: ByteArray, val contentType: String) : Item

    private val random = SecureRandom()
    private fun randomName(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private val token = randomName(24)
    private val items = ConcurrentHashMap<String, Item>()
    /** The name each url of the current playlists got, live ones list the same segments again and again */
    private val names = ConcurrentHashMap<String, String>()

    private val requests = AtomicInteger()

    /** Requests served, still 0 after a failed load when the TV cannot reach this computer */
    val requestCount: Int get() = requests.get()

    private val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable, "CastServer").apply { isDaemon = true } }
    private val server: HttpServer = HttpServer.create(InetSocketAddress(address, 0), 0).apply {
        createContext("/") { exchange ->
            try {
                handle(exchange)
            } catch (_: IOException) {
                // The TV closes connections whenever it seeks, and sites fail: nothing to say to it if the answer already started
                runCatching { exchange.sendResponseHeaders(502, -1) }
            } catch (t: Throwable) {
                logError(t)
                runCatching { exchange.sendResponseHeaders(500, -1) }
            } finally {
                exchange.close()
            }
        }
        executor = this@CastServer.executor
        start()
    }

    private val root = "http://${address.hostAddress.substringBefore('%')}:${server.address.port}/$token/"

    fun close() {
        items.clear()
        names.clear()
        server.stop(0)
        executor.shutdownNow()
    }

    /** Forgets everything added so far, for the next video */
    fun clear() {
        items.clear()
        names.clear()
        requests.set(0)
    }

    private fun add(item: Item, extension: String): String {
        val name = randomName(12) + if (extension.isEmpty()) "" else ".$extension"
        items[name] = item
        return root + name
    }

    /** Some TVs tell the kind of an HLS segment from the end of its url */
    private fun extensionOf(path: String): String =
        path.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase().takeIf { it.length in 1..5 && it.all { c -> c in 'a'..'z' || c in '0'..'9' } }.orEmpty()

    /** The url the TV can read [url] at, fetched with [headers]. Local files are given as file: urls. */
    fun addUrl(url: String, headers: Map<String, String> = emptyMap()): String =
        if (url.startsWith("file:")) add(Local(File(java.net.URI(url))), extensionOf(url)) else add(Remote(url, headers), extensionOf(url))

    fun addText(text: String, contentType: String, extension: String): String = add(Text(text.toByteArray(), contentType), extension)

    fun remove(url: String) {
        items.remove(url.substringAfterLast('/'))
    }

    private fun handle(exchange: HttpExchange) {
        fun refuse(code: Int) = exchange.sendResponseHeaders(code, -1)
        if (!allows(exchange.remoteAddress.address)) return refuse(403)
        val path = exchange.requestURI.rawPath.orEmpty().removePrefix("/").split('/')
        if (path.size != 2 || !MessageDigest.isEqual(path[0].toByteArray(), token.toByteArray())) return refuse(404)
        val item = items[path[1]] ?: return refuse(404)

        // The player on the TV is a web page of another site, which may only read answers that allow it
        exchange.responseHeaders.apply {
            add("Access-Control-Allow-Origin", "*")
            add("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            add("Access-Control-Allow-Headers", "Content-Type, Accept-Encoding, Range")
            add("Access-Control-Expose-Headers", "Content-Type, Content-Length, Content-Range, Accept-Ranges")
        }
        when (exchange.requestMethod) {
            "OPTIONS" -> return refuse(204)
            "GET", "HEAD" -> Unit
            else -> return refuse(405)
        }
        requests.incrementAndGet()
        when (item) {
            is Text -> answer(exchange, 200, item.contentType, item.bytes.size.toLong()) { it.write(item.bytes) }
            is Local -> serveFile(exchange, item.file)
            is Remote -> serveRemote(exchange, item)
        }
    }

    /** [length] is -1 when not known */
    private fun answer(exchange: HttpExchange, code: Int, contentType: String?, length: Long, write: (OutputStream) -> Unit) {
        contentType?.let { exchange.responseHeaders.set("Content-Type", it) }
        if (exchange.requestMethod == "HEAD" || length == 0L) {
            if (length >= 0) exchange.responseHeaders.set("Content-Length", length.toString())
            exchange.sendResponseHeaders(code, -1)
        } else {
            exchange.sendResponseHeaders(code, if (length > 0) length else 0)
            exchange.responseBody.use(write)
        }
    }

    private fun serveFile(exchange: HttpExchange, file: File) {
        val size = file.length()
        if (!file.isFile) return exchange.sendResponseHeaders(404, -1)
        exchange.responseHeaders.set("Accept-Ranges", "bytes")
        val asked = exchange.requestHeaders.getFirst("Range")
        val range = asked?.let { byteRange(it, size) }
        if (asked != null && range == null) {
            exchange.responseHeaders.set("Content-Range", "bytes */$size")
            return exchange.sendResponseHeaders(416, -1)
        }
        val (first, last) = range ?: (0L to size - 1)
        if (range != null) exchange.responseHeaders.set("Content-Range", "bytes $first-$last/$size")
        answer(exchange, if (range != null) 206 else 200, contentTypeOf(file.name), last - first + 1) { out ->
            file.inputStream().use { input ->
                input.channel.position(first)
                copy(input, out, last - first + 1)
            }
        }
    }

    private fun serveRemote(exchange: HttpExchange, item: Remote) {
        val request = Request.Builder().url(item.url).apply {
            item.headers.forEach { (key, value) ->
                // The client compresses and decompresses by itself, and the range is the TV's
                if (!key.equals("Accept-Encoding", true) && !key.equals("Range", true)) header(key, value)
            }
            exchange.requestHeaders.getFirst("Range")?.let { header("Range", it) }
        }.build()
        client.newCall(request).execute().use { response ->
            val contentType = response.header("Content-Type")
            val finalUrl = response.request.url.toString()
            // Some hosts serve playlists as octet-stream, so also sniff the first bytes
            val peek = runCatching { response.peekBody(7).string() }.getOrDefault("")
            if (response.isSuccessful && (HlsPlaylist.isPlaylist(finalUrl, contentType) || peek.startsWith("#EXTM3U"))) {
                val playlist = HlsPlaylist.rewrite(finalUrl, response.body.string()) { url -> nameFor(url, item.headers) }.toByteArray()
                return answer(exchange, 200, HLS, playlist.size.toLong()) { it.write(playlist) }
            }
            listOf("Content-Range", "Accept-Ranges").forEach { name -> response.header(name)?.let { exchange.responseHeaders.set(name, it) } }
            answer(exchange, response.code, contentType, response.body.contentLength()) { out ->
                response.body.byteStream().use { it.copyTo(out, 64 * 1024) }
            }
        }
    }

    /** What the playlist gets instead of [url]. Anything that is not on the web (a key inside the playlist) stays as it is. */
    private fun nameFor(url: String, headers: Map<String, String>): String {
        if (url.toHttpUrlOrNull() == null) return url
        return names.computeIfAbsent(url) { addUrl(it, headers) }
    }

    private fun copy(input: InputStream, out: OutputStream, count: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read == -1) break
            out.write(buffer, 0, read)
            left -= read
        }
    }

    companion object {
        const val HLS = "application/x-mpegURL"

        /** First and last byte asked by a Range header, null when the file of [size] bytes has none of them */
        fun byteRange(header: String, size: Long): Pair<Long, Long>? {
            val (from, to) = Regex("""^bytes=(\d*)-(\d*)$""").find(header.trim())?.destructured ?: return null
            val first: Long
            val last: Long
            if (from.isEmpty()) {
                // The last bytes of the file
                val count = to.toLongOrNull()?.takeIf { it > 0 } ?: return null
                first = (size - count).coerceAtLeast(0)
                last = size - 1
            } else {
                first = from.toLongOrNull() ?: return null
                last = if (to.isEmpty()) size - 1 else minOf(to.toLongOrNull() ?: return null, size - 1)
            }
            return if (first > last || first >= size) null else first to last
        }

        /** The type of a video from the end of its name, MP4 when it says nothing */
        fun contentTypeOf(name: String): String = when (name.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "m3u8" -> HLS
            "mpd" -> "application/dash+xml"
            else -> "video/mp4"
        }
    }
}
