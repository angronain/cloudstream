package com.lagradost.cloudstream4.desktop.data

import kotlin.math.pow

enum class RowKind { Watched, Finished, Genre, Short }

/** A row of suggestions with something in common, [name] is the title it is like, [genre] and [language] what its titles are */
data class RecommendationRow(
    val kind: RowKind,
    val items: List<Recommendation>,
    val name: String = "",
    val genre: Int? = null,
    val language: String? = null,
) {
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    val key: String get() = "$kind:$name:${genre ?: ""}:${language ?: ""}"
}

/** Chooses the rows by category for a profile. All of it is passed in, like for [RecommendationRules] */
object RecommendationRows {
    const val MOST = 5
    const val ITEMS = 15
    /** A row with fewer is not shown */
    const val LEAST = 7

    /** A row before its titles are made ready to show */
    data class Plan(val kind: RowKind, val items: List<Candidate>, val name: String = "", val genre: Int? = null, val language: String? = null)

    /** About how much of everything is of a genre. A third of all titles are dramas, so many dramas in a library say little */
    private val usual = mapOf(
        18 to 0.4, 35 to 0.28, 53 to 0.2, 28 to 0.2, 10749 to 0.16, 12 to 0.13, 80 to 0.12, 27 to 0.12, 878 to 0.1, 14 to 0.1, 10751 to 0.12,
        9648 to 0.08, 16 to 0.12, 36 to 0.05, 10752 to 0.04, 10402 to 0.04, 37 to 0.03, 99 to 0.04,
    )

    /** The genres that say the most about the taste, the strongest first. They change places slowly from day to day */
    fun strongGenres(rated: List<Pair<Opinion, CatalogTitle>>, likedGenres: Set<Int>, day: Long): List<Int> {
        val sums = HashMap<Int, Double>()
        val counts = HashMap<Int, Int>()
        rated.filter { it.first.value > 0.3 }.forEach { (opinion, title) ->
            RecommendationRules.movieGenres(title.genres).forEach {
                sums.merge(it, opinion.value * opinion.mass, Double::plus)
                counts.merge(it, 1, Int::plus)
            }
        }
        val chosen = RecommendationRules.movieGenres(likedGenres.toList())
        val most = sums.values.maxOrNull() ?: 1.0
        return usual.keys.filter { (counts[it] ?: 0) >= 3 || it in chosen }.sortedByDescending { genre ->
            ((sums[genre] ?: 0.0) + if (genre in chosen) most / 2 else 0.0) / usual.getValue(genre).pow(0.7) *
                (0.7 + 0.6 * RecommendationRules.draw("row:$genre", day))
        }
    }

    /**
     * The rows for [candidates], without what is in [shown] and without any title twice. One like what was watched last, the strongest
     * genres, one of [short] movies and one like another title that was liked.
     */
    fun pick(
        candidates: List<Candidate>, shown: List<Candidate>, short: Set<String>, rated: List<Pair<Opinion, CatalogTitle>>, likedGenres: Set<Int>,
        languages: Map<String, Double>, showShare: Double, day: Long,
    ): List<Plan> {
        val taken = shown.mapTo(HashSet()) { it.title.key }
        val rows = ArrayList<Plan>()

        fun add(plan: Plan, share: Double, languages: Map<String, Double> = emptyMap()): Boolean {
            if (rows.size >= MOST) return false
            val items = RecommendationRules.arrange(plan.items.filter { it.title.key !in taken }, ITEMS, share, languages = languages)
            if (items.size < LEAST) return false
            taken += items.map { it.title.key }
            rows += plan.copy(items = items)
            return true
        }

        val bySeed = LinkedHashMap<Opinion, MutableList<Candidate>>()
        candidates.filter { it.personal }.forEach { candidate ->
            candidate.seeds.filter { it.first.watched }.forEach { bySeed.getOrPut(it.first) { ArrayList() } += candidate }
        }
        fun like(seeds: List<Opinion>) {
            seeds.firstOrNull { seed ->
                rows.none { it.name == seed.name } &&
                    add(Plan(if (seed.finished) RowKind.Finished else RowKind.Watched, bySeed.getValue(seed), seed.name), if (seed.movie == false) 1.0 else 0.0)
            }
        }
        val latest = bySeed.keys.filter { it.own && it.at != null && it.value >= 0.4 }.sortedByDescending { it.at }.take(3)
        like(latest)

        val genres = strongGenres(rated, likedGenres, day)
        // A strong language gets its own row, of its strongest genre
        val language = languages.filter { it.key != "en" && it.key != Taste.OTHER && it.value >= 0.2 }.maxByOrNull { it.value }?.key
        fun ofGenre(genre: Int) = candidates.filter { genre in RecommendationRules.movieGenres(it.title.genres) }
        val used = language?.let { code -> genres.firstOrNull { genre -> add(Plan(RowKind.Genre, ofGenre(genre).filter { it.title.language == code }, genre = genre, language = code), showShare) } }
        var left = if (used == null) 2 else 1
        for (genre in genres) {
            // "Dramas for you" could be anything
            if (left == 0) break
            if (genre != used && genre != 18 && add(Plan(RowKind.Genre, ofGenre(genre), genre = genre), showShare, languages)) left--
        }

        add(Plan(RowKind.Short, candidates.filter { it.title.key in short }), 0.0, languages)
        like((bySeed.keys - latest.toSet()).filter { it.value >= 0.75 }.sortedByDescending { RecommendationRules.draw("like:" + it.key, day) } + latest)
        return rows
    }
}
