package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper

/** A title on TMDB with what the recommendations weigh */
data class CatalogTitle(
    val title: TmdbTitle,
    val originalName: String? = null,
    /** Code of the language it was made in, like en */
    val language: String? = null,
    /** TMDB genre ids, movies and shows have partly different ones */
    val genres: List<Int> = emptyList(),
    /** Out of 10, from [votes] people */
    val rating: Double = 0.0,
    val votes: Int = 0,
    /** Like 2026-12-27, null when TMDB does not know it */
    val date: String? = null,
) {
    @get:JsonIgnore
    val key: String get() = title.key

    @get:JsonIgnore
    val names: List<String> get() = listOfNotNull(title.name, originalName).distinct()
}

/** A list of TMDB's to look for titles in: well known ones, or with [best] the best rated ones */
data class Discovery(
    val movie: Boolean,
    /** Titles that have all of these */
    val genres: List<Int> = emptyList(),
    val language: String? = null,
    val withoutGenres: Set<Int> = emptySet(),
    val maxAge: Int? = null,
    val best: Boolean = false,
    val page: Int = 1,
    /** Of a movie, or of a show's episodes */
    val maxMinutes: Int? = null,
    val minMinutes: Int? = null,
    /** Titles that have any of these, ids of TMDB */
    val keywords: Set<Int> = emptySet(),
    /** Titles that have all of [keywords] */
    val together: Boolean = false,
    val withoutKeywords: Set<Int> = emptySet(),
    /** Code like GB, where the language does not say it */
    val country: String? = null,
    val years: IntRange? = null,
    /** Also titles that few people voted for */
    val lessKnown: Boolean = false,
) {
    val key: String
        get() = listOf(
            "discover", movie, genres.sorted().joinToString("-"), language ?: "", withoutGenres.sorted().joinToString("-"), maxAge ?: "", best, page, maxMinutes ?: "",
        ).joinToString(":") + if (!isWish) "" else listOf(
            "", minMinutes ?: "", keywords.sorted().joinToString(if (together) "+" else "-"), withoutKeywords.sorted().joinToString("-"), country ?: "", years ?: "", lessKnown,
        ).joinToString(":")

    private val isWish get() = minMinutes != null || keywords.isNotEmpty() || withoutKeywords.isNotEmpty() || country != null || years != null || lessKnown

    /** How many votes a title needs. TMDB is mostly used in English: 100 votes are many for a Chinese movie, and 15 for a Chinese show */
    val leastVotes: Int
        get() = when {
            lessKnown -> usualVotes / 6
            // Few titles have a keyword
            keywords.isNotEmpty() -> usualVotes / 3
            else -> usualVotes
        }

    private val usualVotes: Int
        get() = when (language) {
            null, "en" -> if (movie) (if (best) 1000 else 400) else (if (best) 300 else 150)
            "ja", "ko" -> if (movie) (if (best) 100 else 40) else (if (best) 60 else 30)
            "fr", "es", "it", "de" -> if (movie) (if (best) 200 else 80) else (if (best) 30 else 15)
            else -> if (movie) (if (best) 60 else 25) else (if (best) 12 else 8)
        }
}

/** What is only on the page of a title */
data class CatalogFacts(
    /** How long a movie or an episode really is. TMDB also counts other cuts when it looks for a length. Null when it does not know */
    val minutes: Int? = null,
    val keywords: Set<Int> = emptySet(),
    /** Codes like GB */
    val countries: Set<String> = emptySet(),
    val overview: String? = null,
)

/** TMDB as the recommendations need it, so they can be tested without the network. Every function is one request, a failed one throws */
interface Catalog {
    /** Titles named [name], best known first, [movie] null for movies and shows */
    suspend fun search(name: String, year: Int?, movie: Boolean?): List<CatalogTitle>

    /** What TMDB recommends next to [title] */
    suspend fun recommendations(title: TmdbTitle): List<CatalogTitle>

    suspend fun discover(discovery: Discovery): List<CatalogTitle>

    /** Other names of [title], like its romanised one */
    suspend fun otherNames(title: CatalogTitle): List<String>

    /** The English name of [title], for when the app is in another language */
    suspend fun englishName(title: TmdbTitle): String?

    /** The id of the keyword that is called exactly [name] in English, null for none */
    suspend fun keyword(name: String): Int?

    /** What its lists do not say about [title] */
    suspend fun facts(title: TmdbTitle): CatalogFacts

    /** Whether the names are in another language than English */
    val isTranslated: Boolean
}

object TmdbCatalog : Catalog {
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Result(
        val id: Int = 0,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("original_title") val originalTitle: String? = null,
        @JsonProperty("original_name") val originalName: String? = null,
        @JsonProperty("original_language") val language: String? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("genre_ids") val genres: List<Int>? = null,
        @JsonProperty("vote_average") val rating: Double? = null,
        @JsonProperty("vote_count") val votes: Int? = null,
        val adult: Boolean? = null,
    )

    /** Without results it is an error message, which must not be taken for an empty answer */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Page(val results: List<Result>? = null)

    /** The titles in an answer of TMDB, [movie] null when each says what it is */
    internal fun parse(text: String, movie: Boolean?): List<CatalogTitle> {
        val results = mapper.readValue<Page>(text).results ?: error("TMDB answered without results")
        return results.mapNotNull { result ->
            val isMovie = movie ?: when (result.mediaType) {
                "movie" -> true
                "tv" -> false
                else -> return@mapNotNull null
            }
            if (result.adult == true) return@mapNotNull null
            val name = (result.title ?: result.name)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val date = (result.releaseDate ?: result.firstAirDate)?.takeIf { it.isNotBlank() }
            CatalogTitle(
                TmdbTitle(result.id, isMovie, name, date?.take(4)?.toIntOrNull(), result.posterPath, result.backdropPath),
                (result.originalTitle ?: result.originalName)?.takeIf { it.isNotBlank() }, result.language,
                result.genres.orEmpty(), result.rating ?: 0.0, result.votes ?: 0, date,
            )
        }
    }

    private suspend fun get(path: String, params: Map<String, String> = emptyMap()): String =
        app.get("${Tmdb.HOST}/$path", params = mapOf("api_key" to Tmdb.API_KEY, "language" to Tmdb.language) + params).text

    override suspend fun search(name: String, year: Int?, movie: Boolean?): List<CatalogTitle> {
        val query = mapOf("query" to name)
        return when (movie) {
            true -> parse(get("search/movie", query + (year?.let { mapOf("year" to "$it") } ?: emptyMap())), true)
            // An extension's year for a show can be the latest season's, so it is compared afterwards
            false -> parse(get("search/tv", query), false)
            null -> parse(get("search/multi", query), null)
        }
    }

    override suspend fun recommendations(title: TmdbTitle): List<CatalogTitle> =
        parse(get("${if (title.movie) "movie" else "tv"}/${title.id}/recommendations"), title.movie)

    override suspend fun discover(discovery: Discovery): List<CatalogTitle> =
        parse(get("discover/${if (discovery.movie) "movie" else "tv"}", discoverParams(discovery)), discovery.movie)

    /** The age only narrows it down here, and only for movies, each title is still checked */
    internal fun discoverParams(discovery: Discovery): Map<String, String> = buildMap {
        put("sort_by", if (discovery.best) "vote_average.desc" else "popularity.desc")
        put("vote_count.gte", "${discovery.leastVotes}")
        put("include_adult", "false")
        if (discovery.page > 1) put("page", "${discovery.page}")
        if (discovery.genres.isNotEmpty()) put("with_genres", discovery.genres.sorted().joinToString(","))
        discovery.language?.let { put("with_original_language", it) }
        discovery.maxMinutes?.let { put("with_runtime.lte", "$it") }
        // Not the shorts of ten minutes
        (discovery.minMinutes ?: 60.takeIf { discovery.maxMinutes != null && discovery.maxMinutes > 60 && discovery.movie })?.let { put("with_runtime.gte", "$it") }
        if (discovery.keywords.isNotEmpty()) put("with_keywords", discovery.keywords.sorted().joinToString(if (discovery.together) "," else "|"))
        if (discovery.withoutKeywords.isNotEmpty()) put("without_keywords", discovery.withoutKeywords.sorted().joinToString(","))
        discovery.country?.let { put("with_origin_country", it) }
        discovery.years?.let { years ->
            val date = if (discovery.movie) "primary_release_date" else "first_air_date"
            if (years.first > 1800) put("$date.gte", "${years.first}-01-01")
            if (years.last < 3000) put("$date.lte", "${years.last}-12-31")
        }
        if (discovery.withoutGenres.isNotEmpty()) put("without_genres", discovery.withoutGenres.sorted().joinToString(","))
        if (discovery.maxAge != null && discovery.movie && discovery.maxAge < 17) {
            put("certification_country", "US")
            put("certification.lte", if (discovery.maxAge < 8) "G" else if (discovery.maxAge < 13) "PG" else "PG-13")
        }
    }

    override suspend fun otherNames(title: CatalogTitle): List<String> = Tmdb.otherNames(TitleCandidate(title.title.id, title.title.movie, title.names))

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Named(val title: String? = null, val name: String? = null)

    override suspend fun englishName(title: TmdbTitle): String? =
        mapper.readValue<Named>(get("${if (title.movie) "movie" else "tv"}/${title.id}", mapOf("language" to "en-US"))).let { it.title ?: it.name }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Keywords(val results: List<Keyword> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Keyword(val id: Int = 0, val name: String = "")

    override suspend fun keyword(name: String): Int? {
        val wanted = name.lowercase()
        val found = mapper.readValue<Keywords>(get("search/keyword", mapOf("query" to name))).results
        return (found.firstOrNull { it.name.lowercase() == wanted } ?: found.firstOrNull { it.name.lowercase() == wanted.removeSuffix("s") || it.name.lowercase() == wanted + "s" })?.id
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Episode(val runtime: Int? = null)

    /** Of a movie they are called keywords, of a show results */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Tags(val keywords: List<Keyword> = emptyList(), val results: List<Keyword> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Facts(
        val id: Int? = null,
        val runtime: Int? = null,
        @JsonProperty("episode_run_time") val episodeMinutes: List<Int>? = null,
        @JsonProperty("last_episode_to_air") val lastEpisode: Episode? = null,
        @JsonProperty("origin_country") val countries: List<String>? = null,
        val overview: String? = null,
        val keywords: Tags? = null,
    )

    override suspend fun facts(title: TmdbTitle): CatalogFacts =
        parseFacts(get("${if (title.movie) "movie" else "tv"}/${title.id}", mapOf("append_to_response" to "keywords")), title.id)

    internal fun parseFacts(text: String, id: Int): CatalogFacts {
        val facts = mapper.readValue<Facts>(text)
        check(facts.id == id && facts.keywords != null) { "TMDB has no title $id" }
        val minutes = facts.runtime ?: facts.episodeMinutes?.firstOrNull() ?: facts.lastEpisode?.runtime
        return CatalogFacts(
            minutes?.takeIf { it > 0 }, (facts.keywords.keywords + facts.keywords.results).map { it.id }.toSet(), facts.countries.orEmpty().toSet(),
            facts.overview?.takeIf { it.isNotBlank() },
        )
    }

    override val isTranslated: Boolean get() = Tmdb.isTranslated
}
