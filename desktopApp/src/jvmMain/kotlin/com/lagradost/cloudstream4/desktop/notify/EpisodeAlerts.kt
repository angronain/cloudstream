package com.lagradost.cloudstream4.desktop.notify

import com.lagradost.cloudstream4.desktop.data.EpisodeCheck
import com.lagradost.cloudstream4.desktop.data.tr

/** What a check found on the page of a show */
data class SeenEpisodes(
    val count: Int,
    /** Which dub was counted, the others can have more or fewer episodes */
    val dub: String? = null,
    /** How many come after the last watched one, null when that one is not in the list */
    val afterLastWatched: Int? = null,
)

/** A show to tell the user about */
data class EpisodeAlert(val url: String, val name: String, val count: Int)

/** Decides which episodes are worth a notification: each only once, and none on the first check of a show */
object EpisodeAlerts {
    /** More shows than this get a single notification together */
    const val MAX_SEPARATE = 3
    private const val NAMES_IN_SUMMARY = 3

    /** Up to which count the episodes of a show are known, null when there is nothing to compare with yet */
    private fun known(previous: EpisodeCheck?, seen: SeenEpisodes): Int? = when {
        previous == null -> null
        previous.dub != null && seen.dub != null && previous.dub != seen.dub -> null
        // No episodes at all is a site that did not answer properly, everything would be new after it
        else -> (previous.alertedCount ?: previous.count).takeIf { it > 0 }
    }

    /** How many episodes to notify about, [watchedAt] is when the user last watched the show */
    fun newEpisodes(previous: EpisodeCheck?, seen: SeenEpisodes, watchedAt: Long): Int {
        val known = known(previous, seen) ?: return 0
        val added = (seen.count - known).coerceAtLeast(0)
        // Someone who watched since the last check may have seen the new ones already
        val unseen = seen.afterLastWatched?.takeIf { previous != null && watchedAt > previous.checkedAt } ?: added
        return minOf(added, unseen)
    }

    /**
     * The count the next check compares with. It never goes down for the same dub: a site that lists fewer episodes
     * for a day would make the same ones new again.
     */
    fun alertedCount(previous: EpisodeCheck?, seen: SeenEpisodes): Int = maxOf(known(previous, seen) ?: 0, seen.count)

    /** One notification per show, or one for all of them when there are many */
    fun notifications(alerts: List<EpisodeAlert>): List<AppNotification> {
        // The same show can be in the history from several extensions
        val shows = alerts.filter { it.count > 0 }.groupBy { it.name.trim().lowercase() }.values
            .map { same -> same.first().copy(count = same.maxOf { it.count }) }
        if (shows.size <= MAX_SEPARATE) return shows.map {
            val text = if (it.count == 1) tr("1 new episode") else tr("{0} new episodes", it.count)
            AppNotification("episodes:" + it.url, it.name, text, it.url)
        }
        val names = shows.take(NAMES_IN_SUMMARY).joinToString(", ") { it.name }
        return listOf(
            AppNotification("episodes", tr("{0} shows have new episodes", shows.size), tr("{0} and {1} more", names, shows.size - NAMES_IN_SUMMARY))
        )
    }
}
