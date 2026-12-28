package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.ContentRange
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.connections
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * A localhost-only HTTP proxy that attaches the headers an extension asks for (referer, cookies, origin...)
 * to every request of a stream. VLC and external players cannot send arbitrary headers, so streams are
 * played through this instead. HLS playlists are rewritten so segments and keys also go through the proxy.
 *
 * What is watched is also loaded ahead over several connections here, see [FileAhead] and [HlsAhead].
 */
object StreamProxy {
    private class Session(
        val url: String,
        val headers: Map<String, String>,
        /** If more is loaded than the player asked for */
        val loadsAhead: Boolean,
        /** If the player can do without this proxy, and is sent to the host itself when something goes wrong here */
        val isOptional: Boolean,
    ) {
        val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
        val files: MutableSet<Pair<String, FileAhead>> = ConcurrentHashMap.newKeySet()
        private var hls: HlsAhead? = null

        /** Counts how often the player moved on, what was started before that ends */
        @Volatile
        var round = 0

        @Synchronized
        fun hls(target: String): HlsAhead = hls ?: HlsAhead(
            headers, connections.transfer(target, Use.Playback), StreamClients.separate(Use.Playback), connections,
        ).also { hls = it }

        @Synchronized
        fun hlsOrNull() = hls

        fun end() {
            round++
            synchronized(this) { hls.also { hls = null } }?.close()
            files.forEach { it.second.close() }
            files.clear()
            calls.forEach { it.cancel() }
        }
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/stream") { exchange ->
                try {
                    handle(exchange)
                } catch (t: Throwable) {
                    // The player hangs up whenever it seeks
                    if (t !is IOException) logError(t)
                    runCatching { exchange.sendResponseHeaders(502, -1) }
                } finally {
                    exchange.close()
                }
            }
            executor = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "StreamProxy").apply { isDaemon = true }
            }
            start()
        }
    }

    private val port: Int get() = server.address.port

    /**
     * @return a localhost url that serves [url] with [headers] applied. [referer] is folded into the headers. With [ahead]
     * it is loaded ahead of the player. [isOptional] if the player could open [url] itself.
     */
    fun proxy(url: String, headers: Map<String, String>, referer: String?, ahead: Boolean = false, isOptional: Boolean = false): String {
        val session = UUID.randomUUID().toString()
        sessions[session] = Session(url, HlsPlaylist.requestHeaders(headers, referer), ahead, isOptional)
        return urlFor(session, url)
    }

    /**
     * What the player opens for a link: this proxy where the host wants [headers], the link is loaded [ahead], or it
     * [isNeeded] for another reason, else the link itself. Without [canProxy] only when there is no other way.
     */
    fun urlFor(url: String, headers: Map<String, String>, referer: String, canProxy: Boolean, ahead: Boolean, isNeeded: Boolean): String {
        val settings = AppData.settings.value
        val mustProxy = headers.isNotEmpty() || referer.isNotBlank() || isNeeded
        val loadsAhead = canProxy && ahead && settings.severalConnections && url.startsWith("http", ignoreCase = true)
        // The player itself would not look if a VPN is on
        val isGuarded = canProxy && settings.vpnOnly && url.startsWith("http", ignoreCase = true)
        if (!mustProxy && !loadsAhead && !isGuarded) return url
        return proxy(url, headers, referer, loadsAhead, isOptional = !mustProxy && !isGuarded)
    }

    /**
     * The player closed or opens something else: hangs up on everything that was loaded for it. The urls it was given go
     * on working, coming back from a TV it may read on.
     */
    fun endPlayback() = sessions.values.filter { it.loadsAhead }.forEach { it.end() }

    private fun urlFor(session: String, target: String): String =
        "http://127.0.0.1:$port/stream?s=$session&u=${URLEncoder.encode(target, Charsets.UTF_8)}"

    private fun query(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery.orEmpty().split('&').mapNotNull { part ->
            val index = part.indexOf('=')
            if (index == -1) null
            else part.substring(0, index) to URLDecoder.decode(part.substring(index + 1), Charsets.UTF_8)
        }.toMap()

    private fun handle(exchange: HttpExchange) {
        val params = query(exchange)
        val session = params["s"] ?: return exchange.sendResponseHeaders(400, -1)
        val target = params["u"] ?: return exchange.sendResponseHeaders(400, -1)
        val asked = sessions[session] ?: return exchange.sendResponseHeaders(404, -1)
        val range = exchange.requestHeaders.getFirst("Range")
        val round = asked.round
        // The player waits meanwhile instead of giving up on the link
        if (!VpnGuard.waitUntilAllowed(Use.Playback) { asked.round != round }) return exchange.sendResponseHeaders(503, -1)

        val ahead = if (asked.loadsAhead) asked.hlsOrNull() else null
        // The rest of a segment is only asked for after a connection broke
        val isWhole = range == null || range.trim() == "bytes=0-"
        val piece = if (isWhole) ahead?.take(target) else null
        if (ahead != null && piece != null && ahead.await(piece)) {
            piece.contentType?.let { exchange.responseHeaders.add("Content-Type", it) }
            exchange.sendResponseHeaders(200, if (piece.length > 0) piece.length else 0)
            exchange.responseBody.use { ahead.copyTo(piece, it) }
            return
        }
        // A playlist lists it, so it is a segment and no video of its own
        if (ahead != null && ahead.lists(target)) {
            val call = StreamClients.usual(Use.Playback).newCall(request(asked, target, range))
            return ahead.asked(call::cancel) { came -> answer(exchange, session, asked, target, call, came) }
        }
        val call = StreamClients.usual(Use.Playback).newCall(request(asked, target, range))
        connections.brief(target) { answer(exchange, session, asked, target, call, null) }
    }

    private fun request(session: Session, target: String, range: String?) = Request.Builder().url(target).apply {
        session.headers.forEach { (key, value) -> header(key, value) }
        range?.let { header("Range", it) }
    }.build()

    /** Asks the host, once more after a moment if the app's own connections were too many for it */
    private fun ask(session: Session, call: Call): Pair<Call, Response> {
        val round = session.round
        var next = call
        for (attempt in 0..1) {
            session.calls += next
            val response = next.execute()
            val waitMs = ConnectionBudget.retryAfterMs(response) ?: 1_000L
            if (attempt > 0 || !session.loadsAhead || !ConnectionBudget.isBusy(response.code) || waitMs > LONGEST_WAIT_MS) return next to response
            response.close()
            session.calls -= next
            connections.transfer(response.request.url.toString(), Use.Playback).use { it.refused("HTTP ${response.code}", waitMs) }
            Thread.sleep(waitMs)
            if (session.round != round) throw IOException("The player moved on")
            next = next.clone()
        }
        error("Never here")
    }

    private fun answer(exchange: HttpExchange, id: String, session: Session, target: String, asked: Call, came: ((Int) -> Unit)?) {
        // Without the proxy the player may still get through: it checks certificates in its own way and has another name
        fun sendToHost() {
            exchange.responseHeaders.add("Location", target)
            exchange.sendResponseHeaders(302, -1)
        }
        val mayLeave = session.isOptional && target == session.url
        val (call, answer) = try {
            ask(session, asked)
        } catch (e: IOException) {
            session.calls -= asked
            if (mayLeave && !asked.isCanceled()) return sendToHost()
            throw e
        }
        try {
            answer.use { response ->
                if (mayLeave && !response.isSuccessful && response.code != 416) return sendToHost()
                val body = response.body
                val contentType = response.header("Content-Type")
                val finalUrl = response.request.url.toString()

                // Some hosts serve playlists as octet-stream, so also sniff the first bytes
                val peek = runCatching { response.peekBody(7).string() }.getOrDefault("")
                if (HlsPlaylist.isPlaylist(finalUrl, contentType) || peek.startsWith("#EXTM3U")) {
                    val text = body.string()
                    if (session.loadsAhead && response.isSuccessful) loadAhead(session, target, finalUrl, text)
                    val rewritten = HlsPlaylist.rewrite(finalUrl, text) { urlFor(id, it) }.toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    exchange.sendResponseHeaders(response.code, rewritten.size.toLong())
                    exchange.responseBody.use { it.write(rewritten) }
                    return
                }

                listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Disposition").forEach { name ->
                    response.header(name)?.let { exchange.responseHeaders.add(name, it) }
                }
                val length = body.contentLength()
                val file = if (session.loadsAhead && came == null) fileAhead(session, target, call, response, length) else null
                exchange.sendResponseHeaders(response.code, if (length > 0) length else 0)
                if (file == null) return exchange.responseBody.use { copy(session, response, it, came) }
                val entry = target to file
                try {
                    exchange.responseBody.use(file::copyTo)
                } finally {
                    session.files -= entry
                    file.close()
                }
            }
        } finally {
            session.calls -= call
        }
    }

    private fun loadAhead(session: Session, target: String, finalUrl: String, playlist: String) {
        val variants = HlsPlaylist.variants(finalUrl, playlist)
        val segments = HlsPlaylist.segments(finalUrl, playlist)
        if (variants.isEmpty() && segments == null && session.hlsOrNull() == null) return
        val hls = session.hls(segments?.firstOrNull() ?: target)
        if (variants.isNotEmpty()) hls.offers(variants) else hls.lists(target, segments)
    }

    /** What loads the rest of a video file, null if it is short or the host does not say its size */
    private fun fileAhead(session: Session, target: String, call: Call, response: Response, length: Long): FileAhead? {
        val range = ContentRange.of(response)
        val from = if (response.code == 206) range?.from ?: return null else 0L
        val size = if (response.code == 206) range?.size ?: return null else length
        if (response.code != 206 && response.code != 200 || length < FileAhead.LEAST_BYTES || size - from != length) return null
        val round = session.round
        val earlier = session.files.filter { it.first == target }
        earlier.forEach { it.second.demote() }
        val file = FileAhead(
            call, response, from, size, connections.transfer(response.request.url.toString(), Use.Playback),
            StreamClients.usual(Use.Playback), StreamClients.separate(Use.Playback), connections,
        ) { session.round != round }
        session.files += target to file
        return file
    }

    private fun copy(session: Session, response: Response, out: java.io.OutputStream, came: ((Int) -> Unit)?) {
        val buffer = ByteArray(64 * 1024)
        response.body.byteStream().use { input ->
            while (true) {
                VpnGuard.require(Use.Playback)
                val before = System.nanoTime()
                val count = input.read(buffer)
                if (count == -1) break
                if (session.loadsAhead) {
                    connections.watching()
                    if (System.nanoTime() - before > 150_000_000) connections.starving()
                }
                came?.invoke(count)
                out.write(buffer, 0, count)
            }
        }
    }

    private const val LONGEST_WAIT_MS = 10_000L
}
