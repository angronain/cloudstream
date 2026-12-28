package com.lagradost.cloudstream4.desktop.data

import kotlin.math.pow

/** What is given up, the least important first, when too little fits a wish. Said next to the result */
enum class Loosened(private val english: String) {
    LessKnown("Also titles that few people know"),
    Length("Any length"),
    WiderYears("A few years earlier or later"),
    Years("Any year"),
    Topic("Not only about that"),
    Mood("Not everything at once"),
    Kind("Movies and shows");

    val title: String get() = tr(english)
}

/** Turns a wish into lists of TMDB and chooses from what is in them. Nothing here uses the network, the clock or the app's data */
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
     * translated, [like] is the title it should be like and [hidden] the genres the profile never wants.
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

    /** The genres of what was not wanted, and those that spoil a mood */
    fun unwanted(wish: Wish): Set<Int> {
        val wanted = wish.genres + wish.moods.flatMap { mood -> listOfNotNull(mood.genre) + mood.movies.first().genres }
        val spoiling = wish.moods.flatMap { it.never }.toSet() - RecommendationRules.related(wanted)
        // Not every violent title has a keyword that says so
        val violent = if (Topic.Violence in wish.withoutTopics) setOf(27, 28, 10759, 10752, 10768) - RecommendationRules.related(wanted) else emptySet()
        return spoiling + violent + RecommendationRules.related(wish.withoutGenres + wish.withoutMoods.flatMap { it.against?.genres.orEmpty() })
    }

    /** Whether what is known of [title] fits, for titles that come from elsewhere than [searches]. Its length and keywords are not known */
    fun fits(wish: Wish, title: CatalogTitle): Boolean {
        val genres = RecommendationRules.movieGenres(title.genres)
        return (wish.movie == null || wish.movie == title.title.movie) &&
            (wish.years == null || title.title.year in wish.years) &&
            (wish.languages.isEmpty() || title.language in wish.languages) && title.language !in wish.withoutLanguages &&
            title.genres.none(unwanted(wish)::contains) &&
            (if (title.title.movie) genres.containsAll(wish.genres) else forShows(wish.genres).genres.all(title.genres::contains)) &&
            wish.moods.all { mood -> mood.recipes(title.title.movie).any { title.genres.containsAll(it.genres) } }
    }

    /** [wish] with the least important thing given up, null when nothing is left that can be. What is not wanted stays, and so do languages and genres */
    fun loosen(wish: Wish, lessKnown: Boolean, thisYear: Int): Triple<Wish, Boolean, Loosened>? {
        fun next(wish: Wish, what: Loosened) = Triple(wish, true, what)
        val years = wish.years
        return when {
            !lessKnown -> next(wish, Loosened.LessKnown)
            wish.length != null || wish.minutes != null -> next(wish.copy(length = null, minutes = null), Loosened.Length)
            years != null && years.last - years.first < 14 -> next(wish.copy(years = years.first - 5..minOf(years.last + 5, maxOf(thisYear, years.last))), Loosened.WiderYears)
            years != null -> next(wish.copy(years = null), Loosened.Years)
            wish.topics.size + wish.words.size > 0 && (wish.moods.isNotEmpty() || wish.genres.isNotEmpty() || wish.like != null) -> next(wish.copy(topics = emptySet(), words = emptyList()), Loosened.Topic)
            wish.moods.size + wish.genres.size > 1 ->
                next(if (wish.moods.isNotEmpty()) wish.copy(moods = wish.moods - wish.moods.last()) else wish.copy(genres = wish.genres - wish.genres.last()), Loosened.Mood)
            wish.movie != null -> next(wish.copy(movie = null), Loosened.Kind)
            else -> null
        }
    }

    /** [wish] without what [profile] never gets, and the names of that */
    fun allowed(wish: Wish, profile: Profile): Pair<Wish, List<String>> {
        val hidden = RecommendationRules.related(profile.hiddenGenres)
        val moods = wish.moods - Mood.of(profile).toSet()
        val genres = wish.genres.filter { it in hidden }.toSet()
        return wish.copy(moods = wish.moods - moods, genres = wish.genres - genres) to (moods.map { it.title } + genres.map(Wish::genreName)).distinct()
    }

    /** A title that was found, how well it fits and [loosened], how many things were given up for it */
    class Found(val title: CatalogTitle, val fit: Double, val loosened: Int = 0)

    /** Titles that are in several of the [lists] fit better */
    fun merge(lists: List<Pair<Double, List<CatalogTitle>>>, loosened: Int = 0): List<Found> {
        val titles = LinkedHashMap<String, CatalogTitle>()
        val fits = HashMap<String, Double>()
        lists.forEach { (weight, list) ->
            list.distinctBy { it.key }.forEach { title ->
                titles.putIfAbsent(title.key, title)
                val before = fits[title.key]
                fits[title.key] = if (before == null) weight else maxOf(before, weight) + 0.3 * minOf(before, weight)
            }
        }
        return titles.values.map { Found(it, fits.getValue(it.key), loosened) }
    }

    /**
     * Orders what was found like the recommendations do: by how well it fits the wish, by the taste and by how good it is. Without any
     * taste yet the last ones decide. [like] is what the title should be like.
     */
    fun rank(found: List<Found>, taste: ProfileTaste, seeds: List<Seed>, profile: Profile, like: CatalogTitle? = null, weights: ScoreWeights = ScoreWeights()): List<Candidate> {
        val signals = HashMap<String, MutableList<Pair<Opinion, Double>>>()
        seeds.forEach { seed -> seed.recommended.forEachIndexed { rank, title -> signals.getOrPut(title.key) { ArrayList(2) } += seed.opinion to seed.opinion.weight * (1 - rank / 40.0) } }
        val example = like?.let(::neighboursOf)
        return found.map { (title, fit) ->
            val (good, bad) = signals[title.key].orEmpty().partition { it.second > 0 }
            val personal = weights.fit * taste.neighbours.fit(title) + good.sumOf { it.second }.coerceAtMost(2.0) + weights.dislikes * bad.sumOf { it.second }
            // A child may see a silent movie, and would rather have one that was made for it
            val young = if (profile.maxAge != null && profile.maxAge < 13 && title.genres.none(YOUNG::contains)) 0.4 else 1.0
            // What was asked for comes before what is usually liked
            val similar = if (example == null) 1.0 else 0.15 + 5 * example.fit(title)
            val because = good.filter { it.first.watched }.maxByOrNull { it.second } ?: taste.neighbours.closest(title)?.let { it to 0.1 }
            Candidate(
                title, fit * fit * young * (if (isLaterPart(title, good)) 0.5 else 1.0) * (1 + personal).coerceAtLeast(0.15) * similar * RecommendationRules.ownWorth(title, taste.genres, profile.likedGenres, weights),
                listOfNotNull(because),
            )
        }.sortedByDescending { it.score }
    }

    private val laterPart = Regex("""\s(?:[2-9]|II|III|IV|VI?)(?:\s*[:½].*)?$""")

    /** The second or third of a series, for someone who did not watch the ones before */
    internal fun isLaterPart(title: CatalogTitle, liked: List<Pair<Opinion, Double>> = emptyList()): Boolean =
        title.names.any(laterPart::containsMatchIn) && liked.none { RecommendationRules.sameSeries(it.first.name, title.title.name) }

    /** Tells how much a title is like [title] */
    fun neighboursOf(title: CatalogTitle) =
        RecommendationRules.Neighbours(listOf(Opinion(title.title.name, title.title.year, title.title.movie, value = 1.0, weight = 1.0) to title))

    private val YOUNG = setOf(10751, 16, 10762)

    private operator fun Found.component1() = title
    private operator fun Found.component2() = fit

    /**
     * The next title to show, not the next in the order: one of the better ones by chance, rather one that is unlike the ones in
     * [shown]. Another [turn] is another draw. What fits the wish as it was comes first, see [WishResult.loosenedFor]. Null when all were shown.
     */
    fun next(result: WishResult, shown: List<CatalogTitle>, turn: Long): Candidate? {
        val seen = shown.map { it.key }.toSet()
        val left = result.candidates.filter { it.title.key !in seen }
        val exact = left.minOfOrNull { result.loosenedFor(it.title) }
        return left.filter { result.loosenedFor(it.title) == exact }.take(POOL).maxByOrNull { candidate ->
            val alike = shown.takeLast(6).count { isAlike(it, candidate.title) }
            candidate.score * 0.6.pow(alike) * (0.55 + 0.9 * RecommendationRules.chance("${candidate.title.key}#$turn"))
        }
    }

    /** How many of the best are drawn from. Further down are the ones that only just fit */
    private const val POOL = 30

    private fun isAlike(a: CatalogTitle, b: CatalogTitle): Boolean =
        RecommendationRules.sameSeries(a.title.name, b.title.name) ||
            (a.language == b.language && a.title.movie == b.title.movie && RecommendationRules.movieGenres(a.genres) == RecommendationRules.movieGenres(b.genres)) ||
            (a.title.year != null && a.title.year == b.title.year)

    /** [count] others next to [main], in the same way */
    fun alternatives(result: WishResult, main: CatalogTitle, shown: List<CatalogTitle>, count: Int, turn: Long): List<Candidate> {
        val picked = ArrayList<Candidate>()
        while (picked.size < count) picked += next(result, shown.filter { it.key != main.key } + main + picked.map { it.title }, turn + 1) ?: break
        return picked
    }
}
