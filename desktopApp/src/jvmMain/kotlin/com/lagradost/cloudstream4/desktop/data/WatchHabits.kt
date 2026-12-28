package com.lagradost.cloudstream4.desktop.data

import java.time.Instant
import java.time.ZoneId

/** How someone watches a show. The history only has its last episode */
data class WatchHabit(
    /** Episodes watched since the app counts them */
    val episodes: Int = 0,
    val first: Long = 0,
    val last: Long = 0,
    /** On how many different days */
    val days: Int = 0,
    /** Hash of the last counted episode, so it is not counted twice */
    val counted: Int? = null,
) {
    /** With an episode playing at [part] of its length, itself when nothing changes */
    fun watching(episodeData: String, part: Double, at: Long, zone: ZoneId): WatchHabit {
        fun day(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
        val isNew = part >= WATCHED && episodeData.hashCode() != counted
        val otherDay = days == 0 || day(last) != day(at)
        if (!isNew && !otherDay) return this
        return WatchHabit(
            episodes + if (isNew) 1 else 0, if (first == 0L) at else first, at, days + if (otherDay) 1 else 0, if (isNew) episodeData.hashCode() else counted,
        )
    }

    companion object {
        /** From here an episode counts, the rest are the credits */
        const val WATCHED = 0.8
    }
}

/** Counts the episodes watched per show, from what the player saves in the history. Only the recommendations use it */
internal object WatchHabits {
    private const val MAX_SHOWS = 300

    /** [habits] with the episode that is playing, null when that changes nothing */
    fun add(habits: Map<String, WatchHabit>, progress: WatchProgress, zone: ZoneId = ZoneId.systemDefault()): Map<String, WatchHabit>? {
        val data = progress.episodeData ?: return null
        val isEpisode = progress.episodeName != null || progress.episode != null
        if (!isEpisode || !Taste.countsAsTaste(progress) || progress.durationMs <= 0) return null
        val before = habits[progress.media.url] ?: WatchHabit()
        val after = before.watching(data, progress.positionMs.toDouble() / progress.durationMs, progress.updatedAt, zone)
        if (after === before) return null
        // The show watched longest ago is dropped first
        val all = habits + (progress.media.url to after)
        return if (all.size <= MAX_SHOWS) all else all - all.minBy { it.value.last }.key
    }
}
