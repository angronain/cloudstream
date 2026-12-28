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
 * Usually it stops [MOST_BYTES], 32 MB, or [WINDOW] segments ahead of the player. In a pause it goes on as long as there
 * is room in the [LoadedParts].
 */
internal class HlsAhead(
    private val headers: Map<String, String>,
    private val transfer: ConnectionBudget.Transfer,
    private val separate: OkHttpClient,
    private val budget: ConnectionBudget,
    private val parts: LoadedParts,
    private val pace: PlayerPace,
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

    /** A key or the beginning of the segments, small and needed for all of them. [bytes] are null while it is not here */
    class Extra(val bytes: ByteArray? = null, val contentType: String? = null)

    /** Segments have numbers that stay the same when a live playlist moves on: the one of its first segment is [first] */
    private inner class Playlist(segments: List<String>, seconds: List<Double>, val isVariant: Boolean, val isLive: Boolean) {
        var first = 0
            private set
        var segments = segments
            private set
        var places = placesOf(segments)
            private set

        /** When each segment begins, and when the last one ends */
        val times: DoubleArray = DoubleArray(segments.size + 1).also { times ->
            for (i in segments.indices) times[i + 1] = times[i] + (seconds.getOrNull(i) ?: 0.0)
        }
        val loaded = parts.reel(segments.size, 1 + WINDOW, keepsPlayed = !isLive)

        /** The number of the segment the player is at, -1 before it asked for one */
        var at = -1

        /** What comes in now */
        val pieces = LinkedHashMap<String, Piece>()
        val skipped = HashSet<String>()

        val last: Int get() = first + segments.size
        fun numberOf(url: String): Int? = places[url]?.let { first + it }
        fun urlOf(number: Int): String = segments[number - first]
        fun timeOf(number: Int): Double = times[(number - first).coerceIn(0, times.size - 1)]

        fun moveOn(segments: List<String>) {
            if (segments == this.segments) return
            val places = placesOf(segments)
            val known = this.segments.firstOrNull { it in places }
            first = if (known != null) numberOf(known)!! - places.getValue(known) else last
            this.segments = segments
            this.places = places
            if (at >= 0 && known == null) at = -1
            loaded.grow(last)
        }

        private fun placesOf(segments: List<String>) = HashMap<String, Int>(segments.size * 2).also { segments.forEachIndexed { i, url -> it[url] = i } }
    }

    private val lock = Object()
    private val playlists = LinkedHashMap<String, Playlist>()
    private var variants = emptySet<String>()

    /** Bytes per second each quality needs, as the playlist says */
    private var qualities = emptyMap<String, Double>()
    private val extras = LinkedHashMap<String, Extra>()

    /** The ones that were loaded ahead or could not be, each is only tried once */
    private val askedExtras = HashSet<String>()

    /** Where the player was last, other playlists may be of sound it no longer plays */
    private var current: Playlist? = null

    /** To know what a second of the video takes */
    private var seenBytes = 0L
    private var seenSeconds = 0.0
    private val tuner = SpeedTuner(transfer.startWith)

    /** Bytes of what comes in now */
    private var held = 0L
    private var loaded = 0L
    private var loading = 0
    private var asking = 0
    private var failures = 0
    private var wasted = 0
    private var notBefore = 0L

    /** How often in a row the host was left alone for a while because nothing came of it, see [AheadRules.restMs] */
    private var rests = 0
    private var largest = 0
    private var isLearned = false
    private var isClosed = false

    /** The player picks a quality by how fast segments come, see [pace] */
    private val isAdaptive: Boolean get() = variants.size > 1

    /** The qualities a playlist offers, the player reads one of them at a time */
    fun offers(urls: Set<String>, speeds: Map<String, Double> = emptyMap()) = synchronized(lock) {
        variants = urls
        qualities = speeds
    }

    /**
     * The [segments] listed at [url] now, null if they cannot be loaded ahead. Each lasts [seconds], and they need the
     * [others] too.
     */
    fun lists(url: String, segments: List<String>?, seconds: List<Double> = emptyList(), isLive: Boolean = false, others: Set<String> = emptySet()): Unit = synchronized(lock) {
        if (isClosed) return
        if (segments == null) {
            playlists.remove(url)?.let(::end)
            return
        }
        if (!isLive) others.forEach { extras.getOrPut(it) { Extra() } }
        val list = playlists[url]
        if (list == null || list.isLive != isLive || !isLive && list.segments != segments) {
            list?.let(::end)
            playlists[url] = Playlist(segments, seconds, url in variants, isLive)
        } else {
            // A live one moves on, the place of the player in it with it
            list.moveOn(segments)
            schedule()
        }
    }

    /** If [url] is a segment of one of the playlists */
    fun lists(url: String): Boolean = synchronized(lock) { find(url) != null }

    private fun find(url: String): Playlist? = playlists.values.firstOrNull { url in it.places }

    /**
     * The player asks for the segment [url]. Returns it if it is here or on its way, null if the player's request has to
     * go to the host, which [asked] is told about. The ones after it are loaded in both cases.
     */
    fun take(url: String): Piece? {
        val (list, number) = synchronized(lock) {
            val list = find(url) ?: return null
            if (isClosed) return null
            val number = list.numberOf(url)!!
            val isNext = list.at < 0 || number in list.at..list.at + 1
            list.at = number
            list.loaded.moveTo(number)
            current = list
            if (rests > 0) {
                rests = 0
                notBefore = 0
            }
            // It changed the quality, what was loaded of the other one is of no use
            if (list.isVariant) playlists.values.filter { it !== list && it.isVariant }.forEach(::empty)
            // What comes in for a place the player left, or never asked for
            val until = nextMissing(list, number) + WINDOW
            list.pieces.values.filter { list.numberOf(it.url)?.let { number -> number !in list.at..until } != false }.forEach {
                if (isNext) wasted++
                remove(list, it)
            }
            val piece = list.pieces[url]?.takeUnless { it.hasFailed }
            if (piece != null || list.loaded.has(number)) wasted = 0
            schedule()
            if (piece != null) return piece
            list to number
        }
        // Not under the lock, it may come from the disk
        val loaded = list.loaded.read(number) ?: return null
        return Piece(url).apply {
            bytes = loaded.bytes
            filled = loaded.until
            length = loaded.until.toLong()
            contentType = loaded.contentType
            isAnswered = true
            isDone = true
        }
    }

    /** A key or beginning the player asks for, null if it is not here */
    fun extra(url: String): Extra? = synchronized(lock) { extras[url]?.takeIf { it.bytes != null } }

    /** How many bytes of the answer for [url] are worth handing to [keep], 0 if none are */
    fun keeps(url: String): Int = synchronized(lock) {
        when {
            !pace.isOn || isClosed -> 0
            url in extras -> MOST_EXTRA
            find(url)?.isLive == false -> MOST_KEPT
            else -> 0
        }
    }

    /** What the player asked the host for itself, for when it comes back to it */
    fun keep(url: String, bytes: ByteArray, contentType: String?): Unit = synchronized(lock) {
        if (isClosed || bytes.isEmpty()) return
        if (url in extras) extras[url] = Extra(bytes, contentType)
        else find(url)?.let { list -> store(list, url, bytes, bytes.size, contentType) }
    }

    /** The player was paused or goes on, or there may be room for more */
    fun look() = synchronized(lock) { schedule() }

    /** Which seconds are here of how many, of what the player plays */
    fun loadedTimes(): Pair<List<ClosedFloatingPointRange<Double>>, Double>? = synchronized(lock) {
        val list = playlists.values.filter { !it.isLive && it.at >= 0 }.maxByOrNull { it.loaded.bytes } ?: return null
        list.loaded.ranges().map { list.timeOf(it.first)..list.timeOf(it.last + 1) } to list.times.last()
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
        synchronized(lock) { schedule() }
    }

    /**
     * A segment out of memory would look like a host without limits, and the player would go for a quality it is not fast
     * enough for. So where there is a choice it comes no faster than [AheadRules.pace] says.
     */
    private fun pace(position: Int, startedAt: Long) {
        if (!isAdaptive) return
        val own = synchronized(lock) { playlists.entries.firstOrNull { it.value.isVariant && it.value.at >= 0 }?.let { qualities[it.key] } }
        // Without numbers in the playlist it could be any
        val next = if (own == null) 0.0 else qualities.values.filter { it > own }.minOrNull()
        val speed = AheadRules.pace(tuner.speed, next) ?: return
        val ahead = position / speed - (System.nanoTime() - startedAt) / 1e9
        if (ahead > 0.005) Thread.sleep((ahead * 1000).toLong().coerceAtMost(1_000))
    }

    /** Hangs up and forgets everything, also what the player may still ask for */
    fun clear() = synchronized(lock) {
        playlists.values.forEach(::empty)
        current = null
        lock.notifyAll()
    }

    override fun close() {
        synchronized(lock) {
            isClosed = true
            clear()
            playlists.values.forEach { it.loaded.close() }
            extras.clear()
        }
        transfer.close()
    }

    // Everything from here to the loading runs under the lock

    private fun empty(list: Playlist) {
        list.pieces.values.toList().forEach { remove(list, it) }
        list.loaded.clear()
        list.at = -1
    }

    private fun end(list: Playlist) {
        empty(list)
        list.loaded.close()
        if (current === list) current = null
    }

    private fun remove(list: Playlist, piece: Piece) {
        if (list.pieces[piece.url] !== piece) return
        list.pieces -= piece.url
        held -= piece.bytes.size
        if (!piece.isDone) piece.drop()
    }

    /** The first segment from [number] on that is neither here nor on its way, nor left out */
    private fun nextMissing(list: Playlist, number: Int): Int {
        var next = number
        while (true) {
            next = list.loaded.nextMissing(next)
            if (next >= list.last) return list.last
            val url = list.urlOf(next)
            if (url !in list.pieces && url !in list.skipped) return next
            next++
        }
    }

    private val need: Double get() = if (seenSeconds > 0) seenBytes / seenSeconds else 0.0

    /** If it goes on where it usually stops */
    private val goesFurther: Boolean get() = pace.goesFurther(tuner.speed, need)

    private fun schedule() {
        val now = System.currentTimeMillis()
        // What comes after the usual is not worth keeping anyone waiting
        transfer.isPatient = asking == 0 && goesFurther && usual() == null && playlists.values.all { list -> list.pieces.keys.none { (list.numberOf(it) ?: 0) <= list.at + WINDOW } }
        if (now >= notBefore) fill()
        tuner.tick(now, loaded, loading + asking, isHeldBack = missing() == null)
        if (tuner.isSettled != isLearned) {
            isLearned = tuner.isSettled
            if (isLearned) transfer.learn(tuner.target)
        }
    }

    private fun fill() {
        if (VpnGuard.blocks(Use.Playback)) return
        while (loading + asking < minOf(tuner.target, transfer.allowed)) {
            val extra = if (canLoad && goesFurther && extras.size <= MOST_EXTRAS) extras.entries.firstOrNull { it.value.bytes == null && it.key !in askedExtras }?.key else null
            val missing = if (extra == null) missing() ?: return else null
            val piece = Piece(extra ?: missing!!.second)
            val slot = transfer.oneMore { piece.drop() } ?: return
            loading++
            if (missing == null) {
                askedExtras += piece.url
                FileAhead.workers.execute { loadExtra(piece, slot) }
            } else {
                missing.first.pieces[piece.url] = piece
                FileAhead.workers.execute { load(missing.first, piece, slot) }
            }
        }
    }

    private val canLoad: Boolean get() = !isClosed && failures <= MOST_FAILURES && wasted <= MOST_WASTED && rests <= AheadRules.MOST_RESTS

    /** The next segment to load, null while enough is here */
    private fun missing(): Pair<Playlist, String>? = if (!canLoad) null else usual() ?: later()

    private fun usual(): Pair<Playlist, String>? {
        // With one more as large as the largest so far, and those on their way
        val coming = largest.toLong() * (loading + 1) + held
        if (coming > MOST_BYTES) return null
        val lists = playlists.values.filter { it.at >= 0 }
        if (coming + lists.sumOf { it.loaded.bytes(it.at + 1..it.at + WINDOW) } > MOST_BYTES) return null
        return lists.firstNotNullOfOrNull { list ->
            nextMissing(list, list.at + 1).takeIf { it < list.last && it <= list.at + WINDOW }?.let { list to list.urlOf(it) }
        }
    }

    private fun later(): Pair<Playlist, String>? {
        val size = maxOf(largest.toLong(), FIRST_ROOM)
        if (!goesFurther || held + size * (loading + 1) > MOST_BYTES) return null
        val here = current?.let { it.timeOf(it.at) } ?: return null
        // Sound and picture come in separate playlists, neither gets far ahead of the other
        return playlists.values.filter { !it.isLive && it.at >= 0 && here - it.timeOf(it.at) < LONG_AGO_SECONDS }
            .map { it to nextMissing(it, it.at + 1) }.filter { (list, number) -> number < list.last }
            .minByOrNull { (list, number) -> list.timeOf(number) }
            ?.takeIf { (list, number) -> list.loaded.hasRoom(number, size, held) }
            ?.let { (list, number) -> list to list.urlOf(number) }
    }

    /** [size] of [bytes] are the segment [url] */
    private fun store(list: Playlist, url: String, bytes: ByteArray, size: Int, contentType: String?) {
        val number = list.numberOf(url) ?: return
        seenBytes += size
        if (!list.isLive) seenSeconds += list.timeOf(number + 1) - list.timeOf(number)
        // One that came without its size may have a lot of room left
        val exact = if (bytes.size > size + size / 8) bytes.copyOf(size) else bytes
        list.loaded.put(number, exact, 0, size, isExtra = !list.isLive && (pace.isPaused || number > list.at + WINDOW), contentType)
    }

    // On the threads of the workers

    private fun loadExtra(piece: Piece, slot: ConnectionBudget.Slot) {
        val answer = runCatching {
            VpnGuard.require(Use.Playback)
            val call = separate.newCall(Request.Builder().url(piece.url).apply { headers.forEach { (key, value) -> header(key, value) } }.build())
            piece.call = call
            if (piece.isDropped) throw IOException("dropped")
            call.execute().use { response ->
                if (response.code != 200) throw IOException("HTTP ${response.code}")
                // The player asks for a larger one itself
                val bytes = response.body.byteStream().readNBytes(MOST_EXTRA + 1)
                if (bytes.isEmpty() || bytes.size > MOST_EXTRA) call.cancel().let { null } else Extra(bytes, response.header("Content-Type"))
            }
        }.getOrNull()
        synchronized(lock) {
            loading--
            slot.close()
            if (!isClosed && answer != null) extras[piece.url] = answer
            schedule()
            lock.notifyAll()
        }
    }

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
                rests = 0
                if (list.pieces[piece.url] === piece) {
                    list.pieces -= piece.url
                    held -= piece.bytes.size
                    if (!isClosed) store(list, piece.url, piece.bytes, piece.filled, piece.contentType)
                }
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
                // The network may be gone for a while, as when the computer sleeps, and nobody waits
                if (failures > MOST_FAILURES && pace.isOn && pace.isPaused) {
                    failures = 0
                    notBefore = now + AheadRules.restMs(rests++)
                }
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

        /** The largest answers to the player's own requests that are kept for later */
        private const val MOST_KEPT = 32 shl 20
        private const val MOST_EXTRA = 1 shl 20

        /** A video with more keys than this has a new one every few segments, those are left to the player */
        private const val MOST_EXTRAS = 50
        private const val LONG_AGO_SECONDS = 120.0
    }
}
