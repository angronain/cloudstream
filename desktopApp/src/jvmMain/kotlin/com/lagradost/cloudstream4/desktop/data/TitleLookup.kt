package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** What the subtitle sites need to know to find a title and not another one of the same name */
data class TitleInfo(
    val name: String,
    /** The year a movie came out or a show started, null when it is not sure */
    val year: Int? = null,
    val imdbId: String? = null,
    val country: String? = null,
    /** The language it was made in, as TMDB says it */
    val language: String? = null,
) {
    fun query(language: String, season: Int?, episode: Int?) = SubtitleQuery(name, language, season, episode, year, imdbId, country)
}

/** Finds the IMDb id of what is playing: the extension's own when it gives one, else TMDB's for the name and year */
object TitleLookup {
    /** TMDB as the lookup needs it, so it can be tested without the network */
    interface Source {
        suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean): List<TitleCandidate>
        suspend fun otherNames(candidate: TitleCandidate): List<String>
        suspend fun byImdbId(imdbId: String): TitleCandidate?
        suspend fun byId(id: Int, movie: Boolean): Pair<TitleCandidate, String?>
        suspend fun imdbId(candidate: TitleCandidate): String?
        val isTranslated: Boolean
    }

    internal object TmdbSource : Source {
        override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean) = Tmdb.candidates(name, year, movie, english)
        override suspend fun otherNames(candidate: TitleCandidate) = Tmdb.otherNames(candidate)
        override suspend fun byImdbId(imdbId: String) = Tmdb.byImdbId(imdbId)
        override suspend fun byId(id: Int, movie: Boolean) = Tmdb.byId(id, movie)
        override suspend fun imdbId(candidate: TitleCandidate) = Tmdb.imdbId(candidate.id, candidate.movie)
        override val isTranslated get() = Tmdb.isTranslated
    }

    private val found = ConcurrentHashMap<List<Any?>, TitleInfo>()

    suspend fun find(media: MediaEntry): TitleInfo {
        val key = listOf(media.name, media.type, media.year, media.imdbId, media.tmdbId)
        return found[key] ?: find(media, TmdbSource).also { if (it.imdbId != null) found[key] = it }
    }

    suspend fun find(media: MediaEntry, source: Source): TitleInfo {
        val parts = TitleMatch.split(media.name)
        val year = media.year ?: parts.year
        val movie = when (media.type) {
            TvType.Movie, TvType.AnimeMovie, TvType.Documentary, TvType.Torrent -> true
            null, TvType.Others -> null
            else -> false
        }
        // An extension's year for a show can be the latest season's, it is only sure for movies
        val unknown = TitleInfo(parts.name, year.takeIf { movie == true || media.year == null }, country = parts.country)
        fun info(match: TitleCandidate, imdbId: String?) =
            TitleInfo(parts.name, match.year ?: unknown.year, imdbId, match.countries.firstOrNull() ?: parts.country, match.language)

        media.imdbId?.takeIf { Regex("""tt\d{5,}""").matches(it) }?.let { imdbId ->
            return attempt { source.byImdbId(imdbId) }?.let { info(it, imdbId) } ?: unknown.copy(imdbId = imdbId)
        }
        if (media.tmdbId != null && movie != null) {
            // Movies and shows are numbered apart, a movie the extension calls a show would be something else entirely
            attempt { source.byId(media.tmdbId, movie) }
                ?.takeIf { (match, _) -> TitleMatch.fits(parts.name, year, match) || (year != null && match.year == year) }
                ?.let { (match, imdbId) -> return info(match, imdbId) }
        }
        val match = attempt { search(parts, year, movie, source) } ?: return unknown
        return info(match, attempt { source.imdbId(match) })
    }

    private suspend fun search(parts: TitleMatch.Parts, year: Int?, movie: Boolean?, source: Source): TitleCandidate? {
        suspend fun matching(year: Int?, filterYear: Int?, english: Boolean): Pair<TitleCandidate?, List<TitleCandidate>> {
            val results = source.candidates(parts.name, filterYear, movie, english)
            return TitleMatch.pick(results, parts.name, year, parts.country) to results
        }
        // With the year first, a remake nobody knows is far down the results otherwise
        val (match, first) = matching(year, year, false)
        if (match != null) return match
        // The year can be off by one, or a season's
        val results = if (year == null) first else matching(year, null, false).let { (match, results) -> match?.let { return it }; first + results }
        // The extension's name is often the English one whatever the app's language is
        if (source.isTranslated) matching(year, null, true).first?.let { return it }
        // Found by another of its names, like the Japanese one of an anime
        val likely = results.firstOrNull { TitleMatch.yearFits(year, it.year) } ?: return null
        return likely.takeIf { source.otherNames(it).any { other -> TitleMatch.sameName(other, parts.name) } }
    }

    private suspend fun <T> attempt(request: suspend () -> T): T? = try {
        request()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        logError(t)
        null
    }
}
