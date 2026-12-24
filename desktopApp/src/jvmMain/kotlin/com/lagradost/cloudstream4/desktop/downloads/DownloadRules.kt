package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.WATCHED_FRACTION

/** A season of a show as its page lists it. Specials are season 0 on most sites, some leave their number out */
data class ShowSeason(val number: Int?, val episodes: List<Playable>)

/** What is decided about downloads, apart from doing it so it can be tested */
object DownloadRules {
    /**
     * The [count] episodes to have ready after the episode [after], in the order the player goes through them and on
     * to the next season. Watched ones are left out. Specials do not lead to a season, nor the other way around.
     */
    fun following(seasons: List<ShowSeason>, after: String, count: Int, watched: (Playable) -> Boolean): List<Playable> {
        val index = seasons.indexOfFirst { season -> season.episodes.any { it.data == after } }
        if (index < 0 || count <= 0) return emptyList()
        val season = seasons[index]
        val rest = season.episodes.drop(season.episodes.indexOfFirst { it.data == after } + 1)
        val later = if (season.isRegular) seasons.drop(index + 1).filter { it.isRegular }.flatMap { it.episodes } else emptyList()
        return (rest + later).filter { it.data != after }.distinctBy { it.data }.filterNot(watched).take(count)
    }

    private val ShowSeason.isRegular get() = (number ?: 0) > 0

    /** Which of [episodes] a season download starts: all but the ones already downloaded, queued or downloading */
    fun missing(episodes: List<Playable>, items: List<DownloadItem>): List<Playable> {
        val status = items.associate { it.id to it.status }
        return episodes.distinctBy { it.data }.filter { status[it.data].let { s -> s == null || s == DownloadStatus.Paused || s == DownloadStatus.Failed } }
    }

    /**
     * Which of [episodes] are downloaded without asking. One the user paused or deleted ([declined]) is left alone,
     * one that failed is tried again after a while.
     */
    fun automatic(episodes: List<Playable>, items: List<DownloadItem>, declined: Set<String>, now: Long): List<Playable> {
        val byId = items.associateBy { it.id }
        return episodes.filter { episode -> byId[episode.data]?.let { retryIsDue(it, now) } ?: (episode.data !in declined) }
    }

    /** Failed automatic downloads wait longer after each failure and are given up on in the end */
    fun retryIsDue(item: DownloadItem, now: Long): Boolean {
        if (!item.automatic || item.status != DownloadStatus.Failed) return false
        val wait = RETRY_HOURS.getOrNull(item.failures - 1) ?: return false
        return now - item.failedAt >= wait * 3_600_000L
    }

    /** What was running when the app closed can be resumed. Automatic ones will be without the user. */
    fun afterRestart(items: List<DownloadItem>): List<DownloadItem> = items.map {
        if (it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Queued) {
            it.copy(status = DownloadStatus.Paused, interrupted = it.automatic)
        } else it
    }

    /** Watched downloads nobody asked for by hand, unless the player has them open */
    fun watched(items: List<DownloadItem>, fraction: (String) -> Float, open: Set<String>): List<DownloadItem> = items.filter {
        it.automatic && it.status == DownloadStatus.Completed && it.id !in open && fraction(it.id) >= WATCHED_FRACTION
    }

    /** About how large one more episode of the show at [mediaUrl] is, from the ones that are there */
    fun expectedBytes(items: List<DownloadItem>, mediaUrl: String): Long {
        val sizes = items.filter { it.status == DownloadStatus.Completed && it.downloadedBytes > 0 }
        val same = sizes.filter { it.media.url == mediaUrl }.ifEmpty { sizes.filter { it.episode != null } }
        return if (same.isEmpty()) TYPICAL_BYTES else same.sumOf { it.downloadedBytes } / same.size
    }

    /** How many of [wanted] more downloads of [each] bytes fit next to what is still to come, 0 or less [free] is not known */
    fun fitting(wanted: Int, each: Long, free: Long, items: List<DownloadItem>): Int {
        if (free <= 0) return wanted
        val coming = items.filter { it.status == DownloadStatus.Queued || it.status == DownloadStatus.Downloading }
            .sumOf { ((if (it.totalBytes > 0) it.totalBytes else each) - it.downloadedBytes).coerceAtLeast(0) }
        val room = free - KEPT_FREE_BYTES - coming
        return if (room <= 0) 0 else (room / each.coerceAtLeast(1)).coerceAtMost(wanted.toLong()).toInt()
    }

    /** Space downloads never use, a full disk breaks far more than downloads */
    const val KEPT_FREE_BYTES = 3L shl 30

    /** On the low side, downloads are only refused when there clearly is no room */
    private const val TYPICAL_BYTES = 300L shl 20
    private val RETRY_HOURS = listOf(1, 6, 24, 72)
}
