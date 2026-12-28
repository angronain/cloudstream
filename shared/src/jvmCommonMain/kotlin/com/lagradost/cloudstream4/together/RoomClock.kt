package com.lagradost.cloudstream4.together

/**
 * How far another clock is ahead of this computer's, narrowed down with every message. The computers' own time of day
 * is never used, it can be minutes off: everyone counts from a start of their own and learns how far apart they are.
 *
 * A message cannot arrive before it was sent, so each one gives a limit. Two that crossed in both directions give two
 * limits, and the real difference is between them. The quickest messages count, so a slow one does no harm.
 */
class RoomClock(private val now: () -> Long) {
    data class Limits(val low: Long, val high: Long) {
        val middle: Long get() = low + (high - low) / 2
        /** The most [middle] can be off */
        val error: Long get() = (high - low + 1) / 2
    }

    private var known: Limits? = null
    private var knownAt = 0L

    /** Null until the first [learn]. Two clocks never run at quite the same speed, so what is known gets less sure. */
    @get:Synchronized
    val limits: Limits?
        get() = known?.let { (low, high) ->
            val drift = (now() - knownAt).coerceAtLeast(0) / DRIFT
            Limits(low - drift, high + drift)
        }

    /** The other clock is ahead by at least [low] and at most [high] */
    @Synchronized
    fun learn(low: Long, high: Long) {
        if (high < low) return
        val before = limits
        val next = before?.let { Limits(maxOf(it.low, low), minOf(it.high, high)) }
        // It was set, or the computer slept: only the new one counts
        known = if (next == null || next.low > next.high) Limits(low, high) else next
        knownAt = now()
    }

    /** From a message sent at [sent] here, that arrived there at [theirArrival], and an answer that left at [theirAnswer] and is here at [arrival] */
    fun learnFromAnswer(sent: Long, theirArrival: Long, theirAnswer: Long, arrival: Long) = learn(theirAnswer - arrival, theirArrival - sent)

    private companion object {
        /** One in ten thousand, more than computers are off */
        const val DRIFT = 10_000L
    }
}
