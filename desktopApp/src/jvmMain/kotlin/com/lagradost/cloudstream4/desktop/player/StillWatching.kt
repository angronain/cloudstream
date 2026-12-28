package com.lagradost.cloudstream4.desktop.player

import kotlin.math.abs

/**
 * Notices when episode after episode starts by itself and nobody seems to be there, so the next one waits.
 * Everything here runs on the UI thread.
 */
class StillWatching(private val now: () -> Long = System::currentTimeMillis) {
    private var lastSignAt = now()
    private var startedByThemselves = 0
    private var pointer: Pair<Int, Int>? = null

    /** Someone pressed a key, clicked, used the media keys or the TV's remote */
    fun sign() {
        lastSignAt = now()
        startedByThemselves = 0
    }

    /** Where the pointer is now. A mouse on a table that shakes moves by a pixel or two, nobody did that */
    fun pointerAt(x: Int, y: Int) {
        val before = pointer
        if (before != null && abs(x - before.first) < MOVED_PX && abs(y - before.second) < MOVED_PX) return
        pointer = x to y
        // Where it is when first looked at says nothing
        if (before != null) sign()
    }

    fun nextStartedByItself() {
        startedByThemselves++
    }

    /** If the next episode waits for an answer */
    fun asks(onTv: Boolean): Boolean = asks(startedByThemselves, now() - lastSignAt, onTv)

    companion object {
        /** The app's own, it goes on counting when the video moves to picture-in-picture */
        val shared = StillWatching()

        const val EPISODES = 3
        const val QUIET_MS = 2 * 3_600_000L
        const val LONG_QUIET_MS = 4 * 3_600_000L
        private const val MOVED_PX = 8

        /**
         * Three episodes that started by themselves and two hours without a sign of anyone, whichever comes later: three
         * episodes alone are only an hour of a sitcom, when people are still awake. After four hours the number does not
         * matter. On a TV it is always four, someone there would have to get up to answer.
         */
        fun asks(startedByThemselves: Int, quietMs: Long, onTv: Boolean): Boolean =
            quietMs >= LONG_QUIET_MS || !onTv && startedByThemselves >= EPISODES && quietMs >= QUIET_MS
    }
}
