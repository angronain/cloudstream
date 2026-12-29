package com.lagradost.cloudstream4.desktop.subtitles.inside

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.connections
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.player.preview.FileBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewFetcher
import com.lagradost.cloudstream4.desktop.player.preview.PreviewGuard
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.player.preview.RangeBytes
import com.lagradost.cloudstream4.desktop.player.preview.SeekPreviews
import com.lagradost.cloudstream4.desktop.player.preview.isDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.net.Proxy
import java.net.URI

/**
 * The text subtitles inside the video that plays, as files like any other subtitle: to show them as the second one, to
 * translate them and to look up their words. VLC keeps their text to itself, but goes on drawing them as the first one.
 *
 * Nothing is read before one of them is wanted. A file on this computer is read whole. Of a stream only the index is, and
 * then the lines around where it plays, with a small request for each: the whole film never is. All lines at once are only
 * read for a translation, which needs them. Without an index of the lines the video is read along with what plays.
 */
class InsideSubtitles internal constructor(
    val isLocal: Boolean,
    private val name: String,
    private val guard: PreviewGuard,
    private val dir: File = File(AppDirs.cacheDir, "subtitles"),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val net: PreviewFetcher? = null,
    private val host: String? = null,
    private val open: () -> PreviewBytes,
) {
    /** What is known of one track so far */
    private class Reading(val track: InsideTrack, val places: List<LinePlace>?) {
        /** By where they are in the file. Null for a place without a line. */
        val lines = HashMap<Long, InsideLine?>()

        /** Without [places], from when to when the video was read along, and where to go on */
        var coveredMs = LongRange.EMPTY
        var position: Long? = null
        var version = 0
        var file: File? = null
        var isWhole = false
    }

    /** One request at a time, and one reader of all that is kept here */
    private val mutex = Mutex()
    private var bytes: PreviewBytes? = null
    private var reader: InsideReader? = null
    private val readings = HashMap<Long, Reading>()

    /** Tracks that could not be read, by the number VLC has for them */
    var unreadable by mutableStateOf(emptySet<Int>())
        private set

    /** The video has none, or its host does not want to be asked */
    private var isClosed by mutableStateOf(false)

    @Volatile
    private var positionMs = 0L

    fun time(ms: Long) {
        positionMs = ms
        guard.time(ms)
    }

    fun buffering(on: Boolean) = guard.buffering(on)

    /** See [PreviewGuard.cutOff] */
    fun cutOff(lengthMs: Long, isRunning: Boolean): Boolean {
        if (!guard.cutOff(positionMs, lengthMs, isRunning, hasFinished = false)) return false
        host?.let(SeekPreviews::leaveAlone)
        isClosed = true
        return true
    }

    /** Those of [tracks] that can be had as files. [others] came as files, VLC opens those next to a download by itself. */
    fun files(tracks: List<Track>, others: Set<Int> = emptySet()): List<SubtitleFile> =
        if (isClosed) emptyList() else tracks.filter { it.id >= 0 && !it.isPicture && it.id !in others && it.id !in unreadable }.map { track ->
            @Suppress("DEPRECATION")
            SubtitleFile(track.name, "$SCHEME$name/${track.id}")
        }

    /** The file of [subtitle] with all of its lines, null when it cannot be read */
    suspend fun whole(subtitle: SubtitleFile, tracks: List<Track>, onProgress: (percent: Int) -> Unit = {}): File? = whole(idOf(subtitle), tracks, onProgress)

    suspend fun whole(id: Int, tracks: List<Track>, onProgress: (percent: Int) -> Unit = {}): File? = reading(id, tracks) { reading ->
        reading.file?.takeIf { reading.isWhole && it.isFile }?.let { return@reading it }
        val places = reading.places
        if (places == null) {
            // All of the film would have to be loaded for it. What is said now can still be read.
            if (!isLocal) return@reading null
            asking { bytes -> follow(reading, reader!!.startFor(0) ?: throw PreviewUnsupported("no start"), bytes) { true } }
            reading.isWhole = true
            return@reading written(reading)
        }
        var shown = -1
        while (true) {
            val missing = mutex.withLock { missing(reading, places, positionMs - BEFORE_MS, Long.MAX_VALUE).ifEmpty { missing(reading, places, 0, Long.MAX_VALUE) } }
            if (missing.isEmpty()) break
            read(reading, missing.take(if (isLocal) missing.size else BATCH))
            val percent = (mutex.withLock { reading.lines.size } * 100L / places.size).toInt()
            if (percent != shown && !isLocal) onProgress(percent)
            shown = percent
        }
        reading.isWhole = true
        written(reading)
    }

    /**
     * Files of [subtitle] with the lines around where the video is, a new one whenever there are more. Ends when there will be
     * no more. [mayFollow] if a stream without an index may be read along, which loads it a second time.
     */
    fun growing(subtitle: SubtitleFile, tracks: List<Track>, mayFollow: Boolean = true): Flow<File> = growing(idOf(subtitle), tracks, mayFollow)

    fun growing(id: Int, tracks: List<Track>, mayFollow: Boolean = true): Flow<File> = flow {
        if (isLocal) {
            whole(id, tracks)?.let { emit(it) }
            return@flow
        }
        var shown: File? = null
        // Once there is enough, more is only read when that runs out
        var fills = true
        while (true) {
            val file = reading(id, tracks) { reading ->
                if (reading.places == null && !mayFollow) return@reading null
                while (!reading.isWhole && !mutex.withLock { isMissing(reading, if (fills) AHEAD_MS else REFILL_MS) }) {
                    fills = false
                    if (shown == null) break
                    delay(500)
                    if (isClosed) throw CancellationException("closed")
                }
                if (!reading.isWhole && mutex.withLock { isMissing(reading, AHEAD_MS) }) {
                    fills = true
                    more(reading)
                    written(reading)
                } else reading.file ?: written(reading)
            } ?: return@flow
            if (file != shown) emit(file)
            shown = file
            if (mutex.withLock { readings.values.any { it.file == file && it.isWhole } }) return@flow
        }
        // No files are written ahead of whoever reads them, only the last two are kept
    }.buffer(Channel.RENDEZVOUS).flowOn(dispatcher)

    /** If lines are missing between a little before where the video is and [aheadMs] after it */
    private fun isMissing(reading: Reading, aheadMs: Long): Boolean {
        val at = positionMs
        // A file without a single line is none, so in a long silence more is read until there is one
        val isEmpty = reading.lines.values.all { it == null }
        val places = reading.places
        return when {
            places != null -> if (isEmpty) places.any { it.position !in reading.lines } else missing(reading, places, at - BEFORE_MS, at + aheadMs).isNotEmpty()
            at !in reading.coveredMs -> true
            else -> reading.position != null && at + (if (isEmpty) AHEAD_MS else minOf(aheadMs, FOLLOW_MS)) > reading.coveredMs.last
        }
    }

    private fun missing(reading: Reading, places: List<LinePlace>, fromMs: Long, toMs: Long): List<LinePlace> =
        places.filter { it.startMs in fromMs..toMs && it.position !in reading.lines }

    /** The next few lines, those said now come first */
    private suspend fun more(reading: Reading) {
        val places = reading.places ?: return along(reading)
        val at = positionMs
        val missing = mutex.withLock {
            missing(reading, places, at - BEFORE_MS, at + REFILL_MS)
                .ifEmpty { missing(reading, places, at - BEFORE_MS, at + AHEAD_MS) }
                .ifEmpty { missing(reading, places, at, Long.MAX_VALUE) }
                .ifEmpty { missing(reading, places, 0, at).asReversed() }
        }
        if (missing.isNotEmpty()) read(reading, missing.take(BATCH))
    }

    /** Reads the lines at [places], those close together with one request */
    private suspend fun read(reading: Reading, places: List<LinePlace>) {
        val groups = ArrayList<MutableList<LinePlace>>()
        for (place in places.sortedBy { it.position }) {
            val last = groups.lastOrNull()
            if (last != null && place.position - last.last().end <= GAP && place.end - last.first().position <= MAX_PIECE) last += place else groups += mutableListOf(place)
        }
        // A file is one thing to do, in a stream the player goes first before every request
        if (isLocal) asking { bytes -> groups.flatten().forEach { reading.lines[it.position] = reader!!.lineAt(reading.track, it, bytes) } }
        else for (group in groups.sortedBy { it.first().startMs }) asking { bytes ->
            val piece = Piece(bytes, group.first().position, (group.maxOf { it.end } - group.first().position).toInt())
            group.forEach { reading.lines[it.position] = reader!!.lineAt(reading.track, it, piece) }
        }
        if (reading.lines.size >= ENOUGH && reading.lines.values.count { it == null } * 2 > reading.lines.size) throw PreviewUnsupported("no lines where they should be")
    }

    private val LinePlace.end get() = position + length

    /** Reads on for a few seconds of video, from where it plays when that is somewhere else */
    private suspend fun along(reading: Reading) {
        val at = positionMs
        val goesOn = at in reading.coveredMs && reading.position != null
        val from = (if (goesOn) reading.position else reader?.startFor(at)) ?: throw PreviewUnsupported("no index to find this place with")
        if (!goesOn) reading.coveredMs = at..at
        // The player gets a turn after every one of these
        val until = reading.coveredMs.last + STEP_MS
        asking { bytes -> follow(reading, from, Ahead(bytes)) { it < until } }
        // The end of the video
        if (reading.position == null) reading.coveredMs = reading.coveredMs.first..Long.MAX_VALUE
    }

    private fun follow(reading: Reading, from: Long, bytes: PreviewBytes, goesOn: (Long) -> Boolean) {
        reading.position = reader!!.follow(reading.track, from, bytes, { time ->
            if (time > reading.coveredMs.last) reading.coveredMs = reading.coveredMs.first..time
            goesOn(time)
        }) { line ->
            if (reading.lines.size >= InsideReader.MAX_LINES) throw PreviewUnsupported("too many lines")
            // There is no place to know it by, but the same again is the same line
            reading.lines[line.startMs shl 32 xor line.text.contentHashCode().toLong()] = line
        }
    }

    /** Does [work] with what is known of a track. Null when that fails, which is then not tried again. */
    private suspend fun <T : Any> reading(id: Int, tracks: List<Track>, work: suspend (Reading) -> T?): T? {
        if (isClosed || id in unreadable) return null
        return try {
            withContext(dispatcher) {
                if (reader == null) asking(first = true) { bytes -> if (reader == null) reader = InsideReader.of(bytes) }
                // VLC has not found all of them yet
                if (tracks.count { it.id >= 0 } < reader!!.all.size) return@withContext null
                val track = match(id, tracks, reader!!.all) ?: throw PreviewUnsupported("track $id is no text")
                if (mutex.withLock { track.number !in readings }) asking { _ ->
                    if (track.number !in readings) readings[track.number] = Reading(track, reader!!.index(track)).also {
                        val known = it.places?.let { places -> "${places.size} lines" } ?: "no index"
                        AppLog.log("Subtitles: track $id inside the video is ${track.format}, $known${cost()}")
                    }
                }
                work(mutex.withLock { readings.getValue(track.number) })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Not only exceptions: a damaged file must not end more than this
            if (t is VirtualMachineError && t !is OutOfMemoryError && t !is StackOverflowError) throw t
            AppLog.log("Subtitles: track $id inside the video cannot be read, ${t.message ?: t.javaClass.simpleName}${cost()}")
            unreadable = unreadable + id
            if (guard.stopped != null) isClosed = true
            null
        }
    }

    private fun cost() = net?.let { ", ${it.requests.get()} requests with ${it.bytesRead.get() / 1024} KB so far" }.orEmpty()

    /** Runs [work], which blocks, once the player can spare the connection. Tried again when only the network failed. */
    private suspend fun <T> asking(first: Boolean = false, work: (PreviewBytes) -> T): T {
        while (true) {
            while (!guard.mayAsk || !isLocal && (connections.isStarving || VpnGuard.blocks(Use.Playback))) {
                guard.stopped?.let { throw PreviewUnsupported(it) }
                delay(200)
            }
            currentCoroutineContext().ensureActive()
            val result = mutex.withLock {
                net?.begin()
                guard.asked()
                runCatching { work(bytes ?: open().also { bytes = it }) }
            }
            result.onSuccess {
                guard.worked()
                return it
            }
            val cause = result.exceptionOrNull()!!
            currentCoroutineContext().ensureActive()
            // What is wrong with the file does not get better, and says nothing about the host
            if (isLocal || cause is PreviewUnsupported || cause !is java.io.IOException) throw cause
            guard.failed(cause)
            if (first && guard.stopped != null) throw cause
            delay(RETRY_MS)
        }
    }

    private suspend fun written(reading: Reading): File? = mutex.withLock {
        val lines = reading.lines.values.filterNotNull()
        if (reading.isWhole && lines.isEmpty()) return@withLock null
        dir.mkdirs()
        val extension = InsideText.extension(reading.track)
        val file = File(dir, "inside-$name-${reading.track.number}-${++reading.version}.$extension")
        file.writeText(InsideText.of(reading.track, lines, SubtitleLanguage.codeOf(reading.track.language, null)))
        file.deleteOnExit()
        // The one before may be read right now
        File(dir, "inside-$name-${reading.track.number}-${reading.version - 2}.$extension").delete()
        if (reading.isWhole && !isLocal) AppLog.log("Subtitles: read all ${lines.size} lines of a track inside the video${cost()}")
        reading.file = file
        file
    }

    /** The player closed */
    fun close() {
        isClosed = true
        if (net != null && net.requests.get() > 0) AppLog.log("Subtitles: done with those inside the video${cost()}")
        net?.close()
        // Not while something reads it, that ends in an exception it is ready for
        if (mutex.tryLock()) try {
            bytes?.close()
        } finally {
            mutex.unlock()
        }
    }

    /** Asked for at once and then here, what is not in it is asked for by itself */
    private class Piece(private val from: PreviewBytes, private val start: Long, length: Int) : PreviewBytes {
        private val data = from.read(start, maxOf(length, SMALL))

        override fun read(position: Long, length: Int, ahead: Int): ByteArray {
            val at = position - start
            if (at < 0 || at + length > data.size) return from.read(position, length)
            return data.copyOfRange(at.toInt(), at.toInt() + length)
        }
    }

    /** Goes through all of the video, so more than a little is asked for at once */
    private class Ahead(private val from: PreviewBytes) : PreviewBytes {
        override fun read(position: Long, length: Int, ahead: Int) = from.read(position, length, maxOf(ahead, FOLLOW_PIECE))
    }

    /** Small pieces are asked for as they are, only the head of the file and its index are worth keeping */
    internal class StreamParts(private val fetch: (from: Long, length: Int) -> ByteArray) : PreviewBytes {
        private val kept = RangeBytes(fetch)
        override fun read(position: Long, length: Int, ahead: Int): ByteArray =
            if (ahead == 0 && length in SMALL..LARGE) fetch(position, length) else kept.read(position, length, ahead)
    }

    companion object {
        const val SCHEME = "inside:"

        /** How far ahead of the video the lines are read, and how close to it they may run out before that */
        private const val AHEAD_MS = 180_000L
        private const val REFILL_MS = 45_000L
        private const val BEFORE_MS = 15_000L
        private const val FOLLOW_MS = 60_000L
        private const val STEP_MS = 10_000L
        private const val RETRY_MS = 2_000L

        private const val BATCH = 12
        private const val GAP = 32 * 1024
        private const val MAX_PIECE = 512 * 1024
        private const val FOLLOW_PIECE = 2 * 1024 * 1024
        private const val SMALL = 1024
        private const val LARGE = MAX_PIECE + InsideReader.MAX_LINE
        private const val ENOUGH = 10

        /** If [subtitle] is the text of the track VLC calls [id] */
        fun isTrack(subtitle: SubtitleFile, id: Int): Boolean = id >= 0 && subtitle.isInside && idOf(subtitle) == id

        private fun idOf(subtitle: SubtitleFile) = subtitle.url.substringAfterLast('/').toIntOrNull() ?: -1

        /**
         * The track VLC calls [id]. It counts all tracks of the file from 0 and the files it opened next to it after them, so
         * the subtitles are in the same order. Only if what is known of each of them agrees, or it would be the text of another.
         */
        internal fun match(id: Int, tracks: List<Track>, all: List<InsideTrack>): InsideTrack? {
            val listed = tracks.filter { it.id >= 0 }.sortedBy { it.id }
            if (listed.size < all.size || listed.distinctBy { it.id }.size < listed.size) return null
            val agrees = all.zip(listed).all { (inside, shown) ->
                val here = SubtitleLanguage.codeOf(inside.language, null)
                val there = SubtitleLanguage.codeOf(shown.name, null)
                (inside.format == TextFormat.None || !shown.isPicture) && (here == null || there == null || here.substringBefore('-') == there.substringBefore('-'))
            }
            return all.getOrNull(listed.indexOfFirst { it.id == id })?.takeIf { agrees && it.format != TextFormat.None }
        }

        /** Null when [link] is no video file, or its host should not be asked for more than the video */
        fun of(link: ExtractorLink): InsideSubtitles? {
            if (link.type != ExtractorLinkType.VIDEO) return null
            val name = Integer.toHexString(link.url.hashCode())
            if (link.isDownload()) {
                val file = runCatching { File(URI(link.url)) }.getOrNull() ?: return null
                return InsideSubtitles(true, name, PreviewGuard(isLocal = true)) { FileBytes(file) }
            }
            val host = link.url.toHttpUrlOrNull()?.host ?: return null
            if (SeekPreviews.isLeftAlone(host)) return null
            return ofStream(name, host) { StreamProxy.proxy(link.url, link.headers, link.referer) }
        }

        /** Reads what [url] gives, which is the player's proxy: it has the headers, waits for the VPN and counts the connections */
        internal fun ofStream(name: String, host: String?, guard: PreviewGuard = PreviewGuard(isLocal = false), dir: File = File(AppDirs.cacheDir, "subtitles"), url: () -> String): InsideSubtitles {
            val net = PreviewFetcher(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(), emptyMap())
            return InsideSubtitles(false, name, guard, dir, net = net, host = host) { StreamParts(net.range(url())) }
        }
    }
}

/** One that is inside the video, see [InsideSubtitles] */
val SubtitleFile.isInside: Boolean get() = url.startsWith(InsideSubtitles.SCHEME)
