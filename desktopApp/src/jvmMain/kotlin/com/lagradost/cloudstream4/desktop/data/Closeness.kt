package com.lagradost.cloudstream4.desktop.data

import kotlin.math.pow

/**
 * How close a title comes to what was wished for, for the ranking. A search needs a yes or no, but between two wishes that clash it matters
 * that a light war comedy is a little relaxing and a brutal war film is not at all.
 */
internal object Closeness {
    /** Genres of movies that bring a title closer to a mood that it is not really of, and how much each does */
    private val near: Map<Mood, Map<Int, Double>> = mapOf(
        Mood.Funny to mapOf(10751 to 0.15, 16 to 0.15, 10402 to 0.1, 12 to 0.1, 10749 to 0.1),
        Mood.FeelGood to mapOf(35 to 0.3, 10751 to 0.3, 10402 to 0.2, 10749 to 0.15, 16 to 0.1, 12 to 0.1),
        Mood.Tense to mapOf(27 to 0.35, 80 to 0.3, 9648 to 0.3, 28 to 0.2, 10752 to 0.15, 878 to 0.1, 12 to 0.05),
        Mood.Scary to mapOf(53 to 0.3, 9648 to 0.25, 14 to 0.1, 878 to 0.05),
        Mood.Sad to mapOf(18 to 0.3, 10752 to 0.15, 10749 to 0.1, 36 to 0.1),
        Mood.MindBending to mapOf(9648 to 0.3, 878 to 0.25, 53 to 0.1, 14 to 0.1),
        Mood.Romantic to mapOf(18 to 0.1, 35 to 0.1, 10402 to 0.1),
        Mood.Relaxing to mapOf(35 to 0.3, 10751 to 0.3, 10402 to 0.2, 99 to 0.15, 10749 to 0.15, 16 to 0.1, 12 to 0.1),
        Mood.Epic to mapOf(12 to 0.3, 36 to 0.25, 10752 to 0.25, 14 to 0.2, 28 to 0.15, 878 to 0.1),
        Mood.Family to mapOf(16 to 0.25, 12 to 0.15, 35 to 0.15, 14 to 0.1, 10402 to 0.1),
    )
    /** Being near is never as good as being it */
    private const val NEAR = 0.5
    /** What is left with each genre that spoils a mood */
    private const val SPOILED = 0.75
    /** How much of what the keywords say is left when no genre agrees and one says otherwise */
    private const val DOUBTFUL = 0.2

    /** The genres that go best with [mood], the closest first */
    fun softer(mood: Mood): List<Int> = near.getValue(mood).entries.sortedByDescending { it.value }.map { it.key }

    /**
     * From 0 to 1. Each genre that spoils it takes some away, so with three of them little is left. Not the ones that whoever asked for the
     * mood [asked] for as well, or what mostly comes with those.
     */
    fun of(mood: Mood, title: CatalogTitle, keywords: Set<Int>, asked: Set<Int> = emptySet()): Double {
        // The genres of movies in it are enough, the ones for shows would also mean an adventure when only action spoils it
        val genres = RecommendationRules.movieGenres(title.genres)
        val spoiling = genres intersect mood.never
        val close = near.getValue(mood).entries.sumOf { if (it.key in genres) it.value else 0.0 }.coerceAtMost(NEAR)
        // Anyone can add keywords. A dark thriller that somebody found comforting is not for a relaxing evening
        val said = WishRules.recipeOf(mood, title, keywords, onlyKeywords = true) * if (close == 0.0 && spoiling.isNotEmpty()) DOUBTFUL else 1.0
        return maxOf(WishRules.recipeOf(mood, title, keywords, onlyKeywords = false), said, close) * SPOILED.pow((spoiling - WishRules.withCompany(asked)).size)
    }

    /** Where the languages that are wished for most are spoken in films */
    private val countries = mapOf(
        "fr" to setOf("FR", "BE"), "zh" to setOf("CN", "HK", "TW"), "cn" to setOf("HK", "CN"), "ja" to setOf("JP"), "ko" to setOf("KR"), "es" to setOf("ES", "MX", "AR"), "it" to setOf("IT"),
        "de" to setOf("DE", "AT"), "en" to setOf("US", "GB"), "hi" to setOf("IN"), "pt" to setOf("BR", "PT"), "da" to setOf("DK"), "sv" to setOf("SE"), "no" to setOf("NO"), "ru" to setOf("RU"),
    )

    fun countriesOf(languages: Set<String>): Set<String> = languages.flatMap { countries[it].orEmpty() }.toSet()

    /** A film in another language that was partly made where they speak this one is a little of it */
    fun ofLanguages(languages: Set<String>, title: PoolTitle): Double = when {
        title.title.language in languages -> 1.0
        title.countries.any(countriesOf(languages)::contains) -> 0.25
        else -> 0.0
    }
}
