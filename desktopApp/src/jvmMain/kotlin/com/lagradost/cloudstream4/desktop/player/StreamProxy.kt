package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * A localhost-only HTTP proxy that attaches the headers an extension asks for (referer, cookies, origin...)
 * to every request of a stream. VLC and external players cannot send arbitrary headers, so streams are
 * played through this instead. HLS playlists are rewritten so segments and keys also go through the proxy.
 *
 * What is watched is also loaded ahead over several connections here, see [FileAhead] and [HlsAhead]. What that brought is
 * kept in the [LoadedParts] until the player closes, seeks to it are answered from there.
 */
object StreamProxy {
    private class Session(
        val headers: Map<String, String>,
        /** If more is loaded than the player asked for */
        val loadsAhead: Boolean,
        /** If the player can do without this proxy, and is sent to the host itself when something goes wrong here */
        val isOptional: Boolean,
    ) {
        val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
        val files: MutableSet<Pair<String, FileAhead>> = ConcurrentHashMap.newKeySet()

        /** The files the player read something of, by their link */
        val loaded = ConcurrentHashMap<String, LoadedFile>()
        private var hls: HlsAhead? = null

        /** Counts how often the player moved on, what was started before that ends */
        @Volatile
        var round = 0

        @Synchronized
        fun hls(target: String): HlsAhead = hls ?: HlsAhead(
            headers, connections.transfer(target, Use.Playback), StreamClients.separate(Use.Playback), connections, playback.parts, playback.pace,
        ).also { hls = it }

        @Synchronized
        fun hlsOrNull() = hls

        fun end() {
            round++
            synchronized(this) { hls.also { hls = null } }?.close()
            files.forEach { it.second.close() }
            files.clear()
            loaded.clear()
            calls.forEach { it.cancel() }
        }

        fun look() {
            files.forEach { it.second.look() }
            hlsOrNull()?.look()
        }
    }

    /** What is open in the player: a video, and maybe sound from other links */
    private class Playback {
        private val settings = AppData.settings.value
        private val isOn = settings.loadWhilePaused
        val pace = PlayerPace(isOn)
        val parts = (runCatching { (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize }.getOrNull() ?: 0L).let { physical ->
            val heap = Runtime.getRuntime().maxMemory()
            fun memory(isAlone: Boolean) = if (isOn) AheadRules.memory(physical, heap, isAlone) else 0L
            LoadedParts(temporaryFolder.takeIf { isOn }, settings.loadedDiskGb.toLong() shl 30, memory(isAlone = false), memory(isAlone = true))
        }.also { it.onRoom = { sessions.values.forEach(Session::look) } }
    }

    private val temporaryFolder: File get() = File(AppDirs.cacheDir, "playing")
    private val playbackLock = Any()
    private var openPlayback: Playback? = null
    private val playback: Playback get() = synchronized(playbackLock) { openPlayback ?: Playback().also { openPlayback = it } }

    private val sessions = ConcurrentHashMap<String, Session>()

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/stream") { exchange ->
                var broken: Throwable? = null
                try {
                    handle(exchange)
                } catch (t: Throwable) {
                    // The player hangs up whenever it seeks
                    if (t !is IOException) logError(t)
                    broken = runCatching { exchange.sendResponseHeaders(502, -1) }.exceptionOrNull()
                } finally {
                    exchange.close()
                }
                // Only told so does the server let go of a connection that broke while it was closed, else each seek leaves one open
                broken?.let { throw IOException("The player hung up", it) }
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
        sessions[session] = Session(HlsPlaylist.requestHeaders(headers, referer), ahead, isOptional)
        return urlFor(session, url)
    }

    /**
     * What the player opens for a link: this proxy where the host wants [headers], the link is loaded [ahead], or it
     * [isNeeded] for another reason, else the link itself. Without [canProxy] only when there is no other way.
     */
    fun urlFor(url: String, headers: Map<String, String>, referer: String, canProxy: Boolean, ahead: Boolean, isNeeded: Boolean): String {
        val settings = AppData.settings.value
        val mustProxy = headers.isNotEmpty() || referer.isNotBlank() || isNeeded
        val loadsAhead = canProxy && ahead && (settings.severalConnections || settings.loadWhilePaused) && url.startsWith("http", ignoreCase = true)
        // The player itself would not look if a VPN is on
        val isGuarded = canProxy && settings.vpnOnly && url.startsWith("http", ignoreCase = true)
        if (!mustProxy && !loadsAhead && !isGuarded) return url
        return proxy(url, headers, referer, loadsAhead, isOptional = !mustProxy && !isGuarded)
    }

    /**
     * The player closed or opens something else: hangs up on everything that was loaded for it and deletes it. The urls it
     * was given go on working, coming back from a TV it may read on.
     */
    fun endPlayback() {
        sessions.values.filter { it.loadsAhead }.forEach { it.end() }
        synchronized(playbackLock) { openPlayback.also { openPlayback = null } }?.parts?.close()
    }

    /** What the user sees of the player: in a pause more is loaded. [lengthMs] is 0 while it is not known */
    fun playerIs(paused: Boolean, lengthMs: Long) {
        val pace = synchronized(playbackLock) { openPlayback }?.pace ?: return
        pace.lengthMs = lengthMs
        if (pace.isPaused == paused) return
        pace.isPaused = paused
        sessions.values.forEach(Session::look)
    }

    /** The parts of the video that are loaded, between 0 and 1 of its length, while the player is at [played] */
    fun loaded(played: Float): List<ClosedFloatingPointRange<Float>> {
        val playback = synchronized(playbackLock) { openPlayback }?.takeIf { it.pace.isOn } ?: return emptyList()
        val open = sessions.values.filter { it.loadsAhead }
        // The largest is the video, others only have sound
        open.flatMap { it.loaded.values }.maxByOrNull { it.size }?.let { file ->
            val block = FileAhead.BLOCK.toLong()
            val ranges = file.parts.ranges().map { it.first * block until minOf((it.last + 1) * block, file.size) }
            return AheadRules.onBar(ranges, file.size, file.readAt, played)
        }
        val (times, seconds) = open.mapNotNull { it.hlsOrNull()?.loadedTimes() }.maxByOrNull { it.second } ?: return emptyList()
        if (seconds <= 0 || playback.pace.lengthMs <= 0) return emptyList()
        return times.map { (it.start / seconds).toFloat().coerceIn(0f, 1f)..(it.endInclusive / seconds).toFloat().coerceIn(0f, 1f) }
    }

    /** What loading ahead has on the disk that [folder] is on. It is given up when the disk gets full */
    fun temporaryBytes(folder: File): Long {
        val bytes = onDiskBytes
        if (bytes == 0L) return 0
        return if (runCatching { Files.getFileStore(folder.toPath()) == Files.getFileStore(temporaryFolder.toPath()) }.getOrDefault(false)) bytes else 0
    }

    private val openParts: LoadedParts? get() = synchronized(playbackLock) { openPlayback }?.parts
    internal val onDiskBytes: Long get() = openParts?.onDiskBytes ?: 0
    internal val inMemoryBytes: Long get() = openParts?.inMemoryBytes ?: 0

    /** At the start of the app, for what a crash may have left */
    fun deleteLeftovers() = LoadedParts.deleteLeftovers(temporaryFolder)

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

        val from = openRange(range)
        val file = if (from != null) asked.loaded[target]?.takeIf { it.has(from) } else null
        if (file != null) return answer(exchange, asked, target, file, from!!, isPart = range != null)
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
        val extra = if (isWhole) ahead?.extra(target) else null
        if (extra != null) {
            extra.contentType?.let { exchange.responseHeaders.add("Content-Type", it) }
            exchange.sendResponseHeaders(200, extra.bytes!!.size.toLong())
            return exchange.responseBody.use { it.write(extra.bytes) }
        }
        // A playlist lists it, so it is a segment and no video of its own
        if (ahead != null && ahead.lists(target)) {
            val call = StreamClients.usual(Use.Playback).newCall(request(asked, target, range))
            return ahead.asked(call::cancel) { came -> answer(exchange, session, asked, target, call, came) }
        }
        val call = StreamClients.usual(Use.Playback).newCall(request(asked, target, range))
        connections.brief(target) { answer(exchange, session, asked, target, call, null) }
    }

    /** Where the player wants to read from up to the end, null if it is only a part */
    private fun openRange(range: String?): Long? = if (range == null) 0L else openRange.matchEntire(range.trim())?.groupValues?.get(1)?.toLongOrNull()
    private val openRange = Regex("bytes=(\\d+)-")

    /** From what is loaded of [file] already, without asking the host before something is missing */
    private fun answer(exchange: HttpExchange, session: Session, target: String, file: LoadedFile, from: Long, isPart: Boolean) {
        val ahead = follow(session, target, file, null, null, from, file.request.url.toString())
        file.contentType?.let { exchange.responseHeaders.add("Content-Type", it) }
        file.disposition?.let { exchange.responseHeaders.add("Content-Disposition", it) }
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        if (isPart) exchange.responseHeaders.add("Content-Range", "bytes $from-${file.size - 1}/${file.size}")
        give(exchange, session, target, ahead) { exchange.sendResponseHeaders(if (isPart) 206 else 200, file.size - from) }
    }

    private fun give(exchange: HttpExchange, session: Session, target: String, file: FileAhead, begin: () -> Unit) {
        val entry = target to file
        try {
            begin()
            exchange.responseBody.use(file::copyTo)
        } finally {
            session.files -= entry
            file.close()
        }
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
        val mayLeave = session.isOptional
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
                val begin = { exchange.sendResponseHeaders(response.code, if (length > 0) length else 0) }
                if (file != null) return give(exchange, session, target, file, begin)
                begin()
                val hls = if (session.loadsAhead && response.code == 200) session.hlsOrNull() else null
                val most = hls?.keeps(target)?.takeIf { length <= it } ?: 0
                val kept = if (most > 0) ByteArrayOutputStream(maxOf(length.toInt(), 1024)) else null
                exchange.responseBody.use { copy(session, response, it, came, kept, most) }
                // Without a size or an end mark it may have broken off
                val isWhole = kept != null && if (length >= 0) kept.size().toLong() == length else response.header("Transfer-Encoding").equals("chunked", ignoreCase = true)
                if (isWhole && kept.size() <= most) hls?.keep(target, kept.toByteArray(), contentType)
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
        if (variants.isNotEmpty()) hls.offers(variants, HlsPlaylist.speeds(finalUrl, playlist))
        else hls.lists(target, segments, HlsPlaylist.seconds(playlist), HlsPlaylist.isLive(playlist), HlsPlaylist.extras(finalUrl, playlist))
    }

    /** What loads the rest of a video file, null if it is short or the host does not say its size */
    private fun fileAhead(session: Session, target: String, call: Call, response: Response, length: Long): FileAhead? {
        val range = ContentRange.of(response)
        val from = if (response.code == 206) range?.from ?: return null else 0L
        val size = if (response.code == 206) range?.size ?: return null else length
        if (response.code != 206 && response.code != 200 || length < FileAhead.LEAST_BYTES || size - from != length) return null
        val known = session.loaded[target]?.takeIf { it.isSame(response, size) }?.also { it.found(response) }
        val file = known ?: LoadedFile(request(session, target, null), response, size, playback.parts.reel(((size + FileAhead.BLOCK - 1) / FileAhead.BLOCK).toInt(), FileAhead.WINDOW), playback.pace).also {
            session.loaded.put(target, it)?.parts?.close()
        }
        return follow(session, target, file, call, response, from, response.request.url.toString())
    }

    /** Loads [file] ahead of the player, which reads it from the byte [from] on and no longer anywhere else */
    private fun follow(session: Session, target: String, file: LoadedFile, call: Call?, response: Response?, from: Long, url: String): FileAhead {
        val round = session.round
        session.files.filter { it.first == target }.forEach { it.second.demote() }
        return FileAhead(
            file, call, response, from, connections.transfer(url, Use.Playback),
            StreamClients.usual(Use.Playback), StreamClients.separate(Use.Playback), connections,
        ) { session.round != round }.also { session.files += target to it }
    }

    private fun copy(session: Session, response: Response, out: java.io.OutputStream, came: ((Int) -> Unit)?, kept: ByteArrayOutputStream?, most: Int) {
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
                if (kept != null && kept.size() <= most) kept.write(buffer, 0, count)
                out.write(buffer, 0, count)
            }
        }
    }

    private const val LONGEST_WAIT_MS = 10_000L
}
