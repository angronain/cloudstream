package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

enum class LinkStatus {
    Works,

    /** Too slow, or an answer that says nothing about the link */
    Unknown,
    Dead,
}

data class LinkHealth(
    val status: LinkStatus,
    /** The length of the video when the first bytes tell it */
    val durationMs: Long? = null,
    val live: Boolean = false,
    /** The host wants fewer requests, its other links are better left alone */
    val hostIsBusy: Boolean = false,
    /** For the log */
    val reason: String = "",
)

/** Finds out if a link works from its first bytes, with the headers the player would send */
class LinkChecker(client: OkHttpClient, timeoutMs: Long = 5_000) {
    private val client = client.newBuilder()
        .followRedirects(true)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        // Also ends a server that keeps sending a few bytes at a time
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    suspend fun check(link: ExtractorLink): LinkHealth =
        check(link.url, StreamProxy.requestHeaders(link.headers, link.referer), link.type == ExtractorLinkType.M3U8)

    suspend fun check(url: String, headers: Map<String, String>, isPlaylist: Boolean = false): LinkHealth =
        suspendCancellableCoroutine { result ->
            val request = Check(headers)
            result.invokeOnCancellation { request.cancel() }
            Dispatchers.IO.asExecutor().execute {
                if (result.isActive) result.resume(request.run(url, isPlaylist))
            }
        }

    private inner class Check(private val headers: Map<String, String>) {
        @Volatile
        private var call: Call? = null

        @Volatile
        private var cancelled = false

        fun cancel() {
            cancelled = true
            call?.cancel()
        }

        fun run(url: String, isPlaylist: Boolean, isVariant: Boolean = false): LinkHealth = try {
            // A cut playlist has no length, so those are asked for in full
            val whole = isPlaylist || url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            val request = Request.Builder().url(url).apply {
                headers.forEach { (key, value) -> header(key, value) }
                if (!whole) header("Range", "bytes=0-${FIRST_BYTES - 1}")
            }.build()
            val next = client.newCall(request).also { call = it }
            if (cancelled) next.cancel()
            next.execute().use { response ->
                // Servers that ignore the range would go on sending the video, cancelling hangs up on them
                val answer = try {
                    read(response, whole)
                } finally {
                    next.cancel()
                }
                val variant = answer.variant
                if (variant == null || isVariant) answer.health else run(variant, isPlaylist = true, isVariant = true)
            }
        } catch (t: Throwable) {
            when (t) {
                is ConnectException, is UnknownHostException -> LinkHealth(LinkStatus.Dead, reason = "cannot connect")
                is IllegalArgumentException -> LinkHealth(LinkStatus.Unknown, reason = "not a web address")
                is IOException -> LinkHealth(LinkStatus.Unknown, reason = "no answer in time")
                else -> LinkHealth(LinkStatus.Unknown, reason = t.javaClass.simpleName)
            }
        }
    }

    private class Answer(val health: LinkHealth, val variant: String? = null)

    private fun read(response: Response, whole: Boolean): Answer {
        if (!response.isSuccessful) {
            // Asking too often or a server short of breath says nothing about the link, nor does refusing the range
            val busy = response.code == 429 || response.code == 503
            val status = if (busy || response.code == 408 || response.code == 416) LinkStatus.Unknown else LinkStatus.Dead
            return Answer(LinkHealth(status, hostIsBusy = busy, reason = "HTTP ${response.code}"))
        }
        val start = firstBytes(response, FIRST_BYTES)
        if (start.isEmpty()) return Answer(LinkHealth(LinkStatus.Unknown, reason = "no data"))
        val text = String(start, 0, minOf(start.size, 512), Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
        if (text.startsWith("#EXTM3U")) {
            val rest = if (whole) firstBytes(response, MAX_PLAYLIST_BYTES) else ByteArray(0)
            val playlist = (start + rest).toString(Charsets.UTF_8)
            val variant = HlsPlaylist.variant(playlist)?.let { response.request.url.resolve(it)?.toString() }
            if (variant != null) return Answer(LinkHealth(LinkStatus.Works, reason = "playlist"), variant)
            val complete = whole && start.size + rest.size < MAX_PLAYLIST_BYTES
            return Answer(
                LinkHealth(
                    LinkStatus.Works,
                    durationMs = HlsPlaylist.durationMs(playlist),
                    live = complete && HlsPlaylist.isLive(playlist),
                    reason = "playlist",
                )
            )
        }
        val type = response.header("Content-Type").orEmpty().lowercase()
        val isPage = text.startsWith("<!doctype html", ignoreCase = true) || text.startsWith("<html", ignoreCase = true) ||
            ("html" in type && text.startsWith("<")) || ("json" in type && (text.startsWith("{") || text.startsWith("[")))
        return Answer(
            when {
                isPage -> LinkHealth(LinkStatus.Dead, reason = "a page instead of a video")
                whole -> LinkHealth(LinkStatus.Unknown, reason = "not a playlist")
                else -> LinkHealth(LinkStatus.Works, durationMs = mp4DurationMs(start), reason = "video")
            }
        )
    }

    /** Up to [limit] bytes, fewer if the server stops or slows down: what came is enough to judge the link */
    private fun firstBytes(response: Response, limit: Int): ByteArray {
        val source = response.body.source()
        try {
            source.request(limit.toLong())
        } catch (e: IOException) {
            if (source.buffer.size == 0L) throw e
        }
        return source.buffer.readByteArray(minOf(limit.toLong(), source.buffer.size))
    }

    private companion object {
        const val FIRST_BYTES = 64 * 1024
        const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
    }
}

/** The few parts of an HLS playlist that tell a real video from a placeholder */
object HlsPlaylist {
    /** The first quality of a master playlist, null for a playlist of segments */
    fun variant(playlist: String): String? {
        val lines = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val index = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (index < 0) return null
        return lines.drop(index + 1).firstOrNull { !it.startsWith("#") }
    }

    fun isLive(playlist: String): Boolean =
        "#EXTINF" in playlist && "#EXT-X-ENDLIST" !in playlist && "#EXT-X-PLAYLIST-TYPE:VOD" !in playlist

    /** Null when the playlist is not finished, as for live streams */
    fun durationMs(playlist: String): Long? {
        if ("#EXT-X-ENDLIST" !in playlist) return null
        val seconds = playlist.lineSequence().filter { it.startsWith("#EXTINF:") }
            .sumOf { it.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0 }
        return (seconds * 1000).toLong().takeIf { it > 0 }
    }
}

/**
 * The length of an MP4 whose index comes first, as in the small clips hosts serve in place of removed videos.
 * Null for anything else, and for fragmented files, whose index does not count the fragments.
 */
fun mp4DurationMs(start: ByteArray): Long? {
    val buffer = ByteBuffer.wrap(start)
    fun typeAt(position: Int) = String(start, position + 4, 4, Charsets.ISO_8859_1)

    /** The box called [type] between [from] and [to], as where its content starts and ends */
    fun find(type: String, from: Int, to: Int): IntRange? {
        var position = from
        while (position + 8 <= to) {
            val size = buffer.getInt(position)
            if (size < 8) return null
            if (typeAt(position) == type) return if (size <= to - position) position + 8 until position + size else null
            if (size > to - position) return null
            position += size
        }
        return null
    }
    if (start.size < 8 || typeAt(0) != "ftyp") return null
    val moov = find("moov", 0, start.size) ?: return null
    if (find("mvex", moov.first, moov.last + 1) != null) return null
    val header = find("mvhd", moov.first, moov.last + 1) ?: return null
    val isLong = start[header.first].toInt() == 1
    if (header.last - header.first + 1 < if (isLong) 32 else 20) return null
    val scale = buffer.getInt(header.first + if (isLong) 20 else 12).toLong() and 0xFFFFFFFFL
    val duration = if (isLong) buffer.getLong(header.first + 24) else buffer.getInt(header.first + 16).toLong() and 0xFFFFFFFFL
    val unknown = if (isLong) -1L else 0xFFFFFFFFL
    if (scale == 0L || duration <= 0 || duration == unknown) return null
    return (duration.toDouble() * 1000 / scale).toLong()
}

/**
 * Checks links next to each other, a few at a time and fewer per host, since hosts answer many requests at once by
 * refusing them all. Each link is checked at most once: some only work a limited number of times.
 */
class LinkProbes(
    private val scope: CoroutineScope,
    private val parallel: Int = 5,
    private val perHost: Int = 2,
    private val check: suspend (ExtractorLink) -> LinkHealth,
    /** Never called from within [start] */
    private val onResult: (ExtractorLink, LinkHealth) -> Unit,
) {
    private class Running(val host: String, val job: Job)

    private val seen = HashSet<String>()
    private val running = HashMap<String, Running>()
    private val busyHosts = HashSet<String>()

    /** Checks the first of [links] as far as there is room. Called again after every result, to go on with the next ones. */
    @Synchronized
    fun start(links: List<ExtractorLink>) {
        for (link in links) {
            if (running.size >= parallel) return
            if (link.url in seen) continue
            val host = runCatching { URI(link.url).host }.getOrNull() ?: link.url.substringAfter("://").substringBefore('/')
            if (running.values.count { it.host == host } >= perHost) continue
            seen += link.url
            val skip = host in busyHosts
            val job = scope.launch(Dispatchers.Default, CoroutineStart.LAZY) {
                val startedAt = System.currentTimeMillis()
                val health = if (skip) LinkHealth(LinkStatus.Unknown, reason = "its host is busy") else check(link)
                finished(link, host, health)
                AppLog.log("Links: ${link.source} ${link.quality}p ${health.describe()}, ${System.currentTimeMillis() - startedAt} ms")
                onResult(link, health)
            }
            running[link.url] = Running(host, job)
            job.start()
        }
    }

    @Synchronized
    private fun finished(link: ExtractorLink, host: String, health: LinkHealth) {
        running.remove(link.url)
        if (health.hostIsBusy) busyHosts += host
    }

    /** Stops the check of a link that is about to play, two requests at once can use it up */
    @Synchronized
    fun playing(url: String) {
        seen += url
        running.remove(url)?.job?.cancel()
    }

    @Synchronized
    fun cancel() {
        running.values.forEach { it.job.cancel() }
        running.clear()
    }

    private fun LinkHealth.describe(): String =
        "${status.name.lowercase()} ($reason${durationMs?.let { ", ${it / 1000}s" }.orEmpty()}${if (live) ", live" else ""})"
}
