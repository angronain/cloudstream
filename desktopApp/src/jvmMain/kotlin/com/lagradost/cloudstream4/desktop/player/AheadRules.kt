package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.downloads.DownloadRules

/** What is decided about loading ahead, apart from doing it so it can be tested */
internal object AheadRules {
    private const val MB = 1L shl 20

    /**
     * How much of a video is kept in memory on a computer with [physical] bytes of it, of which the app may use [heap].
     * With a file on disk behind it this only has to cover the moments the disk is slow: 128 MB of 16 GB, two minutes of
     * a good picture. When it is all there is, four times that.
     */
    fun memory(physical: Long, heap: Long, isAlone: Boolean): Long {
        val share = if (isAlone) (physical / 32).coerceIn(64 * MB, 512 * MB) else (physical / 128).coerceIn(48 * MB, 192 * MB)
        return minOf(share, heap / 8)
    }

    /**
     * How large the file may be, [chosen] in the settings, with [free] bytes left on the disk and [used] by the file already.
     * Never more than half of what there is above the space downloads leave free too, so they still fit next to it.
     */
    fun disk(chosen: Long, free: Long, used: Long): Long {
        if (free <= 0) return 0
        val room = (free + used - DownloadRules.KEPT_FREE_BYTES) / 2
        return minOf(chosen, room).takeIf { it >= LEAST_DISK } ?: 0
    }

    /** Something else needs the disk now */
    fun mustGiveBack(free: Long): Boolean = free in 1 until DownloadRules.KEPT_FREE_BYTES

    /**
     * What is needed last goes first. Ahead it is the share of the video there is until then, behind three times that:
     * people go back less far than they watch on, so a quarter of the room ends up behind the player.
     */
    fun cost(index: Int, at: Int, count: Int): Double =
        (if (index >= at) index - at else (at - index) * 3).toDouble() / count.coerceAtLeast(1)

    /**
     * If more than usual is loaded ahead. Always in a pause. While it plays only where the host gives less than twice the
     * [need] of the video, in bytes per second: there every second ahead counts, and it never stops for long as it is. A
     * faster one refills the usual amount whenever it has to, all the rest would be for nothing if the user stops watching.
     */
    fun goesFurther(isOn: Boolean, isPaused: Boolean, speed: Double, need: Double): Boolean =
        isOn && (isPaused || speed > 0 && need > 0 && speed < need * 2)

    /** How long to leave a host alone that failed again and again while nobody waits for it */
    fun restMs(rests: Int): Long = (10_000L shl rests.coerceIn(0, 3)).coerceAtMost(60_000L)

    /** After that many it is left alone until the player needs something */
    const val MOST_RESTS = 20

    /**
     * As fast as a segment that is here already may be given to a player that picks the quality by it: as the host is, or
     * nearly what the [next] higher quality needs, whichever is more. So it stays with the quality that was loaded and goes
     * higher only if the host is fast enough. Null is no limit, there is nothing higher.
     */
    fun pace(speed: Double, next: Double?): Double? = when {
        next == null -> null
        speed <= 0 -> null
        else -> maxOf(speed, next * 0.8)
    }

    /**
     * The parts of the seek bar that are loaded, from ranges of a file's bytes. Bytes say little about the time in a video
     * whose scenes differ, but the player is at [playedBytes] when it is at [played], so what touches it is drawn from there.
     */
    fun onBar(ranges: List<LongRange>, size: Long, playedBytes: Long, played: Float): List<ClosedFloatingPointRange<Float>> {
        if (size <= 0) return emptyList()
        val at = playedBytes.coerceIn(0, size).toDouble()
        fun place(byte: Long): Float = when {
            byte <= at -> if (at <= 0) 0.0 else played * (byte / at)
            else -> played + (1 - played) * ((byte - at) / (size - at))
        }.toFloat().coerceIn(0f, 1f)
        return ranges.map { place(it.first)..place(it.last + 1) }
    }

    /** Less is not worth a file */
    private const val LEAST_DISK = 128 * MB
}
