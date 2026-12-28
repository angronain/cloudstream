package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import java.io.File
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

/** Counts the episodes watched per show and profile, from what the player saves in the history. Only the recommendations use it */
object WatchHabits {
    private const val MAX_SHOWS = 300
    /** Only what is playing now counts: the history also changes when it is synced or another profile is chosen */
    private const val JUST_NOW_MS = 60_000L

    private val store by lazy { JsonFileStore(File(AppDirs.dataDir, "watching.json")) }

    fun of(profileId: String): Map<String, WatchHabit> = store.get(profileId, emptyMap())

    fun forget(profileId: String) = store.remove(profileId)

    /** Follows the player for as long as the app runs */
    suspend fun follow() = combine(AppData.history, Profiles.active) { history, profile -> history.firstOrNull() to profile.id }
        .conflate().collect { (latest, profileId) ->
            if (latest != null) add(of(profileId), latest, System.currentTimeMillis(), ZoneId.systemDefault())?.let { store.set(profileId, it) }
        }

    /** [habits] with the episode that is playing, null when that changes nothing */
    internal fun add(habits: Map<String, WatchHabit>, latest: WatchProgress, now: Long, zone: ZoneId): Map<String, WatchHabit>? {
        val data = latest.episodeData ?: return null
        val isEpisode = latest.episodeName != null || latest.episode != null
        if (!isEpisode || !Taste.countsAsTaste(latest) || latest.durationMs <= 0 || now - latest.updatedAt !in 0..JUST_NOW_MS) return null
        val before = habits[latest.media.url] ?: WatchHabit()
        val after = before.watching(data, latest.positionMs.toDouble() / latest.durationMs, latest.updatedAt, zone)
        if (after === before) return null
        // The show watched longest ago is dropped first
        val all = habits + (latest.media.url to after)
        return if (all.size <= MAX_SHOWS) all else all - all.minBy { it.value.last }.key
    }
}
