package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.lagradost.cloudstream3.TvType
import java.security.MessageDigest
import java.time.LocalDate

/** A title in the [WatchLog], kept there because the history forgets titles */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class LoggedTitle(
    val name: String,
    val url: String,
    val apiName: String,
    val type: TvType? = null,
    /** Null when the extension did not say */
    val movie: Boolean? = null,
    val posterUrl: String? = null,
    val year: Int? = null,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
) {
    fun toMedia() = MediaEntry(name, url, apiName, posterUrl, type, year = year, imdbId = imdbId, tmdbId = tmdbId)

    companion object {
        fun of(media: MediaEntry, movie: Boolean?) = LoggedTitle(
            media.name, media.url, media.apiName, media.type, movie, media.posterUrl?.takeIf { it.length < 500 }, media.year, media.imdbId, media.tmdbId,
        )
    }
}

/** What was watched of one title on one day */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class Watched(
    /** Time spent watching, at double speed an hour of video is half an hour */
    val ms: Long = 0,
    /** Epoch milliseconds of when it began, tells it from what was deleted before */
    val at: Long = 0,
    /** The episodes that were finished, see [WatchLog.episodeKey] */
    val done: Set<String> = emptySet(),
)

/** What was watched on one computer. Only that one adds to it, so two of them never count the same hour twice */
data class DeviceLog(
    /** When it began to count, epoch milliseconds */
    val since: Long,
    /** By day, the day of the computer's calendar at that moment, counted from 1970, and then by title */
    val days: Map<Long, Map<String, Watched>> = emptyMap(),
    /** Before this day there is one entry per month, on its first day */
    val monthsBefore: Long = 0,
    /** Before this day nothing is kept anymore */
    val droppedBefore: Long = 0,
) {
    @get:JsonIgnore
    val size: Int get() = days.values.sumOf { it.size }
}

/**
 * How long which title was watched on which day, for the statistics of a profile. Positions and the history do not know
 * that: they have no dates of the past and a video that was skipped through looks like one that was watched.
 */
data class WatchLog(
    val devices: Map<String, DeviceLog> = emptyMap(),
    /** By [titleId] */
    val titles: Map<String, LoggedTitle> = emptyMap(),
    /** Episodes and movies that were finished before it began to count, no one knows when */
    val before: Int = 0,
    /** When titles, or with [ALL] everything, were deleted from it */
    val removed: Map<String, Long> = emptyMap(),
    /** The last year whose recap was opened or put away */
    val recapSeen: Int = 0,
) {
    /** Adds [ms] of watching [title] on [day], and [done] if an episode was finished with it */
    fun add(device: String, day: LocalDate, title: LoggedTitle, ms: Long, done: String?, now: Long): WatchLog {
        val id = titleId(title.url)
        val log = devices[device] ?: DeviceLog(now)
        val epochDay = day.toEpochDay()
        val onDay = log.days[epochDay].orEmpty()
        // After a clock was set back this could otherwise count as deleted right away
        val began = onDay[id]?.at ?: maxOf(now, removedAt(id) + 1)
        val previous = onDay[id] ?: Watched(at = began)
        val next = previous.copy(ms = previous.ms + ms, done = if (done != null) previous.done + done else previous.done)
        val entries = log.copy(days = log.days + (epochDay to (onDay + (id to next))))
        // What is new about the title, but not its ids gone again: not every way to open it knows them
        val known = titles[id]
        val described = if (known == null) title else title.copy(
            movie = title.movie ?: known.movie, posterUrl = title.posterUrl ?: known.posterUrl, year = title.year ?: known.year,
            imdbId = title.imdbId ?: known.imdbId, tmdbId = title.tmdbId ?: known.tmdbId,
        )
        val result = copy(devices = devices + (device to entries), titles = if (described == known) titles else titles + (id to described))
        return if (entries.size > MAX_ENTRIES) result.trimmed() else result
    }

    private fun removedAt(id: String) = maxOf(removed[id] ?: 0, removed[ALL] ?: 0)

    /** Deletes what was counted for the titles [ids], it counts again when they are watched again */
    fun remove(ids: Collection<String>, now: Long): WatchLog = copy(removed = (removed + ids.associateWith { now }).newest()).cleaned()

    fun clear(now: Long): WatchLog = copy(
        devices = devices.mapValues { DeviceLog(now) }, titles = emptyMap(), before = 0, removed = mapOf(ALL to now),
    )

    /** Both together. It counts the same in either order and however often it is done */
    fun merge(other: WatchLog): WatchLog {
        if (other == this) return this
        val allRemoved = (removed.keys + other.removed.keys).associateWith { maxOf(removed[it] ?: 0, other.removed[it] ?: 0) }.newest()
        val cleared = allRemoved[ALL] ?: 0
        // Before they are put together: what was deleted here and watched again since would get its old time back
        val here = devices.without(allRemoved)
        val there = other.devices.without(allRemoved)
        val merged = (here.keys + there.keys).associateWith { device ->
            val mine = here[device]
            val theirs = there[device]
            if (mine == null || theirs == null) (mine ?: theirs)!! else merge(mine, theirs)
        }
        return WatchLog(
            merged.mapValues { (_, log) -> log.copy(since = maxOf(log.since, cleared)) },
            other.titles + titles,
            // Deleting everything also deletes this, it is not known of when it is
            listOf(this, other).filter { (it.removed[ALL] ?: 0) == cleared }.maxOf { it.before },
            allRemoved,
            maxOf(recapSeen, other.recapSeen),
        ).cleaned()
    }

    private fun merge(a: DeviceLog, b: DeviceLog): DeviceLog {
        val months = maxOf(a.monthsBefore, b.monthsBefore)
        val dropped = maxOf(a.droppedBefore, b.droppedBefore)
        // The same way first, a month would be added to its own days otherwise
        val x = a.byMonth(months).days
        val y = b.byMonth(months).days
        val days = (x.keys + y.keys).filter { it >= dropped }.associateWith { day ->
            val one = x[day].orEmpty()
            val two = y[day].orEmpty()
            (one.keys + two.keys).associateWith { id ->
                val p = one[id]
                val q = two[id]
                // Not added up: they are the same computer's, one from earlier than the other
                if (p == null || q == null) (p ?: q)!! else Watched(maxOf(p.ms, q.ms), maxOf(p.at, q.at), p.done + q.done)
            }
        }
        return DeviceLog(minOf(a.since, b.since), days, months, dropped)
    }

    /** Without what was deleted and the titles nothing is about anymore */
    private fun cleaned(): WatchLog {
        val left = devices.without(removed)
        val used = left.values.flatMapTo(HashSet()) { log -> log.days.values.flatMap { it.keys } }
        return copy(devices = left, titles = titles.filterKeys { it in used }).let { if (left.values.any { log -> log.size > MAX_ENTRIES }) it.trimmed() else it }
    }

    /** Old days become months, and when even that is too much the oldest are dropped. Years of watching stay under a megabyte */
    private fun trimmed(): WatchLog = copy(devices = devices.mapValues { (_, log) -> log.trimmed() })

    companion object {
        const val ALL = "*"
        /** Per computer */
        internal const val MAX_ENTRIES = 4000
        /** Some room, so it is not done again with every new entry */
        private const val TRIMMED_ENTRIES = 3000
        private const val MAX_REMOVED = 500

        private fun Map<String, Long>.newest(): Map<String, Long> {
            val all = this[ALL] ?: 0
            // Everything was deleted after these
            val open = filter { (id, at) -> id == ALL || at > all }
            return if (open.size <= MAX_REMOVED) open else open.entries.sortedByDescending { if (it.key == ALL) Long.MAX_VALUE else it.value }.take(MAX_REMOVED).associate { it.toPair() }
        }

        private fun Map<String, DeviceLog>.without(removed: Map<String, Long>): Map<String, DeviceLog> = if (removed.isEmpty()) this else mapValues { (_, log) ->
            log.copy(days = log.days.mapValues { (_, titles) -> titles.filter { (id, watched) -> watched.at > maxOf(removed[id] ?: 0, removed[ALL] ?: 0) } }.filterValues { it.isNotEmpty() })
        }

        private fun DeviceLog.byMonth(before: Long): DeviceLog {
            if (before <= monthsBefore) return this
            val (old, recent) = days.entries.partition { it.key < before }
            val months = old.groupBy { LocalDate.ofEpochDay(it.key).withDayOfMonth(1).toEpochDay() }.mapValues { (_, days) ->
                val month = HashMap<String, Watched>()
                days.forEach { (_, titles) ->
                    titles.forEach { (id, more) ->
                        val sum = month[id]
                        month[id] = if (sum == null) more else Watched(sum.ms + more.ms, maxOf(sum.at, more.at), sum.done + more.done)
                    }
                }
                month
            }
            return copy(days = months + recent.associate { it.toPair() }, monthsBefore = before)
        }

        private fun DeviceLog.trimmed(): DeviceLog {
            var log = this
            val newest = days.keys.maxOrNull() ?: return this
            val lastMonth = LocalDate.ofEpochDay(newest).withDayOfMonth(1)
            var month = LocalDate.ofEpochDay(days.keys.min()).withDayOfMonth(1)
            while (log.size > TRIMMED_ENTRIES && month < lastMonth) {
                month = month.plusMonths(1)
                log = log.byMonth(month.toEpochDay())
            }
            while (log.size > TRIMMED_ENTRIES && log.days.size > 1) {
                val oldest = log.days.keys.min()
                log = log.copy(days = log.days - oldest, droppedBefore = oldest + 1)
            }
            return log
        }

        private fun hash(text: String, bytes: Int) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).take(bytes).joinToString("") { "%02x".format(it) }

        /** Short, there are thousands of them */
        fun titleId(url: String): String = hash(url, 6)

        /** "1x3" for an episode, so it is the same one from another extension, "" for a movie */
        fun episodeKey(data: String, season: Int?, episode: Int?, movie: Boolean): String = when {
            movie -> ""
            episode != null -> "${season ?: 1}x$episode"
            else -> hash(data, 4)
        }
    }
}
