package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.finish
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException

/**
 * Loads the segments an HLS playlist lists after the one the player is at, several at a time. The player's own request
 * for a segment that is not here goes to the host as it always did, so nothing depends on this. A live playlist only
 * lists what is there already, this can catch up with it and never gets ahead of it.
 *
 * Never holds more than [MOST_BYTES], 32 MB, or [WINDOW] segments.
 */
internal class HlsAhead(
    private val headers: Map<String, String>,
    private val transfer: ConnectionBudget.Transfer,
    private val separate: OkHttpClient,
    private val budget: ConnectionBudget,
) : AutoCloseable {
    /** A segment as it comes in */
    inner class Piece(val url: String) {
        var bytes = ByteArray(0)
        var filled = 0

        /** The size the host said, -1 if it did not */
        var length = -1L
        var isAnswered = false
        var contentType: String? = null
        var isDone = false
        var hasFailed = false

        @Volatile
        var isDropped = false

        @Volatile
        var call: Call? = null

        fun drop() {
            isDropped = true
            call?.cancel()
        }
    }

    private class Playlist(var segments: List<String>, val isVariant: Boolean) {
        /** Where the player is, -1 before it asked for a segment */
        var at = -1
        val pieces = LinkedHashMap<String, Piece>()
        val skipped = HashSet<String>()
    }

    private val lock = Object()
    private val playlists = LinkedHashMap<String, Playlist>()
    private var variants = emptySet<String>()
    private val tuner = SpeedTuner(transfer.startWith)
    private var held = 0L
    private var loaded = 0L
    private var loading = 0
    private var asking = 0
    private var failures = 0
    private var wasted = 0
    private var notBefore = 0L
    private var largest = 0
    private var isLearned = false
    private var isClosed = false

    /** The player picks a quality by how fast segments come, see [pace] */
    private val isAdaptive: Boolean get() = variants.size > 1

    /** The qualities a playlist offers, the player reads one of them at a time */
    fun offers(urls: Set<String>) = synchronized(lock) { variants = urls }

    /** The [segments] listed at [url] now, null if they cannot be loaded ahead */
    fun lists(url: String, segments: List<String>?) = synchronized(lock) {
        if (segments == null) {
            playlists.remove(url)?.let(::empty)
            return@synchronized
        }
        val list = playlists[url]
        if (list == null) playlists[url] = Playlist(segments, url in variants)
        else {
            // A live one moves on, the place of the player in it with it
            val current = list.segments.getOrNull(list.at)
            list.segments = segments
            list.at = if (list.at < 0) -1 else segments.indexOf(current)
            schedule()
        }
    }

    /** If [url] is a segment of one of the playlists */
    fun lists(url: String): Boolean = synchronized(lock) { find(url) != null }

    private fun find(url: String): Playlist? = playlists.values.firstOrNull { url in it.segments }

    /**
     * The player asks for the segment [url]. Returns it if it is here or on its way, null if the player's request has to
     * go to the host, which [asked] is told about. The ones after it are loaded in both cases.
     */
    fun take(url: String): Piece? = synchronized(lock) {
        val list = find(url) ?: return null
        if (isClosed) return null
        val index = list.segments.indexOf(url)
        val isNext = list.at < 0 || index in list.at..list.at + 1
        list.at = index
        // It changed the quality, what was loaded of the other one is of no use
        if (list.isVariant) playlists.values.filter { it !== list && it.isVariant }.forEach(::empty)
        val near = list.segments.subList(index, minOf(index + 1 + WINDOW, list.segments.size)).toHashSet()
        list.pieces.values.filter { it.url !in near }.forEach {
            if (isNext) wasted++
            remove(list, it)
        }
        val piece = list.pieces[url]?.takeUnless { it.hasFailed }
        if (piece != null) wasted = 0
        schedule()
        piece
    }

    /** Around a request for a segment that goes to the host, [block] gets what to tell the bytes of */
    fun <T> asked(cancel: () -> Unit, block: ((Int) -> Unit) -> T): T {
        val slot = transfer.first(cancel)
        synchronized(lock) { asking++ }
        try {
            return block { count -> synchronized(lock) { loaded += count; schedule() } }
        } finally {
            slot.close()
            synchronized(lock) {
                asking--
                schedule()
            }
        }
    }

    /** Waits until the host answered for [piece], false if it failed and the player's request has to go there itself */
    fun await(piece: Piece): Boolean = synchronized(lock) {
        while (!piece.isAnswered) {
            if (piece.hasFailed || piece.isDropped || isClosed) return false
            budget.starving()
            lock.wait(100)
        }
        !piece.hasFailed
    }

    /** Writes all of [piece] as it comes in. Throws when it breaks off, the player then asks again. */
    fun copyTo(piece: Piece, out: OutputStream) {
        var position = 0
        val startedAt = System.nanoTime()
        while (true) {
            val (bytes, have) = synchronized(lock) {
                while (piece.filled <= position && !piece.isDone) {
                    if (piece.hasFailed || piece.isDropped || isClosed) throw IOException("The segment broke off")
                    budget.starving()
                    lock.wait(100)
                }
                piece.bytes to piece.filled
            }
            if (have <= position) break
            while (position < have) {
                val count = minOf(have - position, WRITE)
                out.write(bytes, position, count)
                position += count
                budget.watching()
                pace(position, startedAt)
            }
        }
        out.flush()
        synchronized(lock) {
            playlists.values.firstOrNull { it.pieces[piece.url] === piece }?.let { remove(it, piece) }
            schedule()
        }
    }

    /**
     * A segment out of memory would look like a host without limits, and the player would go for a quality it is not fast
     * enough for. So where there is a choice it comes no faster than the host gives everything together.
     */
    private fun pace(position: Int, startedAt: Long) {
        val speed = tuner.speed
        if (!isAdaptive || speed <= 0) return
        val ahead = position / speed - (System.nanoTime() - startedAt) / 1e9
        if (ahead > 0.005) Thread.sleep((ahead * 1000).toLong().coerceAtMost(1_000))
    }

    /** Hangs up and forgets everything, also what the player may still ask for */
    fun clear() = synchronized(lock) {
        playlists.values.forEach(::empty)
        lock.notifyAll()
    }

    override fun close() {
        synchronized(lock) {
            isClosed = true
            clear()
        }
        transfer.close()
    }

    // Everything from here to the loading runs under the lock

    private fun empty(list: Playlist) {
        list.pieces.values.toList().forEach { remove(list, it) }
        list.at = -1
    }

    private fun remove(list: Playlist, piece: Piece) {
        if (list.pieces[piece.url] !== piece) return
        list.pieces -= piece.url
        held -= piece.bytes.size
        if (!piece.isDone) piece.drop()
    }

    private fun schedule() {
        val now = System.currentTimeMillis()
        if (now >= notBefore) fill()
        tuner.tick(now, loaded, loading + asking, isHeldBack = missing() == null)
        if (tuner.isSettled != isLearned) {
            isLearned = tuner.isSettled
            if (isLearned) transfer.learn(tuner.target)
        }
    }

    private fun fill() {
        var missing = missing()
        while (missing != null && loading + asking < minOf(tuner.target, transfer.allowed)) {
            val (list, url) = missing
            val piece = Piece(url)
            val slot = transfer.oneMore { piece.drop() } ?: return
            list.pieces[url] = piece
            loading++
            FileAhead.workers.execute { load(list, piece, slot) }
            missing = missing()
        }
    }

    /** The next segment to load, null while enough is here */
    private fun missing(): Pair<Playlist, String>? {
        // With one more as large as the largest so far, and those on their way
        if (isClosed || failures > MOST_FAILURES || wasted > MOST_WASTED || held + largest.toLong() * (loading + 1) > MOST_BYTES) return null
        return playlists.values.filter { it.at >= 0 }.firstNotNullOfOrNull { list ->
            list.segments.subList(minOf(list.at + 1, list.segments.size), minOf(list.at + 1 + WINDOW, list.segments.size))
                .firstOrNull { it !in list.pieces && it !in list.skipped }?.let { list to it }
        }
    }

    // On the threads of the workers

    private fun load(list: Playlist, piece: Piece, slot: ConnectionBudget.Slot) {
        var code = 0
        var retryAfter: Long? = null
        var error: Exception? = null
        try {
            VpnGuard.require(Use.Playback)
            val request = Request.Builder().url(piece.url).apply { headers.forEach { (key, value) -> header(key, value) } }
                // A compressed answer would hide its size
                .header("Accept-Encoding", "identity").build()
            val call = separate.newCall(request)
            piece.call = call
            if (piece.isDropped) throw IOException("dropped")
            val response = call.execute()
            var isFinished = false
            try {
                code = response.code
                if (code != 200) {
                    retryAfter = ConnectionBudget.retryAfterMs(response)
                    throw IOException("HTTP $code")
                }
                val length = response.body.contentLength()
                // Without a size or an end mark there is no telling if it broke off
                if (length == 0L || length < 0 && !response.header("Transfer-Encoding").equals("chunked", ignoreCase = true)) throw TooLarge()
                synchronized(lock) {
                    makeRoom(piece, if (length > 0) length else FIRST_ROOM)
                    piece.contentType = response.header("Content-Type")
                    piece.length = length
                    piece.isAnswered = true
                    lock.notifyAll()
                }
                val input = response.body.byteStream()
                while (length < 0 || piece.filled < length) {
                    if (piece.isDropped) throw IOException("dropped")
                    VpnGuard.require(Use.Playback)
                    if (piece.filled == piece.bytes.size) synchronized(lock) { makeRoom(piece, piece.bytes.size * 2L) }
                    val count = input.read(piece.bytes, piece.filled, minOf(READ, piece.bytes.size - piece.filled))
                    if (count == -1) if (length < 0) break else throw IOException("The connection ended early")
                    synchronized(lock) {
                        piece.filled += count
                        loaded += count
                        lock.notifyAll()
                    }
                }
                synchronized(lock) { largest = maxOf(largest, piece.filled) }
                isFinished = true
            } finally {
                call.finish(response, isFinished)
            }
        } catch (e: Exception) {
            error = e
        }
        synchronized(lock) {
            loading--
            slot.close()
            if (error == null) {
                piece.isDone = true
                failures = 0
            } else {
                failed(list, piece, code, retryAfter, error)
            }
            schedule()
            lock.notifyAll()
        }
    }

    /** Under the lock. The old bytes stay as they are for whoever reads them */
    private fun makeRoom(piece: Piece, size: Long) {
        if (piece.isDropped) throw IOException("dropped")
        val more = size - piece.bytes.size
        if (held + more > MOST_BYTES) throw TooLarge()
        held += more
        piece.bytes = piece.bytes.copyOf(size.toInt())
    }

    private class TooLarge : IOException("Too large to load ahead")

    private fun failed(list: Playlist, piece: Piece, code: Int, retryAfter: Long?, error: Exception) {
        piece.hasFailed = true
        val wasDropped = piece.isDropped
        remove(list, piece)
        if (wasDropped || isClosed) return
        val now = System.currentTimeMillis()
        when {
            VpnGuard.blocks(Use.Playback) -> notBefore = now + 500
            error is TooLarge -> {
                list.skipped += piece.url
                failures++
            }

            code != 0 && code != 200 -> {
                if (ConnectionBudget.isRefusal(code)) transfer.refused("HTTP $code", retryAfter)
                // The player gets to see the host's answer itself
                list.skipped += piece.url
                notBefore = now + maxOf(500L, transfer.quietMs)
                failures++
            }

            else -> {
                if (code == 0 && error is ConnectException) transfer.refused("no connection") else tuner.lostOne(now)
                notBefore = now + 500
                failures++
            }
        }
    }

    companion object {
        const val WINDOW = 8
        const val MOST_BYTES = 32L shl 20
        private const val FIRST_ROOM = 1L shl 20
        private const val READ = 32 * 1024
        private const val WRITE = 16 * 1024
        private const val MOST_FAILURES = 5
        private const val MOST_WASTED = 6
    }
}
