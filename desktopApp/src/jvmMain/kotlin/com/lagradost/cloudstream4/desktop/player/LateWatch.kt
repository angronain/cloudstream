package com.lagradost.cloudstream4.desktop.player

/** What VLC says about the pictures of the open video. [late] ones came too late to be shown, and are left out. */
internal data class PictureCount(
    val width: Int,
    val height: Int,
    val tenBit: Boolean,
    /** 0 if the video does not say it */
    val perSecond: Double,
    val shown: Int,
    val late: Int,
)

/**
 * Tells from VLC's own count if this computer is too slow for a video. A few late pictures are normal, also many at the
 * start or after a jump. So only seconds count in which the video just played, and most of the last ones have to be bad.
 */
internal class LateWatch {
    private class Second(val shown: Int, val late: Int) {
        val isBad: Boolean get() = late > 0 && late >= (shown + late) * BAD
    }

    private val seconds = ArrayDeque<Second>()
    private var last: PictureCount? = null
    private var lastMs = 0L
    private var lastClockMs = 0L
    private var steadyMs = 0L

    /** Pictures per second that came in the seconds looked at, late or not. For videos that do not say how many they have */
    val perSecond: Double get() = if (seconds.isEmpty()) 0.0 else seconds.sumOf { it.shown + it.late }.toDouble() / seconds.size

    /**
     * True once the video is too much. To be asked about once a second, with the clock of the video.
     * [plays] is false while it is paused, waits for the network or nobody sees it.
     */
    fun next(nowMs: Long, clockMs: Long, count: PictureCount?, plays: Boolean, rate: Float = 1f): Boolean {
        val before = last
        val passed = nowMs - lastMs
        val moved = clockMs - lastClockMs
        last = count
        lastMs = nowMs
        lastClockMs = clockMs
        val isSteady = plays && before != null && count != null && passed in 500..3_000 &&
            moved in 1..(passed * rate).toLong() + JUMP_MS && count.shown >= before.shown && count.late >= before.late
        if (!isSteady) {
            seconds.clear()
            steadyMs = 0
            return false
        }
        steadyMs += passed
        if (steadyMs <= SETTLE_MS) return false
        seconds += Second(count!!.shown - before!!.shown, count.late - before.late)
        if (seconds.size > LONG) seconds.removeFirst()
        return isTooMuch(SHORT, share = 0.4, bad = 5, least = 10) || isTooMuch(LONG, share = 0.15, bad = 7, least = 15)
    }

    /** If in the last [size] seconds that [share] was late, in at least that many [bad] ones */
    private fun isTooMuch(size: Int, share: Double, bad: Int, least: Int): Boolean {
        if (seconds.size < size) return false
        val latest = seconds.takeLast(size)
        val late = latest.sumOf { it.late }
        return late >= least && late >= share * latest.sumOf { it.shown + it.late } && latest.count { it.isBad } >= bad
    }

    private companion object {
        /** The share of late pictures of a bad second. One of 24 is late now and then on a computer that keeps up. */
        const val BAD = 0.1
        /** Seconds, for a video that hardly moves and for one that is not smooth */
        const val SHORT = 7
        const val LONG = 10
        const val SETTLE_MS = 3_000L
        /** The clock is told a few times a second, more than that is a jump to another place */
        const val JUMP_MS = 1_500L
    }
}
