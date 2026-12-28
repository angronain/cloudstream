package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.finish
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException

/**
 * Loads the segments of an HLS download several at a time and hands them out in order. One that fails here is left to
 * the way they are loaded one by one, with all its attempts. Holds at most [MOST_BYTES], 64 MB.
 */
internal class SegmentsAhead(
    private val scope: CoroutineScope,
    private val urls: List<String>,
    private val headers: Map<String, String>,
    private val transfer: ConnectionBudget.Transfer,
    private val budget: ConnectionBudget,
) : AutoCloseable {
    private inner class Piece(val index: Int) {
        @Volatile
        var call: Call? = null

        @Volatile
        var isStopped = false
        var bytes: ByteArray? = null
        var hasFailed = false
        var size = 0L

        fun stop() {
            isStopped = true
            call?.cancel()
        }
    }

    private val lock = Any()
    private val pieces = HashMap<Int, Piece>()
    private val tuner = SpeedTuner(transfer.startWith)
    private var at = 0
    private var loading = 0
    private var loaded = 0L
    private var largest = 0L
    private var notBefore = 0L
    private var failures = 0
    private var isLearned = false
    private var isClosed = false

    /** Waits for the segment [index], null if it has to be loaded in the usual way */
    suspend fun take(index: Int): ByteArray? {
        while (true) {
            val piece = synchronized(lock) {
                at = index
                schedule()
                pieces[index]?.takeIf { it.bytes != null || it.hasFailed }?.also { pieces -= index }
            }
            if (piece != null) {
                if (piece.bytes == null) delay(transfer.quietMs.coerceAtMost(PartsDownload.LONGEST_WAIT_MS))
                return piece.bytes
            }
            if (synchronized(lock) { failures > MOST_FAILURES && index !in pieces }) return null
            delay(20)
        }
    }

    override fun close() = synchronized(lock) {
        isClosed = true
        pieces.values.forEach { it.stop() }
        pieces.clear()
    }

    private fun next(): Int? {
        // Those on their way will be about as large as the ones before
        val held = pieces.values.sumOf { if (it.bytes != null) it.size else maxOf(it.size, largest) }
        if (at in pieces && held + largest > MOST_BYTES || failures > MOST_FAILURES) return null
        return (at until minOf(at + WINDOW, urls.size)).firstOrNull { it !in pieces }
    }

    private fun schedule() {
        val now = System.currentTimeMillis()
        while (!isClosed && now >= notBefore && loading < minOf(tuner.target, transfer.allowed)) {
            val piece = Piece(next() ?: break)
            val slot = if (loading == 0) transfer.first { piece.stop() } else transfer.oneMore { piece.stop() } ?: break
            pieces[piece.index] = piece
            loading++
            scope.launch(Dispatchers.IO, kotlinx.coroutines.CoroutineStart.ATOMIC) { load(piece, slot) }
        }
        tuner.tick(now, loaded, loading, isHeldBack = next() == null || budget.isStarving)
        if (tuner.isSettled != isLearned) {
            isLearned = tuner.isSettled
            if (isLearned) transfer.learn(tuner.target)
        }
    }

    private fun load(piece: Piece, slot: ConnectionBudget.Slot) {
        var error: Exception? = null
        var code = 0
        var retryAfter: Long? = null
        try {
            VpnGuard.require(Use.Download)
            val request = Request.Builder().url(urls[piece.index]).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
            val call = StreamClients.separateLenient(Use.Download).newCall(request)
            piece.call = call
            if (piece.isStopped) throw IOException("stopped")
            val response = call.execute()
            var isFinished = false
            try {
                if (!response.isSuccessful) {
                    code = response.code
                    retryAfter = ConnectionBudget.retryAfterMs(response)
                    throw IOException("HTTP $code")
                }
                val out = ByteArrayOutputStream(response.body.contentLength().coerceIn(32 * 1024, MOST_BYTES / 4).toInt())
                val input = response.body.byteStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (VpnGuard.blocks(Use.Download)) throw VpnOffException()
                    val count = input.read(buffer)
                    if (count == -1) break
                    out.write(buffer, 0, count)
                    synchronized(lock) {
                        loaded += count
                        piece.size += count
                    }
                    if (budget.isStarving) Thread.sleep(1_000)
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty() || VideoCheck.isText(bytes)) throw IOException("Not a segment")
                synchronized(lock) {
                    piece.bytes = bytes
                    largest = maxOf(largest, bytes.size.toLong())
                    failures = 0
                }
                isFinished = true
            } finally {
                call.finish(response, isFinished)
            }
        } catch (e: Exception) {
            error = e
        }
        synchronized(lock) {
            loading--
            val isFirst = slot.isFirst
            slot.close()
            if (error == null) return
            if (piece.isStopped || error is VpnOffException) {
                // Nothing is wrong with it, it is loaded later
                pieces.remove(piece.index, piece)
                return
            }
            piece.hasFailed = true
            failures++
            when {
                ConnectionBudget.isRefusal(code) -> transfer.refused("HTTP $code", retryAfter)
                error is ConnectException && !isFirst -> transfer.refused("no connection")
                code == 0 && !isFirst -> tuner.lostOne(System.currentTimeMillis())
            }
            notBefore = System.currentTimeMillis() + maxOf(500, transfer.quietMs)
        }
    }

    companion object {
        const val MOST_BYTES = 64L shl 20
        private const val WINDOW = 12
        private const val MOST_FAILURES = 5
    }
}
