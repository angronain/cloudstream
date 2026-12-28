package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper

/** A movie or show on TMDB */
data class TmdbTitle(
    val id: Int,
    val movie: Boolean,
    val name: String,
    val year: Int? = null,
    val posterPath: String? = null,
    val backdropPath: String? = null,
) {
    @get:JsonIgnore
    val key: String get() = (if (movie) "movie:" else "tv:") + id

    @get:JsonIgnore
    val posterUrl: String? get() = posterPath?.let { "https://image.tmdb.org/t/p/w342$it" }

    @get:JsonIgnore
    val backdropUrl: String? get() = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }
}

/** What the Home spotlight shows about a title */
data class TmdbDetails(
    val title: TmdbTitle,
    val overview: String?,
    val genres: List<String>,
    /** Minutes, of a movie or a typical episode */
    val runtime: Int?,
    val rating: Double?,
    val cast: List<String>,
    /** Episode counts by season number, specials left out */
    val seasons: Map<Int, Int>,
)

data class TmdbEpisode(val number: Int, val name: String)

/** The next episode of a show, [airDate] is the day like 2026-12-27 where the show is made. TMDB gives no time */
data class NextEpisode(val season: Int, val number: Int, val airDate: String)

/** What TMDB says about the coming episodes of a show */
data class ShowSchedule(
    val id: Int,
    val next: NextEpisode?,
    /** Ended or canceled. The last episodes can still be ahead */
    val ended: Boolean,
    /** Code of the country it is from, like US */
    val country: String?,
    val posterPath: String?,
)

/** An actor, or someone else who worked on movies and shows */
data class TmdbPerson(
    val id: Int,
    val name: String,
    val profilePath: String? = null,
    /** Acting, Directing... */
    val department: String? = null,
    /** A few of their best known titles */
    val knownFor: List<String> = emptyList(),
) {
    val photoUrl: String? get() = profilePath?.let { "https://image.tmdb.org/t/p/w185$it" }
}

/** A title someone played in, with their role */
data class TmdbCredit(val title: TmdbTitle, val character: String?, val episodes: Int?)

data class TmdbPersonDetails(
    val person: TmdbPerson,
    val biography: String?,
    val birthday: String?,
    val deathday: String?,
    val birthplace: String?,
    /** Released titles they acted in, newest first */
    val credits: List<TmdbCredit>,
)

/** The TMDB api, with the key the Android app uses */
object Tmdb {
    internal const val API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    internal const val HOST = "https://api.themoviedb.org/3"

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Result(
        val id: Int,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("original_title") val originalTitle: String? = null,
        @JsonProperty("original_name") val originalName: String? = null,
        @JsonProperty("original_language") val originalLanguage: String? = null,
        @JsonProperty("origin_country") val countries: List<String>? = null,
        @JsonProperty("external_ids") val externalIds: ExternalIds? = null,
        @JsonProperty("vote_count") val votes: Int = 0,
    ) {
        fun toCandidate(movie: Boolean) = TitleCandidate(
            id, movie, listOfNotNull(title ?: name, originalTitle ?: originalName).distinct(),
            (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull(), countries.orEmpty(), votes, originalLanguage,
        )

        fun toTitle(movie: Boolean) = TmdbTitle(
            id, movie, title ?: name ?: "", (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull(), posterPath, backdropPath,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Page(val results: List<Result> = emptyList())

    internal val language: String
        get() = when (I18n.current) {
            "fr" -> "fr-FR"
            "zh" -> "zh-CN"
            else -> "en-US"
        }

    /** The answer to a request of another file, [path] like "movie/1" */
    internal suspend fun text(path: String, params: Map<String, String> = emptyMap()): String =
        app.get("$HOST/$path", params = mapOf("api_key" to API_KEY) + params).text

    private suspend fun page(path: String, params: Map<String, String> = emptyMap()): List<Result> {
        val text = app.get("$HOST/$path", params = mapOf("api_key" to API_KEY, "language" to language) + params).text
        return mapper.readValue<Page>(text).results
    }

    /** The title named [name], from [year] if known. [movie] null searches both movies and shows */
    suspend fun find(name: String, year: Int?, movie: Boolean?): TmdbTitle? {
        val results = when (movie) {
            true -> page("search/movie", mapOf("query" to name) + (year?.let { mapOf("year" to "$it") } ?: emptyMap())).map { it.toTitle(true) }
            false -> page("search/tv", mapOf("query" to name) + (year?.let { mapOf("first_air_date_year" to "$it") } ?: emptyMap())).map { it.toTitle(false) }
            null -> page("search/multi", mapOf("query" to name))
                .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                .map { it.toTitle(it.mediaType == "movie") }
        }
        // The year can be off by one between sites
        return results.firstOrNull { year == null || it.year == null || kotlin.math.abs(it.year - year) <= 1 } ?: results.firstOrNull()
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ExternalIds(@JsonProperty("imdb_id") val imdbId: String? = null)

    /** The IMDb id of a title, like tt0386676 */
    suspend fun imdbId(id: Int, movie: Boolean): String? {
        val text = app.get("$HOST/${kind(movie)}/$id/external_ids", params = mapOf("api_key" to API_KEY)).text
        return mapper.readValue<ExternalIds>(text).imdbId?.takeIf { it.startsWith("tt") }
    }

    private fun kind(movie: Boolean) = if (movie) "movie" else "tv"

    /** Titles named like [name], best known first, to choose from with [TitleMatch.pick]. [english] or another [searchLanguage] ignores the app language */
    suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean = false, searchLanguage: String? = null): List<TitleCandidate> {
        val params = mapOf("query" to name) + ((if (english) "en-US" else searchLanguage)?.let { mapOf("language" to it) } ?: emptyMap())
        return when (movie) {
            true -> page("search/movie", params + (year?.let { mapOf("year" to "$it") } ?: emptyMap())).map { it.toCandidate(true) }
            false -> page("search/tv", params + (year?.let { mapOf("first_air_date_year" to "$it") } ?: emptyMap())).map { it.toCandidate(false) }
            null -> page("search/multi", params).filter { it.mediaType == "movie" || it.mediaType == "tv" }.map { it.toCandidate(it.mediaType == "movie") }
        }
    }

    /** Whether the names shown are in another language than English */
    val isTranslated: Boolean get() = !language.startsWith("en")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AlternativeTitle(val title: String = "")

    /** Movies have them in titles, shows in results */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AlternativeTitles(val titles: List<AlternativeTitle> = emptyList(), val results: List<AlternativeTitle> = emptyList())

    /** Other names of a title, like Shingeki no Kyojin for Attack on Titan */
    suspend fun otherNames(candidate: TitleCandidate): List<String> {
        val text = app.get("$HOST/${kind(candidate.movie)}/${candidate.id}/alternative_titles", params = mapOf("api_key" to API_KEY)).text
        return mapper.readValue<AlternativeTitles>(text).let { it.titles + it.results }.map { it.title }.filter { it.isNotBlank() }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Release(val certification: String? = null)

    /** Shows have one rating per country, movies one per release: in cinemas, on disc... */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CountryRatings(
        @JsonProperty("iso_3166_1") val country: String = "",
        val rating: String? = null,
        @JsonProperty("release_dates") val releases: List<Release> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AllRatings(val id: Int? = null, val results: List<CountryRatings> = emptyList())

    /** The age ratings of a title by country, like FR to 12, for [AgeRating]. An exception when TMDB does not answer with that title */
    suspend fun ageRatings(id: Int, movie: Boolean): Map<String, List<String>> = parseAgeRatings(
        app.get("$HOST/${kind(movie)}/$id/${if (movie) "release_dates" else "content_ratings"}", params = mapOf("api_key" to API_KEY)).text, id,
    )

    internal fun parseAgeRatings(text: String, id: Int): Map<String, List<String>> {
        val all = mapper.readValue<AllRatings>(text)
        check(all.id == id) { "TMDB has no title $id" }
        return all.results.associate { country ->
            country.country to (listOfNotNull(country.rating) + country.releases.mapNotNull { it.certification }).filter { it.isNotBlank() }.distinct()
        }.filterValues { it.isNotEmpty() }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Found(
        @JsonProperty("movie_results") val movies: List<Result> = emptyList(),
        @JsonProperty("tv_results") val shows: List<Result> = emptyList(),
    )

    /** The title with the IMDb id [imdbId] */
    suspend fun byImdbId(imdbId: String): TitleCandidate? {
        val text = app.get("$HOST/find/$imdbId", params = mapOf("api_key" to API_KEY, "external_source" to "imdb_id", "language" to language)).text
        val found = mapper.readValue<Found>(text)
        return found.movies.firstOrNull()?.toCandidate(true) ?: found.shows.firstOrNull()?.toCandidate(false)
    }

    /** The title with the TMDB id [id], and its IMDb id */
    suspend fun byId(id: Int, movie: Boolean): Pair<TitleCandidate, String?> {
        val text = app.get(
            "$HOST/${kind(movie)}/$id",
            params = mapOf("api_key" to API_KEY, "language" to language, "append_to_response" to "external_ids"),
        ).text
        val result = mapper.readValue<Result>(text)
        return result.toCandidate(movie) to result.externalIds?.imdbId?.takeIf { it.startsWith("tt") }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class PersonResult(
        val id: Int,
        val name: String = "",
        @JsonProperty("profile_path") val profilePath: String? = null,
        @JsonProperty("known_for_department") val department: String? = null,
        @JsonProperty("known_for") val knownFor: List<Result> = emptyList(),
        val popularity: Double = 0.0,
    ) {
        fun toPerson() = TmdbPerson(id, name, profilePath, department, knownFor.mapNotNull { (it.title ?: it.name)?.takeIf(String::isNotBlank) })
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class PersonPage(val results: List<PersonResult> = emptyList())

    /** People named like [query], actors first, the ones without a photo or known title are left out */
    suspend fun searchPeople(query: String): List<TmdbPerson> {
        val text = app.get(
            "$HOST/search/person",
            params = mapOf("api_key" to API_KEY, "language" to language, "query" to query, "include_adult" to "false"),
        ).text
        return mapper.readValue<PersonPage>(text).results
            .filter { it.profilePath != null && it.knownFor.isNotEmpty() }
            .sortedByDescending { if (it.department == "Acting") it.popularity + 1_000 else it.popularity }
            .map { it.toPerson() }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CastCredit(
        val id: Int,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        val character: String? = null,
        @JsonProperty("episode_count") val episodes: Int? = null,
        @JsonProperty("genre_ids") val genres: List<Int> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CombinedCredits(val cast: List<CastCredit> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class PersonDetails(
        val id: Int,
        val name: String = "",
        val biography: String? = null,
        val birthday: String? = null,
        val deathday: String? = null,
        @JsonProperty("place_of_birth") val birthplace: String? = null,
        @JsonProperty("profile_path") val profilePath: String? = null,
        @JsonProperty("known_for_department") val department: String? = null,
        @JsonProperty("combined_credits") val credits: CombinedCredits = CombinedCredits(),
    )

    /** Talk shows, news and award shows, where people appear as themselves */
    private val NOT_A_ROLE = setOf(10763, 10767)
    private val SELF = Regex("""^(self|himself|herself|themselves)\b""", RegexOption.IGNORE_CASE)

    suspend fun person(id: Int): TmdbPersonDetails {
        val text = app.get(
            "$HOST/person/$id",
            params = mapOf("api_key" to API_KEY, "language" to language, "append_to_response" to "combined_credits"),
        ).text
        val details = mapper.readValue<PersonDetails>(text)
        val today = java.time.LocalDate.now().toString()
        val credits = details.credits.cast
            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
            .filter { it.genres.none(NOT_A_ROLE::contains) && !SELF.containsMatchIn(it.character.orEmpty()) }
            .filter { (it.releaseDate ?: it.firstAirDate).let { date -> !date.isNullOrBlank() && date <= today } }
            // Someone with several roles in one title is listed once
            .distinctBy { it.mediaType + it.id }
            .sortedByDescending { it.releaseDate ?: it.firstAirDate }
            .map { credit ->
                val movie = credit.mediaType == "movie"
                TmdbCredit(
                    TmdbTitle(
                        credit.id, movie, credit.title ?: credit.name ?: "",
                        (credit.releaseDate ?: credit.firstAirDate)?.take(4)?.toIntOrNull(), credit.posterPath, credit.backdropPath,
                    ),
                    credit.character?.takeIf { it.isNotBlank() },
                    credit.episodes.takeIf { !movie },
                )
            }
        return TmdbPersonDetails(
            TmdbPerson(details.id, details.name, details.profilePath, details.department),
            details.biography?.takeIf { it.isNotBlank() },
            details.birthday,
            details.deathday,
            details.birthplace,
            credits,
        )
    }

    suspend fun recommendations(title: TmdbTitle): List<TmdbTitle> =
        page((if (title.movie) "movie/" else "tv/") + "${title.id}/recommendations").map { it.toTitle(title.movie) }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Named(val name: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Credits(val cast: List<Named> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Season(@JsonProperty("season_number") val number: Int = 0, @JsonProperty("episode_count") val episodes: Int = 0)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Details(
        val overview: String? = null,
        val genres: List<Named> = emptyList(),
        val runtime: Int? = null,
        @JsonProperty("episode_run_time") val episodeRunTime: List<Int> = emptyList(),
        @JsonProperty("vote_average") val rating: Double? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        val credits: Credits = Credits(),
        val seasons: List<Season> = emptyList(),
    )

    private val detailsCache = java.util.concurrent.ConcurrentHashMap<String, TmdbDetails>()

    suspend fun details(title: TmdbTitle): TmdbDetails {
        val cacheKey = title.key + "|" + language
        detailsCache[cacheKey]?.let { return it }
        val text = app.get(
            "$HOST/${if (title.movie) "movie" else "tv"}/${title.id}",
            params = mapOf("api_key" to API_KEY, "language" to language, "append_to_response" to "credits"),
        ).text
        val details = mapper.readValue<Details>(text)
        return TmdbDetails(
            title.copy(backdropPath = title.backdropPath ?: details.backdropPath),
            details.overview?.takeIf { it.isNotBlank() },
            details.genres.map { it.name },
            details.runtime ?: details.episodeRunTime.firstOrNull(),
            details.rating?.takeIf { it > 0 },
            details.credits.cast.take(8).map { it.name },
            details.seasons.filter { it.number > 0 && it.episodes > 0 }.associate { it.number to it.episodes },
        ).also { detailsCache[cacheKey] = it }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SeasonEpisode(@JsonProperty("episode_number") val number: Int = 0, val name: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SeasonDetails(val episodes: List<SeasonEpisode> = emptyList())

    suspend fun episodes(show: TmdbTitle, season: Int): List<TmdbEpisode> {
        val text = app.get(
            "$HOST/tv/${show.id}/season/$season",
            params = mapOf("api_key" to API_KEY, "language" to language),
        ).text
        return mapper.readValue<SeasonDetails>(text).episodes.map { TmdbEpisode(it.number, it.name) }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ScheduledEpisode(
        @JsonProperty("season_number") val season: Int? = null,
        @JsonProperty("episode_number") val number: Int? = null,
        @JsonProperty("air_date") val airDate: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ScheduledShow(
        val id: Int? = null,
        val status: String? = null,
        @JsonProperty("origin_country") val countries: List<String>? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("next_episode_to_air") val next: ScheduledEpisode? = null,
    )

    /** When the next episode of the show [id] comes out, an exception when TMDB does not answer with that show */
    suspend fun schedule(id: Int): ShowSchedule =
        parseSchedule(app.get("$HOST/tv/$id", params = mapOf("api_key" to API_KEY, "language" to language)).text)
            ?.takeIf { it.id == id } ?: error("TMDB has no show $id")

    internal fun parseSchedule(text: String): ShowSchedule? {
        val show = mapper.readValue<ScheduledShow>(text)
        // Season 0 is specials
        val next = show.next?.takeIf { (it.season ?: 0) > 0 && (it.number ?: 0) > 0 && !it.airDate.isNullOrBlank() }
        return ShowSchedule(
            show.id ?: return null,
            next?.let { NextEpisode(it.season!!, it.number!!, it.airDate!!) },
            show.status == "Ended" || show.status == "Canceled",
            show.countries?.firstOrNull(),
            show.posterPath,
        )
    }
}
