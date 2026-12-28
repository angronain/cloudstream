package com.lagradost.cloudstream4.desktop

import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A web server on this computer that limits what it gives in the ways hosts do */
internal class CappedServer(
    /** Bytes per second, 0 is no limit */
    private val perConnection: Int = 0,
    private val inTotal: Int = 0,
    /** More at once are answered with [refusal] */
    private val mostConnections: Int = Int.MAX_VALUE,
    private val refusal: String = "429 Too Many Requests\r\nRetry-After: 1",
    private val hasRanges: Boolean = true,
) : AutoCloseable {
    class Asked(val path: String, val range: String?, val code: Int)

    val files = ConcurrentHashMap<String, ByteArray>()
    val asked = CopyOnWriteArrayList<Asked>()

    /** Answers being sent right now, and the most there were at once */
    val active = AtomicInteger()
    val peak = AtomicInteger()

    /** Called before each answer, true hangs up instead */
    @Volatile
    var hangUp: (Asked) -> Boolean = { false }

    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val lock = Any()
    private var nextFree = 0L

    init {
        thread(isDaemon = true, name = "Capped server") {
            while (true) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                }
                open += client
                thread(isDaemon = true, name = "Capped connection") {
                    runCatching { client.use { serve(it) } }
                    open -= client
                }
            }
        }
    }

    fun url(path: String) = "http://127.0.0.1:${socket.localPort}$path"

    override fun close() {
        socket.close()
        open.forEach { runCatching { it.close() } }
    }

    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val next = input.read()
            if (next == -1) return null
            if (next == '\n'.code) return text.toString().trimEnd('\r')
            text.append(next.toChar())
        }
    }

    private fun serve(client: Socket) {
        // What fits in the buffers of the system would not be limited
        client.sendBufferSize = 32 * 1024
        client.tcpNoDelay = true
        val input = client.getInputStream().buffered()
        val out = BufferedOutputStream(client.getOutputStream(), 16 * 1024)
        while (true) {
            val path = (line(input) ?: return).split(' ')[1]
            var range: String? = null
            while (true) {
                val header = line(input) ?: return
                if (header.isEmpty()) break
                if (header.startsWith("Range:", ignoreCase = true)) range = header.substringAfter(':').trim()
            }
            val body = files[path]
            val now = active.incrementAndGet()
            try {
                peak.accumulateAndGet(now, ::maxOf)
                val from = range?.takeIf { hasRanges }?.removePrefix("bytes=")?.substringBefore('-')?.toInt()
                val code = if (body == null) 404 else if (now > mostConnections) refusal.take(3).toInt() else if (from != null) 206 else 200
                val what = Asked(path, range, code)
                asked += what
                if (hangUp(what)) return
                if (body == null || now > mostConnections) {
                    out.write("HTTP/1.1 ${if (body == null) "404 Not Found" else refusal}\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    out.flush()
                    continue
                }
                val until = if (from == null) body.size else range.substringAfter('-').toIntOrNull()?.plus(1) ?: body.size
                val type = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else if (path.endsWith(".ts")) "video/mp2t" else "video/mp4"
                val head = if (from == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-${until - 1}/${body.size}\r\n"
                val ranges = if (hasRanges) "Accept-Ranges: bytes\r\n" else ""
                out.write("$head${ranges}Content-Type: $type\r\nContent-Length: ${until - (from ?: 0)}\r\n\r\n".toByteArray())
                send(out, body, from ?: 0, until)
                out.flush()
            } finally {
                active.decrementAndGet()
            }
        }
    }

    private fun send(out: BufferedOutputStream, body: ByteArray, from: Int, until: Int) {
        val startedAt = System.nanoTime()
        var at = from
        while (at < until) {
            val count = minOf(8 * 1024, until - at)
            out.write(body, at, count)
            at += count
            var wait = 0L
            if (perConnection > 0) wait = (at - from) * 1_000_000_000L / perConnection - (System.nanoTime() - startedAt)
            if (inTotal > 0) synchronized(lock) {
                nextFree = maxOf(nextFree, System.nanoTime() - 100_000_000) + count * 1_000_000_000L / inTotal
                wait = maxOf(wait, nextFree - System.nanoTime())
            }
            if (wait > 1_000_000) {
                out.flush()
                Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
        }
    }
}
