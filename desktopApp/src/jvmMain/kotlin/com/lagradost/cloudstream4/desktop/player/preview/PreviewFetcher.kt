package com.lagradost.cloudstream4.desktop.player.preview

import com.lagradost.cloudstream4.desktop.net.connections
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Asks for the parts of a stream that pictures need, one request at a time and with the [headers] the player's own requests
 * have. It does not go through the player's proxy: only here can a request be hung up on the moment it is no longer wanted.
 */
internal class PreviewFetcher(client: OkHttpClient, private val headers: Map<String, String>, timeoutMs: Long = 6_000) {
    private val client = client.newBuilder()
        .followRedirects(true)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        // Also ends a server that keeps sending a few bytes at a time
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var call: Call? = null

    @Volatile
    private var cancelled = false

    /** What was downloaded so far, for the log and measurements */
    val bytesRead = AtomicLong()
    val requests = AtomicLong()

    @Volatile
    private var closed = false

    @Volatile
    private var deadline = Long.MAX_VALUE

    /** A new picture, all of its requests together get [CHAIN_TIMEOUT_MS] */
    fun begin() {
        cancelled = false
        deadline = System.currentTimeMillis() + CHAIN_TIMEOUT_MS
    }

    fun cancel() {
        cancelled = true
        call?.cancel()
    }

    /** For good */
    fun close() {
        closed = true
        cancel()
    }

    /** Lets [read] take what it needs from [part], the rest is not downloaded */
    fun <T> open(part: HlsPart, read: (InputStream) -> T): T = request(part) { response -> read(Counted(response.body.byteStream())) }

    /** All of [part], and the address it was found at after redirects */
    fun get(part: HlsPart, limit: Int): Pair<String, ByteArray> = request(part) { response ->
        val bytes = Counted(response.body.byteStream()).readNBytes(limit + 1)
        if (bytes.size > limit) throw PreviewUnsupported("more than $limit bytes")
        response.request.url.toString() to bytes
    }

    /** The parts of a video file, for [RangeBytes] */
    fun range(url: String): (Long, Int) -> ByteArray = { from, length -> get(HlsPart(url, from, length.toLong()), length).second }

    private fun <T> request(part: HlsPart, read: (Response) -> T): T {
        val request = Request.Builder().url(part.url).apply {
            headers.forEach { (key, value) -> header(key, value) }
            if (part.from != null) header("Range", "bytes=${part.from}-${part.from + part.length - 1}")
        }.build()
        val next = client.newCall(request).also { call = it }
        if (cancelled || closed) throw IOException("cancelled")
        if (System.currentTimeMillis() > deadline) throw IOException("timeout")
        requests.incrementAndGet()
        return connections.brief(part.url) { read(next, part, read) }
    }

    private fun <T> read(next: Call, part: HlsPart, read: (Response) -> T): T {
        next.execute().use { response ->
            if (response.code in REFUSALS) throw PreviewRefused(response.code)
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            try {
                // The whole video would come in place of the part
                if (part.from != null && response.code != 206) throw PreviewUnsupported("the host does not send parts of files")
                return read(response)
            } finally {
                // Closing reads on for a moment to keep the connection, cancelling hangs up when there is much left
                if (response.body.contentLength().let { it < 0 || it > KEEP_BYTES }) next.cancel()
            }
        }
    }

    private inner class Counted(private val input: InputStream) : InputStream() {
        override fun read(): Int = input.read().also { if (it >= 0) bytesRead.incrementAndGet() }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            input.read(b, off, len).also { if (it > 0) bytesRead.addAndGet(it.toLong()) }
    }

    private companion object {
        /** Signed out, forbidden, gone, too many requests, no more bandwidth or connections */
        val REFUSALS = setOf(401, 403, 410, 429, 503, 509)
        const val KEEP_BYTES = 256 * 1024L
        const val CHAIN_TIMEOUT_MS = 10_000L
    }
}
