package com.lagradost.cloudstream4.desktop.data

import kotlin.math.abs

/**
 * Finds which show on TMDB a title is, or none when that is not sure. Stricter than [TitleLookup], which takes the best
 * known of several shows with the same name: here a wrong one would announce episodes of something else.
 * Failed requests are exceptions, so they are not taken for a show TMDB does not have.
 */
object ShowLookup {
    suspend fun find(media: MediaEntry, source: TitleLookup.Source = TitleLookup.TmdbSource): Int? {
        val parts = TitleMatch.split(media.name)
        val year = media.year ?: parts.year
        media.imdbId?.takeIf { Regex("""tt\d{5,}""").matches(it) }?.let { imdbId ->
            source.byImdbId(imdbId)?.let { return if (it.movie) null else it.id }
        }
        media.tmdbId?.let { id ->
            // Movies and shows are numbered apart, a movie the extension calls a show would be something else entirely
            val match = source.byId(id, false).first
            if (match.id == id && (TitleMatch.fits(parts.name, year, match) || (year != null && match.year == year))) return id
        }

        val results = source.candidates(parts.name, null, false, false).toMutableList()
        fun sure() = pick(results, media.name, year)
        // The extension's name is often the English one whatever the app's language is
        if (source.isTranslated) results += source.candidates(parts.name, null, false, true)
        // A show nobody knows is far down the results otherwise
        if (year != null && results.none { it.year == year && named(it, media.name, parts) }) results += source.candidates(parts.name, year, false, false)
        sure()?.let { return it }
        // Found by another of its names, like the Japanese one of an anime. Without a year that is a guess
        if (year == null || results.any { named(it, media.name, parts) }) return null
        val likely = results.firstOrNull { it.year != null && TitleMatch.yearFits(year, it.year) } ?: return null
        return likely.id.takeIf { source.otherNames(likely).any { other -> TitleMatch.sameName(other, parts.name) } }
    }

    private fun named(candidate: TitleCandidate, name: String, parts: TitleMatch.Parts) =
        candidate.names.any { TitleMatch.sameName(it, parts.name) || TitleMatch.sameName(it, name) }

    /** The only show of that name, or the only one that also fits the year */
    fun pick(candidates: List<TitleCandidate>, name: String, year: Int?): Int? {
        val parts = TitleMatch.split(name)
        val wantedYear = year ?: parts.year
        val exact = candidates.filter { !it.movie && named(it, name, parts) }
            .filter { parts.country == null || it.countries.isEmpty() || parts.country in it.countries }
            .distinctBy { it.id }
        val only = exact.singleOrNull()
        // The extension's year can be the one of the latest season, but not from before the show
        if (only != null) return only.id.takeIf { wantedYear == null || only.year == null || only.year <= wantedYear + 1 }
        if (wantedYear == null) return null
        return (exact.singleOrNull { it.year == wantedYear } ?: exact.singleOrNull { it.year != null && abs(it.year - wantedYear) <= 1 }
            .takeIf { exact.none { other -> other.year == wantedYear } })?.id
    }
}
