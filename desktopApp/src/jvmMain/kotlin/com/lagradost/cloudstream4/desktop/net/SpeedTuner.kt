package com.lagradost.cloudstream4.desktop.net

/**
 * Finds how many connections are worth having to load one thing. It starts with two and adds one only while all of them
 * together get clearly faster by it: where the host limits the total, or this computer's line is full, more do nothing.
 */
class SpeedTuner(
    /** What was best for the host a moment ago, 0 if that is not known */
    learned: Int = 0,
    private val most: Int = ConnectionBudget.MOST,
) {
    @Volatile
    var target: Int = learned.coerceIn(FIRST, most)
        private set

    /** Bytes per second with the last number that was measured, 0 before that */
    @Volatile
    var speed = 0.0
        private set

    /** True once more connections did not help */
    var isSettled = learned > 0
        private set

    /** The speed with one connection fewer than [target] */
    private var before = 0.0
    private var since = -1L
    private var bytesThen = 0L
    private var isWarm = false
    private var settledAt = -1L

    /**
     * Called a few times a second with all [bytes] loaded so far. Only times in which all [open] connections were busy
     * count, [isHeldBack] is true when something else than the host sets the pace, as a full buffer.
     */
    @Synchronized
    fun tick(now: Long, bytes: Long, open: Int, isHeldBack: Boolean = false): Int {
        if (settledAt < 0) settledAt = now
        if (since < 0 || open != target || isHeldBack) {
            begin(now, bytes)
            return target
        }
        // A new connection needs a moment to get up to speed
        if (!isWarm) {
            if (now - since >= WARM_UP_MS) {
                begin(now, bytes)
                isWarm = true
            }
            return target
        }
        val elapsed = now - since
        if (elapsed < MEASURE_MS) return target
        val measured = (bytes - bytesThen) * 1000.0 / elapsed
        begin(now, bytes)
        isWarm = true
        when {
            isSettled -> {
                speed = measured
                // The host may have more to give by now
                if (now - settledAt >= TRY_AGAIN_MS && target < most) {
                    isSettled = false
                    before = measured
                    change(target + 1)
                }
            }

            before > 0 && measured < before * gain(target) -> {
                change(target - 1)
                settle(now)
            }

            else -> {
                speed = measured
                before = measured
                if (target < most) change(target + 1) else settle(now)
            }
        }
        return target
    }

    /** A connection broke down, so one fewer from now on */
    @Synchronized
    fun lostOne(now: Long) {
        if (target > 1) change(target - 1)
        settle(now)
    }

    private fun begin(now: Long, bytes: Long) {
        since = now
        bytesThen = bytes
        isWarm = false
    }

    private fun change(count: Int) {
        target = count
        since = -1
        isWarm = false
    }

    private fun settle(now: Long) {
        isSettled = true
        settledAt = now
    }

    companion object {
        const val FIRST = 2
        const val WARM_UP_MS = 1_000L
        const val MEASURE_MS = 2_000L
        const val TRY_AGAIN_MS = 60_000L

        /** How much faster [count] connections have to be than one fewer: half of what is possible, and more than chance */
        fun gain(count: Int): Double = maxOf(1.1, 1 + 0.5 / (count - 1).coerceAtLeast(1))
    }
}
