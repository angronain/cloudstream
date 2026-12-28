package com.lagradost.cloudstream4.desktop.player

/** How much earlier a video goes on after a break, so one finds back into the scene */
object GentleRewind {
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS
    private const val DAY_MS = 24 * HOUR_MS

    /** From this long a break on, how far to go back. The longest first */
    private val steps = listOf(
        5 * DAY_MS to 30_000L,
        2 * DAY_MS to 20_000L,
        DAY_MS to 15_000L,
        6 * HOUR_MS to 10_000L,
        HOUR_MS to 5_000L,
        15 * MINUTE_MS to 3_000L,
    )

    /** Whoever left the player open still has the picture in front of them, a few seconds do */
    private const val LONGEST_AFTER_PAUSE_MS = 5_000L

    /** After [breakMs] without watching. Nothing when the clock was set back meanwhile */
    fun after(breakMs: Long): Long = steps.firstOrNull { breakMs >= it.first }?.second ?: 0

    fun afterPause(pausedMs: Long): Long = after(pausedMs).coerceAtMost(LONGEST_AFTER_PAUSE_MS)

    /** [rewindMs] before [positionMs], but not into the intro that ended at [introEndMs] nor before the start */
    fun from(positionMs: Long, rewindMs: Long, introEndMs: Long? = null): Long {
        val earliest = introEndMs?.coerceIn(0, positionMs.coerceAtLeast(0)) ?: 0
        return (positionMs - rewindMs).coerceAtLeast(earliest).coerceAtMost(positionMs)
    }

    /** What to keep with a place in a video: the end of the intro, if a rewind from there could reach into it */
    fun introEndNear(introEndsMs: List<Long>, positionMs: Long): Long? =
        introEndsMs.filter { it <= positionMs && positionMs - it < steps.first().second }.maxOrNull()
}

/**
 * The breaks of one movie or episode. What was gone back is watched again before anything new is, so until then the
 * place that was reached stays the saved one: opening and closing a video never moves it back.
 */
class Breaks(
    /** Where it was left, 0 if it starts from the beginning */
    leftAtMs: Long,
    rewindMs: Long,
    introEndMs: Long? = null,
) {
    /** Where it goes on */
    val startMs: Long = GentleRewind.from(leftAtMs, rewindMs, introEndMs)

    /** How much earlier than it was left */
    val rewoundMs: Long = leftAtMs - startMs

    /** The person was told about it */
    var isTold = false

    /** What is watched again, null once it was */
    private var again: LongRange? = null
    private var pausedAt: Long? = null

    init {
        if (rewoundMs > 0) again = startMs..leftAtMs
    }

    /** If the video at [positionMs] is still in the part that was seen before the break */
    fun isSeenAlready(positionMs: Long): Boolean {
        val part = again ?: return false
        if (positionMs >= part.last) again = null
        return again != null
    }

    /** Someone who goes further back than the rewind did means to be there */
    fun sought(ms: Long, now: Long) {
        // Whoever jumps somewhere while it is paused wants to go on right there
        if (pausedAt != null) {
            pausedAt = null
            lastWatchedAt = now
        }
        if (again?.let { ms < it.first } == true) again = null
    }

    /** When it was last watched, null while it plays. A player that is left open may be closed much later */
    var lastWatchedAt: Long? = null
        private set

    fun paused(now: Long) {
        pausedAt = now
        lastWatchedAt = now
    }

    /** Goes on at the same place whatever the pause was, as another source does */
    fun forgetPause() {
        pausedAt = null
    }

    /** It plays again at [positionMs]. Where to go back to, null to stay there */
    fun resumed(now: Long, positionMs: Long, introEndMs: Long? = null): Long? {
        val since = pausedAt
        pausedAt = null
        lastWatchedAt = null
        val to = GentleRewind.from(positionMs, GentleRewind.afterPause(now - (since ?: return null)), introEndMs)
        if (to >= positionMs) return null
        // Not seen before this pause but before an earlier break, that place still counts
        again = to..maxOf(positionMs, again?.last ?: 0)
        return to
    }
}
