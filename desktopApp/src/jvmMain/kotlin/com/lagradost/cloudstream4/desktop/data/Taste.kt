package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.TvType
import kotlin.math.abs
import kotlin.math.pow

/** Everything a profile rated, watched or saved, as the recommendations read it */
data class TasteLibrary(
    val ratings: List<Rating> = emptyList(),
    val history: List<WatchProgress> = emptyList(),
    val imported: List<ImportedRating> = emptyList(),
    val bookmarks: List<MediaEntry> = emptyList(),
    val watchLists: Map<String, WatchList> = emptyMap(),
    /** TMDB keys like "movie:1" */
    val dismissed: Set<String> = emptySet(),
    /** How many episodes the shows have, by url */
    val episodeCounts: Map<String, Int> = emptyMap(),
    /** How shows were watched, by url, for what was watched since the app keeps it */
    val habits: Map<String, WatchHabit> = emptyMap(),
) {
    /**
     * Changes when an opinion does, not with every second that is played: a movie counts once it is finished, a show after a few more
     * episodes. The same after a restart, unlike the hash of an enum.
     */
    fun fingerprint(): Int = listOf(
        ratings.map { listOf(it.media.url, it.media.name, it.stars, it.opinion?.name).hashCode() }.sorted(),
        history.map { progress ->
            val watched = Taste.episodesWatched(progress, habits[progress.media.url])
            listOf(progress.media.url, if (progress.episode == null) watched >= 0.85 else STEPS.count { watched >= it }).hashCode()
        }.sorted(),
        imported.map { listOf(it.key, it.stars, it.liked).hashCode() }.sorted(),
        bookmarks.map { listOf(it.url, watchLists[it.url]?.name).hashCode() }.sorted(),
    ).hashCode()

    private companion object {
        val STEPS = listOf(0.8, 2.8, 5.8, 11.8)
    }
}

/** What the user thinks of one title */
data class Opinion(
    val name: String,
    val year: Int?,
    /** Null when the extension does not say */
    val movie: Boolean?,
    val tmdbId: Int? = null,
    /** Above 0 if they liked it, about 1 for a movie watched to the end. Below 0 if not */
    val value: Double,
    /** [value], less for older opinions */
    val weight: Double,
    val at: Long? = null,
    /** False if it is only on a list */
    val watched: Boolean = true,
    /** From this app, not imported */
    val own: Boolean = true,
    /** A movie seen to the end, or a show followed for a while */
    val finished: Boolean = false,
    /** How much it counts next to the others, see [Taste.balance] */
    val mass: Double = 1.0,
) {
    /** What it is looked up and remembered by */
    val key: String get() = "${TitleMatch.key(name).ifEmpty { name.lowercase() }}|${year ?: ""}|${movie ?: ""}"
}

/** Finds a title by its name and year. Remakes have the same name, so the name alone is only enough when a year is not known */
class TitleIndex<T : Any> {
    private class Entry<T>(val year: Int?, val movie: Boolean?, val value: T)

    private val entries = HashMap<String, MutableList<Entry<T>>>()

    fun add(name: String, year: Int?, movie: Boolean?, value: T) {
        val parts = TitleMatch.split(name)
        // Both "Dune (2021)" and "Dune", as TMDB names it
        setOf(TitleMatch.key(name), TitleMatch.key(parts.name)).filter { it.isNotEmpty() }
            .forEach { entries.getOrPut(it) { ArrayList(1) } += Entry(year ?: parts.year, movie, value) }
    }

    fun find(name: String, year: Int?, movie: Boolean?): T? {
        val parts = TitleMatch.split(name)
        val wanted = year ?: parts.year
        return setOf(TitleMatch.key(name), TitleMatch.key(parts.name)).firstNotNullOfOrNull { key ->
            entries[key]?.firstOrNull { same(it.year, it.movie, wanted, movie) }?.value
        }
    }

    private fun same(year: Int?, movie: Boolean?, otherYear: Int?, otherMovie: Boolean?): Boolean =
        // Sites do not agree on whether a miniseries is a movie, so with the same year that does not matter
        if (year != null && otherYear != null) TitleMatch.yearFits(year, otherYear)
        else movie == null || otherMovie == null || movie == otherMovie
}

/** The titles that are never suggested because the user knows them */
class KnownLibrary(library: TasteLibrary, found: Collection<CatalogTitle> = emptyList()) {
    private val keys = HashSet(library.dismissed)
    private val index = TitleIndex<Boolean>()

    /** Years of the titles without a TMDB id, which only their names can tell */
    private val unsureYears = HashSet<Int?>()

    init {
        fun add(media: MediaEntry, year: Int?) {
            val movie = media.type.movieOrNull()
            index.add(media.name, year ?: media.year, movie, true)
            unsureYears += year ?: media.year
            media.tmdbId?.let { id -> if (movie == null) keys += listOf("movie:$id", "tv:$id") else keys += (if (movie) "movie:" else "tv:") + id }
        }
        library.ratings.forEach { add(it.media, it.year) }
        library.history.forEach { add(it.media, null) }
        library.bookmarks.forEach { add(it, null) }
        library.imported.forEach {
            index.add(it.name, it.year, it.movie, true)
            unsureYears += it.year
        }
        found.forEach { title ->
            keys += title.key
            title.names.forEach { index.add(it, title.title.year, title.title.movie, true) }
        }
    }

    fun has(title: CatalogTitle): Boolean = title.key in keys || title.names.any { has(it, title.title) }

    fun has(title: TmdbTitle): Boolean = title.key in keys || has(title.name, title)

    fun has(name: String, title: TmdbTitle): Boolean = index.find(name, title.year, title.movie) != null

    /** Whether something the user knows is from the year of [title], so that its English name is worth asking for */
    fun mayHave(title: TmdbTitle): Boolean =
        title.year == null || null in unsureYears || (-1..1).any { title.year + it in unsureYears }
}

fun TvType?.movieOrNull(): Boolean? = when (this) {
    null, TvType.Others -> null
    TvType.Movie, TvType.AnimeMovie, TvType.Documentary, TvType.Torrent -> true
    else -> false
}

/** Reads the taste of a profile from its library, without the network. Most people never rate anything, so it starts from what they watch */
object Taste {
    private const val DAY_MS = 24.0 * 60 * 60 * 1000
    private const val YEAR_MS = 365 * DAY_MS
    /** An average of few ratings says little about how strict someone is, so this many of a usual one are added */
    private const val USUAL_RATINGS = 8
    private const val USUAL_STARS = 3.25
    /** Shorter than this is a trailer or the clip a host shows in place of a removed video, which older versions saved too */
    private const val SHORTEST_MS = 120_000L

    const val UP = 1.25
    const val LOVE = 2.5
    const val DOWN = -1.6

    fun average(library: TasteLibrary): Double {
        val stars = library.ratings.mapNotNull { it.stars } + library.imported.mapNotNull { it.stars }
        return (stars.sumOf { it.toDouble() } + USUAL_RATINGS * USUAL_STARS) / (stars.size + USUAL_RATINGS)
    }

    /** Channels and music are played too, but say nothing about movies and shows */
    fun countsAsTaste(progress: WatchProgress): Boolean =
        progress.media.type !in setOf(TvType.Live, TvType.Music, TvType.Audio, TvType.AudioBook, TvType.Podcast, TvType.NSFW) &&
            (progress.durationMs == 0L || progress.durationMs >= SHORTEST_MS)

    /**
     * How many episodes of a show were watched, with a part for the one that was left halfway. Before the app counted them only the
     * last one is known: someone at season 3 most likely saw the ones before, but not surely.
     */
    fun episodesWatched(progress: WatchProgress, habit: WatchHabit?): Double {
        val part = if (progress.durationMs <= 0) 1.0 else (progress.positionMs.toDouble() / progress.durationMs).coerceIn(0.0, 1.0)
        val before = ((progress.episode ?: 1) - 1).coerceIn(0, 60) + ((progress.season ?: 1) - 1).coerceIn(0, 12) * 6
        return maxOf(before + if (part >= WatchHabit.WATCHED) 1.0 else part, habit?.episodes?.toDouble() ?: 0.0)
    }

    /**
     * What watching something says, from the position the player saved itself: a title marked as watched by hand does not change it.
     * Leaving early is only held against a title after some weeks, and little: it can have been a bad source or a wrong click.
     */
    fun watchValue(progress: WatchProgress, habit: WatchHabit?, episodeCount: Int?, now: Long): Double {
        val days = (now - progress.updatedAt).coerceAtLeast(0) / DAY_MS
        val part = if (progress.durationMs <= 0) 1.0 else (progress.positionMs.toDouble() / progress.durationMs).coerceIn(0.0, 1.0)
        val isShow = progress.media.type.movieOrNull() == false || progress.episodeName != null || progress.episode != null
        if (!isShow) return when {
            part >= 0.85 -> 1.0
            part >= 0.35 -> if (days < 30) 0.4 + 0.5 * part else 0.25
            days < 21 -> 0.0
            else -> -0.15
        }
        val episodes = episodesWatched(progress, habit)
        if (episodes < 0.5) return if (days < 21) 0.0 else -0.15
        // One or two episodes and then nothing for months is neither
        if (episodes < 2.5 && days > 60) return 0.05
        val known = 0.3 + 0.8 * (1 - 0.5.pow((episodes - 0.5) / 3))
        val caughtUp = if (episodeCount != null && episodeCount >= 4 && episodes >= episodeCount * 0.9) 0.25 else 0.0
        val fast = if (habit != null && habit.days > 0 && habit.episodes >= 4 && habit.episodes >= habit.days * 2) 0.2 else 0.0
        val often = if (habit != null && habit.days >= 5) 0.2 else 0.0
        return known + minOf(0.4, caughtUp + fast + often)
    }

    /** One opinion per title: what the user said about it here, then how they watched it, then their lists, then imported ratings */
    fun opinions(library: TasteLibrary, now: Long): List<Opinion> {
        val average = average(library)
        val opinions = ArrayList<Opinion>()
        val seen = TitleIndex<Boolean>()
        fun add(name: String, year: Int?, movie: Boolean?, tmdbId: Int?, value: Double, at: Long?, watched: Boolean, own: Boolean, finished: Boolean = false) {
            if (name.isBlank() || seen.find(name, year, movie) != null) return
            seen.add(name, year, movie, true)
            val parts = TitleMatch.split(name)
            // Tastes change, but an old favourite still says something
            val years = at?.let { (now - it).coerceAtLeast(0) / YEAR_MS } ?: 2.0
            opinions += Opinion(parts.name, year ?: parts.year, movie, tmdbId, value, value * (0.4 + 0.6 * 0.5.pow(years / 1.5)), at, watched, own, finished)
        }
        // Seeing something to the end is already a choice, so an average rating is still slightly good
        fun stars(stars: Float) = (stars - average + 0.35).coerceIn(-2.2, 2.2)

        val watched = library.history.filter(::countsAsTaste).associateBy { it.media.url }
        fun value(progress: WatchProgress) = watchValue(progress, library.habits[progress.media.url], library.episodeCounts[progress.media.url], now)

        library.ratings.sortedByDescending { it.updatedAt }.forEach { rating ->
            // Stars are finer than a thumb
            val value = rating.stars?.let(::stars) ?: thumbValue(rating) ?: return@forEach
            val finished = watched[rating.media.url]?.let { value(it) >= 0.8 } == true
            add(rating.media.name, rating.year ?: rating.media.year, rating.media.type.movieOrNull(), rating.media.tmdbId, value, rating.updatedAt, true, true, finished)
        }
        watched.values.sortedByDescending { it.updatedAt }.forEach { progress ->
            val media = progress.media
            val value = if (library.watchLists[media.url] == WatchList.Dropped) -0.6 else value(progress)
            val movie = media.type.movieOrNull() ?: if (progress.episode != null || progress.episodeName != null) false else null
            add(media.name, media.year, movie, media.tmdbId, value, progress.updatedAt, true, true, value >= 0.8)
        }
        library.bookmarks.forEach { media ->
            val list = library.watchLists[media.url]
            val value = when (list) {
                WatchList.Dropped -> -0.6
                WatchList.Completed -> 1.0
                WatchList.Watching -> 0.6
                else -> 0.3
            }
            add(media.name, media.year, media.type.movieOrNull(), media.tmdbId, value, null, list == WatchList.Completed || list == WatchList.Watching, true)
        }
        library.imported.forEach { rating ->
            val value = (rating.stars?.let(::stars) ?: if (rating.liked) UP else 0.2) + if (rating.liked && rating.stars != null) 0.5 else 0.0
            add(rating.name, rating.year, rating.movie, null, value, rating.date, true, false)
        }
        return balance(opinions)
    }

    /** Null for a rating that says nothing */
    private fun thumbValue(rating: Rating): Double? = when (rating.opinion) {
        Thumb.Down -> DOWN
        Thumb.Up -> UP
        Thumb.Love -> LOVE
        null -> null
    }

    /**
     * Makes what is watched and rated here count, however much was imported: after n titles it is at least 0.7 * n / (n + 5) of the
     * whole, so a third after 5 titles and more than half after 20, next to 10 ratings or 10 000.
     */
    fun balance(opinions: List<Opinion>): List<Opinion> {
        val own = opinions.filter { it.own }.sumOf { abs(it.value) }
        val imported = opinions.filter { !it.own }.sumOf { abs(it.value) }
        val share = ownShare(opinions)
        if (share == 0.0 || own == 0.0 || imported == 0.0) return opinions
        val most = own * (1 - share) / share
        return if (imported <= most) opinions else opinions.map { if (it.own) it else it.copy(mass = most / imported) }
    }

    /** The least part of everything that what happened in this app counts for */
    fun ownShare(opinions: List<Opinion>): Double = opinions.count { it.own && it.watched && it.value > 0 }.let { 0.7 * it / (it + 5) }

    /** From 0 to 1, how much of the list can come from the taste and not from what is popular. One title does not decide everything */
    fun confidence(opinions: List<Opinion>): Double = opinions.sumOf { it.value.coerceIn(0.0, 1.0) }.let { it / (it + 3) }

    /**
     * How much of what is suggested should be shows. What was watched here counts more than imported ratings, which are often of films
     * only, and whoever watches both always gets some of both. One movie does not mean someone only watches movies, ten nearly do.
     */
    fun showShare(opinions: List<Opinion>): Double {
        fun shows(of: List<Opinion>): Double = (of.count { it.movie == false } + 1.0) / (of.size + 2)
        val watched = opinions.filter { it.watched && it.movie != null }.ifEmpty { opinions.filter { it.movie != null } }
        val here = watched.filter { it.own }
        val sure = 0.75 * here.size / (here.size + 3.0)
        val share = sure * shows(here) + (1 - sure) * shows(watched)
        val both = watched.any { it.movie == true } && watched.any { it.movie == false }
        return if (both) share.coerceIn(if (here.any { it.movie == false }) 0.25 else 0.1, 0.75) else share
    }

    /** Stands for all the languages that are not worth a place of their own */
    const val OTHER = ""

    /** Mandarin and Cantonese on TMDB. Who watches one is likely to like the other, but they are not the same */
    private val related = mapOf("zh" to "cn", "cn" to "zh")

    /**
     * The part each original language should have of what is suggested, together 1. Learned from what was liked and never from the
     * language of the app. With few titles it stays near what TMDB has the most of. [chosen] languages get most of it.
     */
    fun languages(rated: List<Pair<Opinion, CatalogTitle>>, chosen: Set<String> = emptySet()): Map<String, Double> {
        val sums = HashMap<String, Double>()
        rated.forEach { (opinion, title) ->
            if (opinion.value > 0 && opinion.watched) sums.merge(title.language ?: return@forEach, opinion.value.coerceAtMost(1.0) * opinion.mass, Double::plus)
        }
        val all = sums.values.sum() + USUAL_TITLES
        sums.merge("en", USUAL_TITLES * 0.75, Double::plus)
        sums.merge(OTHER, USUAL_TITLES * 0.25, Double::plus)
        val shares = HashMap(sums.mapValues { it.value / all })
        related.forEach { (language, other) -> sums[language]?.let { sum ->
            val part = 0.12 * sum / all
            shares.merge(language, -part, Double::plus)
            shares.merge(other, part, Double::plus)
        } }
        if (chosen.isNotEmpty()) {
            val learned = chosen.associateWith { (shares[it] ?: 0.0) + 0.3 / chosen.size }
            val rest = shares.filterKeys { it !in chosen }
            shares.clear()
            learned.forEach { (language, share) -> shares[language] = 0.85 * share / learned.values.sum() }
            rest.forEach { (language, share) -> shares[language] = 0.15 * share / rest.values.sum() }
        }
        val small = shares.filter { it.key != OTHER && it.value < 0.05 }
        return shares - small.keys + (OTHER to (shares[OTHER] ?: 0.0) + small.values.sum())
    }

    /** How many titles it takes to trust their languages as much as what is usual */
    private const val USUAL_TITLES = 1.5
}
