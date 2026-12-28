package com.lagradost.cloudstream4.desktop.data

/** Turns a wish into lists of TMDB. Nothing here uses the network, the clock or the app's data */
object WishRules {
    /** A list to ask for and how well its titles fit */
    data class Search(val discovery: Discovery, val weight: Double)

    /** Genres of shows for those of movies, null for the ones shows do not have */
    private val showGenres = mapOf(28 to 10759, 12 to 10759, 14 to 10765, 878 to 10765, 10752 to 10768)
    private val sameGenres = setOf(16, 35, 80, 99, 18, 10751, 9648, 37)
    /** Keywords in place of the genres that shows do not have: thriller, horror, romance, historical, music */
    private val showKeywords = mapOf(
        53 to setOf(316362, 288394, 314730), 27 to setOf(315058, 319857, 210458), 10749 to setOf(9840, 324429), 36 to setOf(15126, 192772, 15060, 12995), 10402 to setOf(4344, 283297),
    )

    /** What [genres] of movies are for shows. A keyword says less than a genre */
    private fun forShows(genres: Set<Int>): Recipe {
        val keywords = genres.flatMap { showKeywords[it].orEmpty() }.toSet()
        return Recipe(genres.mapNotNull { showGenres[it] ?: it.takeIf(sameGenres::contains) }.toSet(), keywords, if (keywords.isEmpty()) 1.0 else 0.75)
    }

    /**
     * Both at once. TMDB can look for titles with one of several keywords, but not for one of these and one of those, so only the
     * first keywords are used then and it is less sure.
     */
    private fun both(a: Recipe, b: Recipe): Recipe = Recipe(
        a.genres + b.genres, a.keywords.ifEmpty { b.keywords }, a.weight * b.weight * if (a.keywords.isNotEmpty() && b.keywords.isNotEmpty() && a.keywords != b.keywords) 0.5 else 1.0,
        if (a.keywords.isNotEmpty()) a.together else b.together,
    )

    /** What a title is about. Of several things, one with two of them comes before one with either */
    private fun about(subjects: List<Set<Int>>): List<Recipe> = when (subjects.size) {
        0 -> listOf(Recipe())
        1 -> listOf(Recipe(keywords = subjects[0]))
        // The first keyword of each is the closest one
        else -> listOf(Recipe(keywords = subjects.take(2).map { it.first() }.toSet(), weight = 1.4, together = true)) + subjects.map { Recipe(keywords = it, weight = 0.6) }
    }

    /** Movies up to about an hour and a half are short, for shows it is an episode */
    fun minutes(wish: Wish, movie: Boolean): IntRange? = wish.minutes ?: when (wish.length) {
        WishLength.Short -> if (movie) 60..95 else 5..30
        WishLength.Normal -> if (movie) 90..125 else 30..50
        WishLength.Long -> if (movie) Wish.atLeast(140) else Wish.atLeast(50)
        null -> null
    }

    private fun kinds(wish: Wish) = wish.movie?.let(::listOf) ?: listOf(true, false)

    /**
     * The lists to ask TMDB for, the best fitting first, at most [MOST_SEARCHES]. [words] are the keywords found for words nobody
     * translated and [like] is the title it should be like.
     */
    fun searches(wish: Wish, words: List<Int> = emptyList(), like: CatalogTitle? = null, lessKnown: Boolean = false): List<Search> {
        val all = kinds(wish).flatMap { movie ->
            // What it is about comes first, a mood can also be found by its genres
            var recipes = about(wish.topics.map { it.keywords.toSet() } + words.map(::setOf))
            if (wish.genres.isNotEmpty()) recipes = recipes.map { both(it, if (movie) Recipe(wish.genres) else forShows(wish.genres)) }
            wish.moods.forEach { mood -> recipes = recipes.flatMap { recipe -> mood.recipes(movie).map { both(recipe, it) } } }
            // Its two rarest genres say the most about a title
            if (like != null) recipes = recipes.map { recipe ->
                val genres = like.genres.takeIf { like.title.movie == movie } ?: forShows(like.genres.toSet()).genres.toList()
                val telling = genres.sortedBy { if (it == 18) 1 else 0 }.take(if (recipe.genres.isEmpty()) 2 else 1)
                both(recipe, Recipe(telling.toSet(), weight = 0.8))
            }
            recipes.distinctBy { Triple(it.genres, it.keywords, it.together) }.flatMap { recipe ->
                listOf(false, true).map { best -> Search(discovery(wish, movie, recipe, best, lessKnown), recipe.weight * if (best) 1.0 else 0.95) }
            }
        }
        return all.sortedByDescending { it.weight }.take(MOST_SEARCHES)
    }

    const val MOST_SEARCHES = 8

    private fun discovery(wish: Wish, movie: Boolean, recipe: Recipe, best: Boolean, lessKnown: Boolean): Discovery {
        val minutes = minutes(wish, movie)
        val not = wish.withoutMoods.mapNotNull { it.against } + Recipe(keywords = wish.withoutTopics.flatMap { it.keywords.toList() }.toSet())
        return Discovery(
            movie, recipe.genres.sorted(), wish.languages.sorted().joinToString("|").ifEmpty { null }, unwanted(wish) - recipe.genres, best = best,
            maxMinutes = minutes?.last?.takeIf { it < 1000 }, minMinutes = minutes?.first?.takeIf { it > 0 }, keywords = recipe.keywords - not.flatMap { it.keywords }.toSet(), together = recipe.together,
            withoutKeywords = not.flatMap { it.keywords }.toSet(), country = wish.country, years = wish.years, lessKnown = lessKnown,
        )
    }

    /** Genres that titles of a genre mostly have as well */
    private val company = mapOf(10752 to setOf(28), 53 to setOf(80, 9648, 28), 80 to setOf(53), 27 to setOf(53, 9648), 9648 to setOf(53, 80), 878 to setOf(28), 12 to setOf(28))

    /** [genres] of movies and what mostly comes with them */
    fun withCompany(genres: Set<Int>): Set<Int> = genres + genres.flatMap { company[it].orEmpty() }

    /** The genres of what was not wanted, and those that spoil a mood */
    fun unwanted(wish: Wish): Set<Int> {
        val wanted = wish.genres + wish.moods.flatMap { mood -> listOfNotNull(mood.genre) + mood.movies.first().genres }
        // Most war films are action films too. Without those, "relaxing" and "war" together would find next to nothing
        val spoiling = wish.moods.flatMap { it.never }.toSet() - RecommendationRules.related(withCompany(wanted))
        // Not every violent title has a keyword that says so
        val violent = if (Topic.Violence in wish.withoutTopics) setOf(27, 28, 10759, 10752, 10768) - RecommendationRules.related(wanted) else emptySet()
        return spoiling + violent + RecommendationRules.related(wish.withoutGenres + wish.withoutMoods.flatMap { it.against?.genres.orEmpty() })
    }

    /**
     * [wish] with the least important thing given up, and whether to look for titles that few people know too, which comes first. Null when
     * nothing is left that can be given up. What is not wanted stays, and so do languages and genres.
     */
    fun loosen(wish: Wish, lessKnown: Boolean, thisYear: Int): Pair<Wish, Boolean>? {
        val years = wish.years
        val looser = when {
            !lessKnown -> wish
            wish.length != null || wish.minutes != null -> wish.copy(length = null, minutes = null)
            years != null && years.last - years.first < 14 -> wish.copy(years = years.first - 5..minOf(years.last + 5, maxOf(thisYear, years.last)))
            years != null -> wish.copy(years = null)
            wish.topics.size + wish.words.size > 0 && (wish.moods.isNotEmpty() || wish.genres.isNotEmpty() || wish.like != null) -> wish.copy(topics = emptySet(), words = emptyList())
            wish.moods.size + wish.genres.size > 1 -> if (wish.moods.isNotEmpty()) wish.copy(moods = wish.moods - wish.moods.last()) else wish.copy(genres = wish.genres - wish.genres.last())
            wish.movie != null -> wish.copy(movie = null)
            else -> return null
        }
        return looser to true
    }

    /** [wish] without what [profile] never gets, and the names of that */
    fun allowed(wish: Wish, profile: Profile): Pair<Wish, List<String>> {
        val hidden = RecommendationRules.related(profile.hiddenGenres)
        val moods = wish.moods - Mood.of(profile).toSet()
        val genres = wish.genres.filter { it in hidden }.toSet()
        return wish.copy(moods = wish.moods - moods, genres = wish.genres - genres) to (moods.map { it.title } + genres.map(Wish::genreName)).distinct()
    }

    private val laterPart = Regex("""\s(?:[2-9]|II|III|IV|VI?)(?:\s*[:½].*)?$""")

    /** The second or third of a series, for someone who did not watch the ones before */
    internal fun isLaterPart(title: CatalogTitle, liked: List<Opinion> = emptyList()): Boolean =
        title.names.any(laterPart::containsMatchIn) && liked.none { RecommendationRules.sameSeries(it.name, title.title.name) }

    /** Tells how much a title is like [title] */
    fun neighboursOf(title: CatalogTitle) =
        RecommendationRules.Neighbours(listOf(Opinion(title.title.name, title.title.year, title.title.movie, value = 1.0, weight = 1.0) to title))

    /** Close enough that one after the other gets boring */
    fun isAlike(a: CatalogTitle, b: CatalogTitle): Boolean =
        RecommendationRules.sameSeries(a.title.name, b.title.name) ||
            (a.language == b.language && a.title.movie == b.title.movie && RecommendationRules.movieGenres(a.genres) == RecommendationRules.movieGenres(b.genres)) ||
            (a.title.year != null && a.title.year == b.title.year)

    /** Whether a title is of a [genre] of movies. Shows do not have all of them, the [keywords] say it then */
    fun isOfGenre(genre: Int, title: CatalogTitle, keywords: Set<Int>): Boolean =
        genre in RecommendationRules.movieGenres(title.genres) || !title.title.movie && showKeywords[genre].orEmpty().any(keywords::contains)

    /** From 0 to 1, how well a title fits what is searched for a [mood], by the recipes that are [onlyKeywords] or the others, null for all */
    internal fun recipeOf(mood: Mood, title: CatalogTitle, keywords: Set<Int>, onlyKeywords: Boolean? = null): Double {
        val recipes = mood.recipes(title.title.movie)
        val fit = recipes.filter { onlyKeywords == null || it.genres.isEmpty() == onlyKeywords }
            .filter { title.genres.containsAll(it.genres) && (it.keywords.isEmpty() || it.keywords.any(keywords::contains)) }.maxOfOrNull { it.weight } ?: return 0.0
        return fit / recipes.maxOf { it.weight }
    }

    /** From 0 to 1, how much a title is of a [mood] by its genres and [keywords] */
    fun moodOf(mood: Mood, title: CatalogTitle, keywords: Set<Int>): Double {
        // A horror comedy is only a little scary to who wants to be scared
        return recipeOf(mood, title, keywords) * if (title.genres.any((mood.never - RecommendationRules.related(setOfNotNull(mood.genre)))::contains)) 0.6 else 1.0
    }
}
