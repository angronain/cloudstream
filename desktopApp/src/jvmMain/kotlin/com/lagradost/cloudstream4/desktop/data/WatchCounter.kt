package com.lagradost.cloudstream4.desktop.data

import java.time.LocalDate

/**
 * Counts how long one video is really watched, from its clock looked at about once a second. Pausing, seeking and
 * waiting for a stream are not watching. It knows no dates: [tick] is given a clock that only runs forward.
 */
class WatchCounter {
    /** [watchedMs] since the last tick, and [finished] once when the video was watched to its end */
    data class Tick(val watchedMs: Long, val finished: Boolean)

    private var lastAt = 0L
    private var lastPosition = -1L
    /** Where it was started or last rewound to, and how much of it was played since */
    private var start = 0L
    private var played = 0L
    private var isFinished = false

    fun tick(nowMs: Long, positionMs: Long, lengthMs: Long, playing: Boolean, rate: Float): Tick {
        if (lastPosition < 0) {
            start = positionMs
            isFinished = isAtEnd(positionMs, lengthMs)
            return anchor(nowMs, positionMs)
        }
        val elapsed = nowMs - lastAt
        val advance = positionMs - lastPosition
        val speed = rate.coerceIn(0.1f, 10f)
        if (advance < 0) {
            // Watching it again from an earlier place counts as a new start
            if (positionMs < start || lengthMs > 0 && positionMs < lengthMs / 2) {
                start = positionMs
                played = 0
                isFinished = false
            }
            return anchor(nowMs, positionMs)
        }
        if (!playing) return anchor(nowMs, positionMs)
        // Its clock moves in steps, and a TV tells it only every few seconds. What comes later than that was a pause for loading
        if (advance == 0L) return if (elapsed > MAX_STEP_MS) anchor(nowMs, positionMs) else Tick(0, false)
        if (elapsed <= 0 || advance > elapsed * speed * 1.5 + 1500) return anchor(nowMs, positionMs)
        played += advance
        val finished = !isFinished && isAtEnd(positionMs, lengthMs) && start + played >= lengthMs * MIN_SEEN
        if (finished) isFinished = true
        anchor(nowMs, positionMs)
        return Tick(minOf(elapsed, (advance / speed).toLong()), finished)
    }

    private fun anchor(nowMs: Long, positionMs: Long): Tick {
        lastAt = nowMs
        lastPosition = positionMs
        return Tick(0, false)
    }

    private fun isAtEnd(positionMs: Long, lengthMs: Long) = lengthMs > 0 && positionMs >= lengthMs * END

    private companion object {
        /** As far in as the player calls an episode watched */
        const val END = 0.9
        /** Someone who jumps to the end has not watched it. What was seen before it was resumed counts as seen */
        const val MIN_SEEN = 0.6
        const val MAX_STEP_MS = 10_000L
    }
}

/** One episode or movie being watched, collects what [WatchCounter] counts by day until it is saved */
class WatchSession(private val title: LoggedTitle, private val episode: String, private val isLive: Boolean = false) {
    private val counter = WatchCounter()
    private val watched = LinkedHashMap<LocalDate, Long>()
    private var finishedOn: LocalDate? = null

    /** [today] is the day of the calendar on the wall, a film over midnight counts for both days */
    fun tick(nowMs: Long, today: LocalDate, positionMs: Long, lengthMs: Long, playing: Boolean, rate: Float) {
        val tick = counter.tick(nowMs, positionMs, lengthMs, playing, rate)
        if (tick.watchedMs > 0) watched.merge(today, tick.watchedMs, Long::plus)
        if (tick.finished && !isLive) finishedOn = today
    }

    val hasFinished: Boolean get() = finishedOn != null
    val isEmpty: Boolean get() = watched.isEmpty() && finishedOn == null

    /** What was counted since the last time, added to [log] */
    fun save(log: WatchLog, device: String, now: Long): WatchLog {
        val days = watched.toMap()
        val end = finishedOn
        watched.clear()
        finishedOn = null
        return (days.keys + listOfNotNull(end)).fold(log) { result, day -> result.add(device, day, title, days[day] ?: 0, episode.takeIf { day == end }, now) }
    }
}
