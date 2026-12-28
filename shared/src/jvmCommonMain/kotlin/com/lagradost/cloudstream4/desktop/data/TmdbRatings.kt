package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.app
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** TMDB as [TitleAges] needs it, for the Android app. The desktop app has more to ask it and a client of its own. */
class TmdbRatings(
    /** Of the app, like fr or pt-BR */
    private val language: () -> String,
    /** Of the extension with a name, null if it has none */
    private val languageOf: (String) -> String?,
    private val get: suspend (path: String, params: Map<String, String>) -> String = { path, params ->
        app.get("https://api.themoviedb.org/3/$path", params = mapOf("api_key" to "e6333b32409e02a4a6eba6fb7ff866bb") + params).text
    },
) : TitleAges.Source {
    @Serializable
    private data class Result(
        val id: Int = 0,
        val title: String? = null,
        val name: String? = null,
        @SerialName("media_type") val mediaType: String? = null,
        @SerialName("release_date") val releaseDate: String? = null,
        @SerialName("first_air_date") val firstAirDate: String? = null,
        @SerialName("original_title") val originalTitle: String? = null,
        @SerialName("original_name") val originalName: String? = null,
        @SerialName("origin_country") val countries: List<String>? = null,
        @SerialName("vote_count") val votes: Int = 0,
    ) {
        fun toCandidate(movie: Boolean) = TitleCandidate(
            id, movie, listOfNotNull(title ?: name, originalTitle ?: originalName).distinct(),
            (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull(), countries.orEmpty(), votes,
        )
    }

    @Serializable
    private data class Page(val results: List<Result> = emptyList())

    @Serializable
    private data class Name(val title: String = "")

    /** Movies have them in titles, shows in results */
    @Serializable
    private data class Names(val titles: List<Name> = emptyList(), val results: List<Name> = emptyList())

    @Serializable
    private data class Release(val certification: String? = null)

    @Serializable
    private data class Country(
        @SerialName("iso_3166_1") val country: String = "",
        val rating: String? = null,
        @SerialName("release_dates") val releases: List<Release> = emptyList(),
    )

    @Serializable
    private data class Ratings(val id: Int? = null, val results: List<Country> = emptyList())

    @Serializable
    private data class Found(@SerialName("movie_results") val movies: List<Result> = emptyList(), @SerialName("tv_results") val shows: List<Result> = emptyList())

    private fun kind(movie: Boolean) = if (movie) "movie" else "tv"

    override suspend fun candidates(name: String, year: Int?, movie: Boolean?, language: String?): List<TitleCandidate> {
        val params = mapOf("query" to name, "language" to (language ?: this.language()))
        return when (movie) {
            true -> page("search/movie", params + (year?.let { mapOf("year" to "$it") } ?: emptyMap())).map { it.toCandidate(true) }
            false -> page("search/tv", params + (year?.let { mapOf("first_air_date_year" to "$it") } ?: emptyMap())).map { it.toCandidate(false) }
            null -> page("search/multi", params).filter { it.mediaType == "movie" || it.mediaType == "tv" }.map { it.toCandidate(it.mediaType == "movie") }
        }
    }

    private suspend fun page(path: String, params: Map<String, String>) = json.decodeFromString<Page>(get(path, params)).results

    override suspend fun otherNames(candidate: TitleCandidate): List<String> =
        json.decodeFromString<Names>(get("${kind(candidate.movie)}/${candidate.id}/alternative_titles", emptyMap())).let { it.titles + it.results }.map { it.title }.filter { it.isNotBlank() }

    override suspend fun byImdbId(imdbId: String): TitleCandidate? {
        val found = json.decodeFromString<Found>(get("find/$imdbId", mapOf("external_source" to "imdb_id", "language" to language())))
        return found.movies.firstOrNull()?.toCandidate(true) ?: found.shows.firstOrNull()?.toCandidate(false)
    }

    override suspend fun byId(id: Int, movie: Boolean): TitleCandidate {
        val result = json.decodeFromString<Result>(get("${kind(movie)}/$id", mapOf("language" to language())))
        check(result.id == id) { "TMDB has no title $id" }
        return result.toCandidate(movie)
    }

    override suspend fun ratings(id: Int, movie: Boolean): Map<String, List<String>> {
        val all = json.decodeFromString<Ratings>(get("${kind(movie)}/$id/${if (movie) "release_dates" else "content_ratings"}", emptyMap()))
        check(all.id == id) { "TMDB has no title $id" }
        return all.results.associate { country ->
            country.country to (listOfNotNull(country.rating) + country.releases.mapNotNull { it.certification }).filter { it.isNotBlank() }.distinct()
        }.filterValues { it.isNotEmpty() }
    }

    override fun otherLanguages(title: TitleToRate): List<String> =
        listOfNotNull("en", title.apiName?.let(languageOf)?.takeIf { it.length == 2 }).filter { it != language().take(2) }.distinct()

    private companion object {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}
