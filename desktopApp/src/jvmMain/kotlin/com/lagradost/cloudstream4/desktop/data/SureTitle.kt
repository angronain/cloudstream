package com.lagradost.cloudstream4.desktop.data

import kotlin.math.abs

/** A title of TMDB, movies and shows are numbered apart there */
data class TmdbRef(val id: Int, val movie: Boolean) {
    val path: String get() = (if (movie) "movie/" else "tv/") + id
    val key: String get() = (if (movie) "movie:" else "tv:") + id
}

/**
 * Finds which title of TMDB something is, or none when that is not sure. For what must never be about another title of
 * the same name, as its trailer. Failed requests are exceptions, so they are not taken for a title TMDB does not have.
 */
object SureTitle {
    suspend fun find(title: RatedTitle, source: TitleLookup.Source = TitleLookup.TmdbSource): TmdbRef? {
        // A title of TMDB itself
        if (title.apiName == null && title.tmdbId != null && title.movie != null) return TmdbRef(title.tmdbId, title.movie)
        val parts = TitleMatch.split(title.name)
        val year = title.year ?: parts.year
        title.imdbId?.takeIf { Regex("""tt\d{5,}""").matches(it) }?.let { imdbId ->
            source.byImdbId(imdbId)?.let { return TmdbRef(it.id, it.movie) }
        }
        if (title.tmdbId != null && title.movie != null) {
            // Movies and shows are numbered apart, a movie the extension calls a show would be something else entirely
            val match = source.byId(title.tmdbId, title.movie).first
            if (match.id == title.tmdbId && (TitleMatch.fits(parts.name, year, match) || (year != null && match.year == year))) return TmdbRef(match.id, match.movie)
        }
        if (title.movie == false) {
            return ShowLookup.find(MediaEntry(title.name, "", "", year = title.year), source)?.let { TmdbRef(it, false) }
        }

        // With the year first, a remake nobody knows is far down the results otherwise
        val results = source.candidates(parts.name, year.takeIf { title.movie == true }, title.movie, false).toMutableList()
        fun sure() = pick(results, title.name, year, title.movie)?.let { TmdbRef(it.id, it.movie) }
        sure()?.let { return it }
        if (year != null && title.movie == true) results += source.candidates(parts.name, null, true, false)
        // The extension's name is often the English one whatever the app's language is
        if (source.isTranslated) results += source.candidates(parts.name, year.takeIf { title.movie == true }, title.movie, true)
        sure()?.let { return it }
        // Found by another of its names, like the Japanese one of an anime. Without a year that is a guess
        if (year == null || results.any { named(it, title.name, parts) }) return null
        val likely = results.firstOrNull { it.year != null && abs(it.year - year) <= 1 } ?: return null
        return TmdbRef(likely.id, likely.movie).takeIf { source.otherNames(likely).any { other -> TitleMatch.sameName(other, parts.name) } }
    }

    private fun named(candidate: TitleCandidate, name: String, parts: TitleMatch.Parts) =
        candidate.names.any { TitleMatch.sameName(it, parts.name) || TitleMatch.sameName(it, name) }

    /**
     * The only one of that very name, and of that [year] when it is known. TMDB also lists short films of the same name
     * and year that nobody has seen, next to a well known one they do not count.
     */
    internal fun pick(candidates: List<TitleCandidate>, name: String, year: Int?, movie: Boolean?): TitleCandidate? {
        val parts = TitleMatch.split(name)
        val exact = candidates.distinctBy { it.movie to it.id }
            .filter { (movie == null || it.movie == movie) && named(it, name, parts) }
            .filter { parts.country == null || it.countries.isEmpty() || parts.country in it.countries }
        if (year == null) return exact.singleOrNull()
        // The year can be off by one between sites
        val fitting = exact.filter { it.year == year }.ifEmpty { exact.filter { it.year != null && abs(it.year - year) <= 1 } }
        if (fitting.size <= 1) return fitting.singleOrNull()
        val (best, second) = fitting.sortedByDescending { it.votes }
        return best.takeIf { it.votes >= KNOWN_VOTES && second.votes * 50 <= it.votes }
    }

    private const val KNOWN_VOTES = 200
}
