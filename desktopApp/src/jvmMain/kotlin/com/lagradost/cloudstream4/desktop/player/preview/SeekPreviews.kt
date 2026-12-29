package com.lagradost.cloudstream4.desktop.player.preview

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** A picture to show over the seek bar, [isExact] is false for one of another time while the right one loads */
class SeekPreview(val image: ImageBitmap, val isExact: Boolean)

/**
 * The preview pictures of one video. One picture is loaded at a time, for where the mouse is now, and what is no longer
 * wanted is cancelled. Nothing here can reach the player: errors only end the pictures.
 */
class SeekPreviews internal constructor(
    private val isLocal: Boolean,
    private val lengthMs: Long,
    private val guard: PreviewGuard,
    private val decoder: PreviewDecoder,
    private val net: PreviewFetcher?,
    private val host: String? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val open: () -> PreviewSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wanted = MutableStateFlow<Long?>(null)
    private val cache = PreviewCache<ImageBitmap>(MAX_PICTURES)

    /** Pictures by their place in the video, several times often share one */
    private val byPlace = PreviewCache<ImageBitmap>(MAX_PICTURES)

    /** Read when showing a picture, so the bar is drawn again once there is a new one */
    private var changes by mutableIntStateOf(0)
    private var source: PreviewSource? = null

    init {
        scope.launch {
            try {
                // Each new place waits until the work for the one before has ended
                wanted.collectLatest { if (it != null) load(it) }
            } finally {
                // The player closed. VLC and files are let go here, off the UI thread.
                withContext(NonCancellable) {
                    runCatching { source?.close() }
                    runCatching { decoder.release() }
                }
            }
        }
    }

    /** The mouse is on the bar at [timeMs], or left it */
    fun point(timeMs: Long?) {
        wanted.value = timeMs?.let { previewTime(it, lengthMs) }
    }

    fun time(ms: Long) = guard.time(ms)
    fun buffering(on: Boolean) = guard.buffering(on)
    fun busy(on: Boolean) {
        guard.isBusy = on
    }

    /** If the host cut off the video for the pictures. It can go on from [timeMs], the host gets no more requests from here. */
    fun cutOff(timeMs: Long, isRunning: Boolean, hasFinished: Boolean): Boolean {
        if (!guard.cutOff(timeMs, lengthMs, isRunning, hasFinished)) return false
        if (host != null) singleConnection += host
        AppLog.log("Previews: the host cut off the video at ${timeMs / 1000}s, none from it any more")
        return true
    }

    fun pictureAt(timeMs: Long): SeekPreview? {
        changes
        val time = previewTime(timeMs, lengthMs)
        cache[time]?.let { return SeekPreview(it, isExact = true) }
        if (guard.stopped != null) return null
        return cache.nearest(time, NEAR_MS)?.let { SeekPreview(it, isExact = false) }
    }

    fun close() {
        net?.close()
        scope.cancel()
    }

    private suspend fun load(timeMs: Long) {
        if (cache[timeMs] != null) return
        delay(if (isLocal) LOCAL_REST_MS else REST_MS)
        while (!guard.mayAsk) {
            if (guard.stopped != null) return
            delay(250)
        }
        val startedAt = System.currentTimeMillis()
        val result = try {
            // The index is needed wherever the mouse goes, so moving on does not cancel it
            if (source == null) runCatching {
                net?.begin()
                guard.asked()
                source = open()
            }.onFailure {
                // Closing hangs up too, which says nothing about the host
                if (scope.isActive) failed(timeMs, it)
                return
            }
            currentCoroutineContext().ensureActive()
            cancelling { find(timeMs) }
        } catch (e: CancellationException) {
            if (!isLocal) guard.abandoned(System.currentTimeMillis() - startedAt)
            logIfStopped()
            throw e
        }
        result.onSuccess { guard.worked() }.onFailure { failed(timeMs, it) }
    }

    private fun failed(timeMs: Long, cause: Throwable) {
        guard.failed(cause)
        AppLog.log("Previews: none at ${timeMs / 1000}s, ${cause.message ?: cause.javaClass.simpleName}")
        logIfStopped()
    }

    private fun logIfStopped() {
        val reason = guard.stopped ?: return
        AppLog.log("Previews: no more for this video, $reason")
        changes++
    }

    /** Runs [work], which blocks, and hangs up its request when the coroutine is cancelled meanwhile */
    private suspend fun cancelling(work: () -> Unit): Result<Unit> = coroutineScope {
        net?.begin()
        val done = AtomicBoolean()
        val watcher = launch(Dispatchers.Unconfined) {
            try {
                awaitCancellation()
            } finally {
                if (!done.get()) net?.cancel()
            }
        }
        runCatching(work).also {
            done.set(true)
            watcher.cancel()
        }
    }

    private fun find(timeMs: Long) {
        val spot = source!!.spotAt(timeMs)
        val picture = byPlace[spot.id] ?: run {
            guard.asked()
            val clip = spot.load()
            decoder.decode(clip) ?: throw PreviewDecodeFailed()
        }
        // Kept even when the mouse has moved on, the work is done
        byPlace.put(spot.id, picture)
        cache.put(timeMs, picture)
        changes++
    }

    private class PreviewDecodeFailed : Exception("VLC could not decode it")

    companion object {
        /** About 230 KB each */
        private const val MAX_PICTURES = 120
        private const val REST_MS = 200L
        private const val LOCAL_REST_MS = 30L

        /** A picture from further away says nothing about the place the mouse is at */
        private const val NEAR_MS = 60_000L

        /** Hosts that cut off the video when something else is asked for, until the app is started again */
        private val singleConnection = ConcurrentHashMap.newKeySet<String>()

        /** Also for others that ask a host for more than the video, see InsideSubtitles */
        internal fun isLeftAlone(host: String): Boolean = host in singleConnection
        internal fun leaveAlone(host: String) {
            singleConnection += host
        }

        /** Null when there can be no pictures of [link] */
        fun of(link: ExtractorLink, lengthMs: Long): SeekPreviews? {
            if (link.type != ExtractorLinkType.VIDEO && link.type != ExtractorLinkType.M3U8) return null
            if (link.isDownload()) {
                val file = runCatching { File(URI(link.url)) }.getOrNull() ?: return null
                return SeekPreviews(true, lengthMs, PreviewGuard(isLocal = true), VlcPreviewDecoder(), null) {
                    val bytes = FileBytes(file)
                    try {
                        fileSource(bytes, bytes.size, lengthMs)
                    } catch (t: Throwable) {
                        bytes.close()
                        throw t
                    }
                }
            }
            val host = link.url.toHttpUrlOrNull()?.host ?: return null
            if (host in singleConnection) return null
            // The headers and the client the player's proxy uses, so the host sees nothing new
            val net = PreviewFetcher(StreamClients.usual(Use.Playback), HlsPlaylist.requestHeaders(link.headers, link.referer))
            return SeekPreviews(false, lengthMs, PreviewGuard(isLocal = false), VlcPreviewDecoder(), net, host) {
                streamSource(net, link.url, link.type == ExtractorLinkType.M3U8, lengthMs)
            }
        }

        internal fun streamSource(net: PreviewFetcher, url: String, isPlaylist: Boolean, lengthMs: Long): PreviewSource {
            if (isPlaylist || HlsPlaylist.isPlaylist(url, null)) return HlsFrames(net, url)
            val bytes = RangeBytes(net.range(url))
            // Links are not always what the extension says they are
            if (bytes.read(0, 16, ahead = 64 * 1024).toString(Charsets.UTF_8).removePrefix("\uFEFF").startsWith("#EXTM3U")) return HlsFrames(net, url)
            return fileSource(bytes, null, lengthMs)
        }
    }
}

fun ExtractorLink.isDownload(): Boolean = url.startsWith("file:")
