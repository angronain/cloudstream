package com.lagradost.cloudstream4.desktop.data

import kotlin.random.Random

/** What a profile watched to the end, as far as that is known */
class WatchedTitles(
    history: List<WatchProgress> = emptyList(),
    positions: Map<String, Position> = emptyMap(),
    private val watchLists: Map<String, WatchList> = emptyMap(),
    log: WatchLog = WatchLog(),
    ratings: Collection<Rating> = emptyList(),
    imported: Collection<ImportedRating> = emptyList(),
    /** By url */
    episodeCounts: Map<String, Int> = emptyMap(),
) {
    private val urls = HashSet<String>()
    /** The same film can be in a list from one extension and have been watched on another */
    private val names = TitleIndex<Boolean>()

    init {
        fun add(media: MediaEntry, movie: Boolean?, year: Int? = media.year) {
            urls += media.url
            names.add(media.name, year, movie ?: media.type.movieOrNull(), true)
        }
        history.forEach { progress ->
            // Only movies are saved without the name of an episode
            if (progress.episodeName == null && progress.episodeData?.let(positions::get).isWatched()) add(progress.media, true)
        }
        val done = HashMap<String, Set<String>>()
        log.devices.values.forEach { device ->
            device.days.values.forEach { day -> day.forEach { (id, watched) -> if (watched.done.isNotEmpty()) done.merge(id, watched.done, Set<String>::plus) } }
        }
        done.forEach { (id, episodes) ->
            val title = log.titles[id] ?: return@forEach
            val count = episodeCounts[title.url] ?: 0
            if (MOVIE in episodes) add(title.toMedia(), true)
            else if (count > 0 && episodes.size >= count) add(title.toMedia(), false)
        }
        // Nobody gives stars to something they did not see
        ratings.forEach { if (it.stars != null) add(it.media, null, it.year ?: it.media.year) }
        imported.forEach { names.add(it.name, it.year, it.movie, true) }
    }

    private fun Position?.isWatched() = this != null && fraction >= AniList.WATCHED_FRACTION

    /** A show counts once all of its episodes were watched, or when it is in [WatchList.Completed] */
    fun has(media: MediaEntry): Boolean = when (watchLists[media.url]) {
        WatchList.Completed -> true
        else -> media.url in urls || names.find(media.name, media.year, media.type.movieOrNull()) != null
    }

    /** What there is to pick from: not watched, and not given up on either */
    fun toWatch(titles: List<MediaEntry>): List<MediaEntry> = titles.filter { watchLists[it.url] != WatchList.Dropped && !has(it) }

    companion object {
        private val MOVIE = WatchLog.episodeKey("", null, null, movie = true)

        fun of(library: ProfileData) = WatchedTitles(
            library.history.value, library.positions.value, library.watchLists.value, library.watchLog.value, library.ratings.value.values,
            library.importedRatings.value.values, library.episodeChecks.value.mapValues { it.value.count },
        )
    }
}

object OwnListPicks {
    /**
     * The titles of a list that its profile has yet to watch, in its order, none when there is no such list. For whatever
     * else chooses something to watch. An age limit is not applied, whoever shows them does that with [ContentLimit].
     */
    fun toWatch(library: ProfileData, listId: String): List<MediaEntry> =
        library.ownLists.value.list(listId)?.shown()?.let(WatchedTitles.of(library)::toWatch).orEmpty()

    /** One of [titles] by chance. Not one of [before], the ones picked just now, until all had their turn. Null when there is none */
    fun pick(titles: List<MediaEntry>, before: List<String> = emptyList(), random: Random = Random): MediaEntry? {
        val fresh = titles.filter { it.url !in before }
        return (fresh.ifEmpty { titles.filter { it.url != before.lastOrNull() } }.ifEmpty { titles }).randomOrNull(random)
    }
}
