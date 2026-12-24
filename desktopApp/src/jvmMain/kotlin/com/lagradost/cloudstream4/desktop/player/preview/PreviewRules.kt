package com.lagradost.cloudstream4.desktop.player.preview

import com.lagradost.cloudstream4.desktop.data.SeekPreviewMode
import kotlin.math.abs

/** Pictures are taken this far apart, so the same few serve wherever the mouse goes. Closer together in short videos. */
fun previewStepMs(lengthMs: Long): Long = when {
    lengthMs < 5 * 60_000 -> 2_000
    lengthMs < 20 * 60_000 -> 5_000
    else -> 10_000
}

/** The place on the grid closest to [timeMs], never past the end */
fun previewTime(timeMs: Long, lengthMs: Long): Long {
    val step = previewStepMs(lengthMs)
    val last = (lengthMs - 1).coerceAtLeast(0) / step * step
    return ((timeMs + step / 2) / step * step).coerceIn(0, last)
}

/** If a video may have pictures at all. Without a length there is no telling where the mouse points. */
fun previewsAllowed(mode: SeekPreviewMode, isDownload: Boolean, isLive: Boolean, isCasting: Boolean, lengthMs: Long): Boolean =
    lengthMs > 0 && !isLive && !isCasting && when (mode) {
        SeekPreviewMode.Off -> false
        SeekPreviewMode.Downloads -> isDownload
        SeekPreviewMode.Always -> true
    }

/** The pictures of one video by their time, the ones not looked at for longest are dropped first */
class PreviewCache<T : Any>(private val max: Int) {
    private val pictures = object : LinkedHashMap<Long, T>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, T>) = size > max
    }

    @Synchronized
    fun put(timeMs: Long, picture: T) {
        pictures[timeMs] = picture
    }

    @Synchronized
    operator fun get(timeMs: Long): T? = pictures[timeMs]

    /** The picture closest to [timeMs], null when that one is more than [withinMs] away */
    @Synchronized
    fun nearest(timeMs: Long, withinMs: Long): T? =
        pictures.keys.minByOrNull { abs(it - timeMs) }?.takeIf { abs(it - timeMs) <= withinMs }?.let { pictures[it] }

    val size: Int @Synchronized get() = pictures.size
}

/**
 * Decides when pictures of a stream may be asked for. The stream that plays comes first: nothing is asked for until it runs
 * well, and pictures stop for this video as soon as the host seems to mind them.
 */
class PreviewGuard(private val isLocal: Boolean, private val now: () -> Long = System::currentTimeMillis) {
    /** Why there are no more pictures of this video, null as long as there are */
    @Volatile
    var stopped: String? = null
        private set

    private var failures = 0
    private var playedMs = 0L
    private var timeMs = -1L
    private var isBuffering = true

    /** Something else reads the stream next to the player, as syncing subtitles does */
    @Volatile
    var isBusy = false
    private var steadySince = 0L
    private var soughtAt = NEVER
    private var askedAt = NEVER
    private var frozenAt = -1L
    private var frozenSince = 0L
    private var isCut = false

    /** The player's clock moved */
    @Synchronized
    fun time(ms: Long) {
        if (timeMs >= 0) {
            val passed = ms - timeMs
            // The clock of some streams steps back a little now and then
            if (abs(passed) <= JUMP_MS) playedMs += passed.coerceAtLeast(0) else sought()
        }
        timeMs = ms
    }

    private fun sought() {
        soughtAt = now()
        steadySince = now()
    }

    @Synchronized
    fun buffering(on: Boolean) {
        if (on == isBuffering) return
        isBuffering = on
        steadySince = now()
        // Moving in the video always buffers. Stalling just after a picture was asked for may be the host cutting the
        // player off for it, and that is not risked twice.
        if (on && !isLocal && now() - askedAt < STALL_MS && now() - soughtAt > STALL_MS) stop("the video stalled after one")
    }

    @get:Synchronized
    val mayAsk: Boolean
        get() = stopped == null && (isLocal || !isBusy && !isBuffering && playedMs >= PLAYED_MS && now() - steadySince >= STEADY_MS)

    /** Something is being asked for right now */
    @Synchronized
    fun asked() {
        askedAt = now()
    }

    @Synchronized
    fun worked() {
        failures = 0
    }

    /** Two failures in a row are enough to give up */
    @Synchronized
    fun failed(cause: Throwable?) {
        when (cause) {
            is PreviewRefused -> stop("the host answered ${cause.message}")
            is PreviewUnsupported -> stop(cause.message.orEmpty())
            else -> if (++failures >= MAX_FAILURES) stop(cause?.message ?: "they could not be decoded")
        }
    }

    /** The mouse moved on before the answer came. A host this slow would never be noticed otherwise. */
    @Synchronized
    fun abandoned(afterMs: Long) {
        if (afterMs >= SLOW_MS) failed(PreviewSlow())
    }

    /**
     * If the host probably cut off the video for a picture, which only shows once VLC has played what it had loaded ahead:
     * the video ends too early, or its clock stands still. Called every second, [isRunning] unless the user paused.
     */
    @Synchronized
    fun cutOff(timeMs: Long, lengthMs: Long, isRunning: Boolean, hasFinished: Boolean): Boolean {
        val now = now()
        if (timeMs != frozenAt || !isRunning) {
            frozenAt = timeMs
            frozenSince = now
        }
        if (isLocal || isCut || now - askedAt > LOADED_AHEAD_MS || lengthMs - timeMs < END_MS) return false
        val stands = now - frozenSince >= (if (isBuffering) FROZEN_BUFFERING_MS else FROZEN_MS) && now - soughtAt >= FROZEN_BUFFERING_MS
        if (!hasFinished && !stands) return false
        isCut = true
        stop("the host cut off the video for one")
        return true
    }

    private fun stop(reason: String) {
        if (stopped == null) stopped = reason
    }

    private class PreviewSlow : Exception("the host is too slow")

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
        const val MAX_FAILURES = 2
        const val PLAYED_MS = 5_000L
        const val STEADY_MS = 2_000L
        const val JUMP_MS = 3_000L
        const val STALL_MS = 10_000L
        const val SLOW_MS = 3_000L
        const val END_MS = 30_000L
        const val FROZEN_MS = 5_000L
        /** Shorter than the time after which the player gives up on a link */
        const val FROZEN_BUFFERING_MS = 12_000L
        const val LOADED_AHEAD_MS = 5 * 60_000L
    }
}
