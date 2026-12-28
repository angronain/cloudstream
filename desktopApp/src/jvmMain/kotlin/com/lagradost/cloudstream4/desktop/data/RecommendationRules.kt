package com.lagradost.cloudstream4.desktop.data

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/** A title the user has an opinion of, with what TMDB recommends next to it, the closest first */
data class Seed(val opinion: Opinion, val title: CatalogTitle, val recommended: List<CatalogTitle>)

/** A title that could be suggested. [seeds] are the liked titles that led to it with how much each did, the strongest first */
data class Candidate(
    val title: CatalogTitle,
    val score: Double,
    val seeds: List<Pair<Opinion, Double>>,
    /** Found by taste, not because it is well known */
    val personal: Boolean = true,
    /** In a language the profile asked for, which is as good a reason as either */
    val chosen: Boolean = false,
)

/** How the parts of a score weigh. The values come from hiding liked titles of made up profiles and counting how many come back */
data class ScoreWeights(
    /** How much less the last title TMDB lists counts than the first */
    val rank: Double = 0.5,
    /** How much each further seed that leads to the same title adds, compared to the one before it */
    val more: Double = 0.8,
    val dislikes: Double = 1.0,
    /** How much what the user thinks of similar titles counts next to what TMDB recommends */
    val fit: Double = 3.0,
    val genre: Double = 0.5,
    val quality: Double = 0.35,
    /** Against the titles that are recommended next to everything */
    val popularity: Double = 0.05,
    /** How much of the score changes from one day to the next */
    val rotation: Double = 0.15,
)

/** Chooses what to suggest. Nothing here uses the network, the clock or the app's data, all of it is passed in */
object RecommendationRules {
    // Genres

    /** Shows have joined genres: Action & Adventure, Sci-Fi & Fantasy, War & Politics */
    private val joined = mapOf(10759 to setOf(28, 12), 10765 to setOf(878, 14), 10768 to setOf(10752))

    /** [genres] with those of movies and shows that mean the same, so a choice made for one holds for the other */
    fun related(genres: Set<Int>): Set<Int> =
        genres + genres.flatMap { joined[it].orEmpty() } + joined.filterValues { parts -> parts.any { it in genres } }.keys

    /** The genres of a title in the ids movies use, so that movies and shows share one taste */
    fun movieGenres(genres: List<Int>): Set<Int> = genres.flatMap { joined[it] ?: setOf(it) }.toSet()

    /**
     * How much the user likes each genre, about -1 to 1, compared to what they think of everything else. A genre of a few titles
     * stays close to 0, one bad comedy does not mean someone hates comedies.
     */
    fun genreTaste(rated: List<Pair<Opinion, CatalogTitle>>): Map<Int, Double> {
        val all = rated.sumOf { it.first.mass }
        if (all == 0.0) return emptyMap()
        val average = rated.sumOf { it.first.value * it.first.mass } / all
        val sums = HashMap<Int, Double>()
        val counts = HashMap<Int, Double>()
        rated.forEach { (opinion, title) ->
            movieGenres(title.genres).forEach {
                sums.merge(it, (opinion.value - average) * opinion.mass, Double::plus)
                counts.merge(it, opinion.mass, Double::plus)
            }
        }
        return sums.mapValues { (genre, sum) -> (sum / (counts.getValue(genre) + 5)).coerceIn(-1.0, 1.0) }
    }

    // Seeds

    /** A number from 0 to 1 that is always the same for the same text */
    internal fun chance(text: String): Double {
        var hash = 1125899906842597L
        text.forEach { hash = 31 * hash + it.code }
        // Mixed well, texts that differ by one letter are close otherwise
        hash = (hash xor (hash ushr 30)) * -0x40a7b892e31b1a47L
        hash = (hash xor (hash ushr 27)) * -0x6b2fb644ecceee15L
        return ((hash xor (hash ushr 31)) ushr 11).toDouble() / (1L shl 53)
    }

    /** The titles that get a new draw today, a fifth of them each day, so most of what was asked from TMDB can be used again */
    internal fun draw(key: String, day: Long): Double = chance("$key@${(day + (chance(key) * 5).toInt()) / 5}")

    /** [count] of [opinions] by chance, the stronger ones more often */
    private fun sample(opinions: List<Opinion>, count: Int, day: Long): List<Opinion> =
        opinions.sortedByDescending { draw(it.key, day).coerceAtLeast(1e-9).pow(1 / abs(it.weight).coerceAtLeast(0.02)) }.take(count)

    /**
     * The titles to start from: some of the latest, some favourites and the rest from all that was liked, so that a large library
     * is not only its few best rated titles. Movies and shows each get their part, [showShare] of it shows.
     */
    fun pickSeeds(opinions: List<Opinion>, day: Long, count: Int, showShare: Double): List<Opinion> {
        val liked = opinions.filter { it.weight >= 0.08 }
        val (shows, movies) = liked.partition { it.movie == false }
        val forShows = (count * showShare).toInt().coerceIn(minOf(shows.size, count / 5), count)
        val fromShows = pick(shows, day, minOf(shows.size, maxOf(forShows, count - movies.size)))
        return fromShows + pick(movies, day, count - fromShows.size)
    }

    private fun pick(liked: List<Opinion>, day: Long, count: Int): List<Opinion> {
        if (liked.size <= count) return liked
        val (own, imported) = liked.partition { it.own }
        // Of a large import no more than the rest, what is watched here comes first
        val forOwn = maxOf(minOf(own.size, count * 6 / 10), count - imported.size)
        return pickSome(own, day, forOwn) + pickSome(imported, day, count - forOwn)
    }

    private fun pickSome(liked: List<Opinion>, day: Long, count: Int): List<Opinion> {
        if (liked.size <= count) return liked
        val latest = liked.filter { it.at != null && it.own }.sortedByDescending { it.at }.take(count / 3)
        val favourites = sample((liked - latest.toSet()).sortedByDescending { it.weight }.take(count), count / 3, day)
        val picked = (latest + favourites).toSet()
        return latest + favourites + sample(liked.filter { it !in picked }, count - picked.size, day)
    }

    /** The titles the user liked least, what is recommended next to them counts against it */
    fun pickDislikes(opinions: List<Opinion>, day: Long, count: Int): List<Opinion> = sample(opinions.filter { it.weight <= -0.3 }, count, day)

    // Similar titles

    private val genreBits = listOf(28, 12, 16, 35, 80, 99, 18, 10751, 14, 36, 27, 10402, 9648, 10749, 878, 10770, 53, 10752, 37, 10762, 10763, 10764, 10766, 10767)
        .withIndex().associate { (bit, genre) -> genre to (1 shl bit) }

    /** What is compared of a title, small because a library is compared with everything that could be suggested */
    private class Traits(title: CatalogTitle) {
        val genres = movieGenres(title.genres).fold(0) { bits, genre -> bits or (genreBits[genre] ?: 0) }
        val language = title.language
        val year = title.title.year ?: 2000
        val movie = title.title.movie
    }

    /** From 0 to 1, by genres first, then language and time */
    private fun similarity(a: Traits, b: Traits): Double {
        val either = (a.genres or b.genres).countOneBits()
        if (either == 0) return 0.0
        return (a.genres and b.genres).countOneBits().toDouble() / either *
            (if (a.language == b.language) 1.0 else 0.5) * (0.5 + 0.5 * exp(-abs(a.year - b.year) / 15.0)) * (if (a.movie == b.movie) 1.0 else 0.8)
    }

    /** What the user thinks of titles like one, learned from all of the library that is known on TMDB and not only from the seeds */
    class Neighbours(rated: List<Pair<Opinion, CatalogTitle>>) {
        private val traits = rated.map { (opinion, title) -> opinion to Traits(title) }

        /** About -1 to 1.5. Close to 0 when there is little like it in the library */
        fun fit(title: CatalogTitle): Double {
            val own = Traits(title)
            var sum = 0.0
            var weights = 3.0
            traits.forEach { (opinion, other) ->
                val near = similarity(own, other).let { it * it } * opinion.mass
                sum += near * opinion.value
                weights += near
            }
            return sum / weights
        }

        /** The liked title that is most like it, null if none really is */
        fun closest(title: CatalogTitle): Opinion? {
            val own = Traits(title)
            return traits.filter { it.first.value > 0.3 && it.first.watched }.map { (opinion, other) -> opinion to similarity(own, other) }
                .filter { it.second >= 0.5 }.maxByOrNull { (opinion, near) -> near * (1 + opinion.value / 4) }?.first
        }
    }

    /**
     * Which lists of TMDB's best rated titles fit the taste: pairs of genres, and languages, that together cover as much as possible of
     * what was liked. A list for the largest part first, the next for what that one leaves out.
     */
    fun pickLists(rated: List<Pair<Opinion, CatalogTitle>>, movie: Boolean, count: Int, day: Long): List<Discovery> {
        val left = rated.filter { (opinion, title) -> title.title.movie == movie && opinion.value > 0.3 && title.genres.isNotEmpty() }.toMutableList()
        val lists = ArrayList<Discovery>()
        fun of(title: CatalogTitle): List<Discovery> {
            val language = title.language.takeIf { it != "en" }
            val genres = title.genres.distinct().sorted()
            val pairs = genres.flatMapIndexed { i, a -> genres.drop(i + 1).map { listOf(a, it) } }.ifEmpty { listOf(genres) }
            return pairs.map { Discovery(movie, it, language, best = true) }
        }
        while (lists.size < count && left.isNotEmpty()) {
            val sums = HashMap<Discovery, Double>()
            left.forEach { (opinion, title) -> of(title).forEach { sums.merge(it, opinion.value * opinion.mass, Double::plus) } }
            // Not the same ones every day
            val best = sums.filterKeys { it !in lists }.maxByOrNull { (list, sum) -> sum * (0.7 + 0.6 * draw(list.key, day)) }?.key ?: break
            lists += best
            left.removeAll { (_, title) -> best in of(title) }
        }
        return lists
    }

    // Scores

    /** Out of 10. A few votes are not worth much, so a title without many is taken to be about average */
    fun rating(title: CatalogTitle): Double {
        val usual = if (title.language == "en") 200 else 60
        return (title.rating * title.votes + 6.3 * usual) / (title.votes + usual)
    }

    /** What a title is worth on its own, 1 for an average one */
    fun ownWorth(title: CatalogTitle, genreTaste: Map<Int, Double>, likedGenres: Set<Int>, weights: ScoreWeights = ScoreWeights()): Double {
        val genres = movieGenres(title.genres)
        val taste = if (genres.isEmpty()) 0.0 else genres.sumOf { genreTaste[it] ?: 0.0 } / genres.size
        val wanted = if (title.genres.any { it in related(likedGenres) }) 1.35 else 1.0
        return (1 + weights.genre * taste * 2).coerceIn(0.3, 1.8) *
            (1 + weights.quality * (rating(title) - 6.3)).coerceIn(0.4, 1.6) *
            // What nobody knows is rarely worth suggesting, and what everybody knows needs no suggestion
            (title.votes + 10.0) / (title.votes + if (title.language == "en") 200.0 else 30.0) *
            (1 + title.votes / 5000.0).pow(-weights.popularity) * wanted
    }

    /**
     * Every title the seeds lead to or that is in one of [lists], the best first. [accept] leaves out what is known or not wanted.
     */
    fun score(
        seeds: List<Seed>,
        lists: List<List<CatalogTitle>>,
        neighbours: Neighbours,
        genreTaste: Map<Int, Double>,
        likedGenres: Set<Int>,
        day: Long,
        weights: ScoreWeights = ScoreWeights(),
        likedLanguages: Set<String> = emptySet(),
        accept: (CatalogTitle) -> Boolean,
    ): List<Candidate> {
        val titles = LinkedHashMap<String, CatalogTitle>()
        val signals = HashMap<String, MutableList<Pair<Opinion, Double>>>()
        seeds.forEach { seed ->
            seed.recommended.forEachIndexed { rank, title ->
                titles.putIfAbsent(title.key, title)
                val points = seed.opinion.weight * (1 - weights.rank * rank / maxOf(20, seed.recommended.size))
                signals.getOrPut(title.key) { ArrayList(2) } += seed.opinion to points
            }
        }
        lists.forEach { list -> list.forEach { titles.putIfAbsent(it.key, it) } }
        return titles.values.filter(accept).mapNotNull { title ->
            val (good, bad) = signals[title.key].orEmpty().partition { it.second > 0 }
            val best = good.sortedByDescending { it.second }
            var share = 1.0
            val fit = weights.fit * neighbours.fit(title)
            val sum = best.sumOf { (_, points) -> (points * share).also { share *= weights.more } } +
                weights.dislikes * bad.sumOf { it.second } + fit +
                // A chosen language is a reason of its own, there can be nothing like it in the library yet
                if (title.language in likedLanguages) CHOSEN else 0.0
            if (sum <= 0) return@mapNotNull null
            val reasons = best.ifEmpty { listOfNotNull(neighbours.closest(title)?.let { it to sum }) }
            Candidate(title, sum * ownWorth(title, genreTaste, likedGenres, weights) * dailyChange(title, day, weights), reasons, personal = best.isNotEmpty() || fit > 0, chosen = title.language in likedLanguages)
        }.sortedByDescending { it.score }
    }

    private const val CHOSEN = 0.3

    /** The same titles are not always first, each moves up or down a little every day */
    fun dailyChange(title: CatalogTitle, day: Long, weights: ScoreWeights = ScoreWeights()): Double =
        1 + weights.rotation * (2 * chance("${title.key}#$day") - 1)

    // The list

    private val smallWords = setOf("the", "a", "an", "of", "and", "in", "on", "to", "with", "from", "for", "la", "le", "les", "de", "du", "des", "et", "l")

    /** Whether two titles are of the same series by their names, like "Shrek" and "Shrek 2" or two Harry Potter movies */
    fun sameSeries(a: String, b: String): Boolean {
        val (x, y) = listOf(a, b).map { name -> name.lowercase().replace(Regex("""['’]"""), "").split(Regex("""[^\p{L}\p{N}:]+""")).filter { it.isNotEmpty() } }
        fun List<String>.plain() = map { it.trim(':') }.filter { it.isNotEmpty() }
        val common = x.plain().zip(y.plain()).takeWhile { (p, q) -> p == q }.map { it.first }
        if (common.isEmpty()) return false
        if (common.count { it !in smallWords } >= 2) return true
        // A single word has to be the whole name of one, and more of a series has to follow in the other
        val (short, long) = if (x.plain().size <= y.plain().size) x to y else y to x
        if (common.size != short.plain().size) return false
        val next = long.plain().getOrNull(common.size) ?: return true
        return short.any { it.endsWith(":") } || long.getOrNull(common.size - 1)?.endsWith(":") == true || long.getOrNull(common.size) == ":" ||
            next.all(Char::isDigit) || next.matches(Regex("[ivx]+"))
    }

    const val PER_SERIES = 2
    /** How much more a title counts for each one its language is behind */
    private const val LANGUAGE_PULL = 2.0

    /**
     * [count] of [candidates], the best first but never many alike: a title counts less for each one already picked that has the same
     * genres or came from the same seed. [showShare] of them are shows and [personalShare] found by taste, spread over the whole list.
     * [languages] get about their part when there are titles for it, a much better one in another language can still come first.
     */
    fun arrange(
        candidates: List<Candidate>, count: Int, showShare: Double, personalShare: Double = 1.0, languages: Map<String, Double> = emptyMap(),
    ): List<Candidate> {
        val left = LinkedHashSet(candidates)
        val picked = ArrayList<Candidate>()
        val fromSeed = HashMap<String, Int>()
        val ofGenre = HashMap<Int, Int>()
        val ofLanguage = HashMap<String, Int>()
        fun language(candidate: Candidate) = candidate.title.language?.takeIf(languages::containsKey) ?: Taste.OTHER
        // How far a language is behind its part, in titles
        fun inPlace(candidate: Candidate): Double {
            if (languages.isEmpty()) return 1.0
            val language = language(candidate)
            val behind = (languages[language] ?: 0.0) * (picked.size + 1) - (ofLanguage[language] ?: 0)
            return LANGUAGE_PULL.pow(behind.coerceIn(-4.0, 4.0))
        }
        var shows = 0
        var personal = 0
        while (picked.size < count && left.isNotEmpty()) {
            val wantsShow = shows < showShare * (picked.size + 1) - 0.5
            val wantsPersonal = personal < personalShare * (picked.size + 1)
            val ofKind = left.filter { it.title.title.movie != wantsShow }.ifEmpty { left }
            val best = ofKind.filter { it.chosen || it.personal == wantsPersonal }.ifEmpty { ofKind }.maxBy { candidate ->
                val repeated = candidate.seeds.firstOrNull()?.let { fromSeed[it.first.key] } ?: 0
                val genres = movieGenres(candidate.title.genres)
                val crowd = if (genres.isEmpty() || picked.isEmpty()) 0.0 else genres.sumOf { ofGenre[it] ?: 0 }.toDouble() / genres.size / picked.size
                candidate.score * 0.8.pow(repeated) * (1 - 0.5 * crowd) * inPlace(candidate)
            }
            left -= best
            if (picked.count { sameSeries(it.title.title.name, best.title.title.name) } >= PER_SERIES) continue
            picked += best
            if (!best.title.title.movie) shows++
            if (best.personal) personal++
            ofLanguage.merge(language(best), 1, Int::plus)
            best.seeds.firstOrNull()?.let { fromSeed.merge(it.first.key, 1, Int::plus) }
            movieGenres(best.title.genres).forEach { ofGenre.merge(it, 1, Int::plus) }
        }
        return picked
    }

    /** News, talk shows, reality and soap operas are well known, but nobody starts with them unless they asked */
    private val everyday = setOf(10763, 10767, 10764, 10766)

    /**
     * Well known titles to begin with when little is known, from TMDB's lists by genre in turn. What little there is already decides
     * which of them come first.
     */
    fun beginners(
        lists: List<List<CatalogTitle>>,
        neighbours: Neighbours,
        genreTaste: Map<Int, Double>,
        likedGenres: Set<Int>,
        day: Long,
        accept: (CatalogTitle) -> Boolean,
    ): List<Candidate> =
        lists.flatMap { list -> list.filter { title -> accept(title) && title.genres.none { it in everyday && it !in likedGenres } }.mapIndexed { rank, title -> title to 1 - rank / 40.0 } }
            .distinctBy { it.first.key }
            // Being known is all there is to go by here, so it does not count against them
            .map { (title, place) ->
                val worth = ownWorth(title, genreTaste, likedGenres, ScoreWeights(popularity = 0.0))
                Candidate(title, place * worth * (1 + neighbours.fit(title)).coerceAtLeast(0.1) * dailyChange(title, day), emptyList(), personal = false)
            }
            .sortedByDescending { it.score }

    fun genresFit(hidden: Set<Int>, genres: List<Int>): Boolean = hidden.isEmpty() || genres.none { it in related(hidden) }
}
