package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

/** A title to suggest, [because] is the title the user knows that led to it the most, empty if none did */
data class Recommendation(
    val title: TmdbTitle,
    val score: Double,
    val because: String = "",
    /** TMDB genre ids */
    val genres: List<Int> = emptyList(),
    /** The youngest age it is for, null when it was not asked or is not known */
    val age: Int? = null,
)

data class RecommendationResult(
    val items: List<Recommendation>,
    val rows: List<RecommendationRow>,
    val memory: CatalogMemory,
    /** Requests made, and how many of them failed */
    val calls: Int,
    val failed: Int,
)

/** Builds the suggestions of one profile: asks TMDB about a part of its library and lets [RecommendationRules] choose */
class RecommendationEngine(
    private val catalog: Catalog,
    private val weights: ScoreWeights = ScoreWeights(),
    /** The youngest age a title is for, null when that is not known. Only asked for profiles with an age limit */
    private val ageOf: suspend (TmdbTitle) -> Int?,
) {
    fun session(profile: Profile, memory: CatalogMemory, now: Long, today: LocalDate) = CatalogSession(catalog, profile, memory, now, today, ageOf)

    /** An exception when TMDB cannot be reached. Another [turn] on the same day gives another list */
    suspend fun build(library: TasteLibrary, profile: Profile, memory: CatalogMemory, now: Long, today: LocalDate, turn: Int = 0): RecommendationResult =
        Build(library, profile, session(profile, memory, now, today), now, today.toEpochDay() + turn * 5L).run()

    private inner class Build(library: TasteLibrary, val profile: Profile, val session: CatalogSession, now: Long, val day: Long) {
        val opinions = Taste.opinions(library, now)
        val library = library

        suspend fun run(): RecommendationResult {
            // One movie more or less is no reason to only show those, or to leave the other out
            val showShare = if (opinions.isEmpty()) 0.4 else Taste.showShare(opinions)
            val liked = RecommendationRules.pickSeeds(opinions, day, SEEDS, showShare)
            val disliked = RecommendationRules.pickDislikes(opinions, day, DISLIKES)
            session.lookUp(liked + disliked + moreToLearn(opinions, session, liked + disliked))
            val taste = learned(library, profile, opinions, session, showShare)
            val accept = { title: CatalogTitle -> session.accepts(title, taste.known) }

            val seeds = (liked + disliked).mapNotNull { opinion -> session.found(opinion)?.let { opinion to it } }.distinctBy { it.second.key }
            coroutineScope { seeds.map { (_, title) -> async { session.list(title.key) { catalog.recommendations(title.title) } } }.awaitAll() }
            val short = shortMovies(taste)
            val byTaste = RecommendationRules.score(
                seeds.map { (opinion, title) -> Seed(opinion, title, session.titlesOf(title.key)) }, bestRated(taste, accept) + inLanguages(taste, accept) + listOf(short),
                taste.neighbours, taste.genres, profile.likedGenres, day, weights, profile.likedLanguages, accept,
            )

            val confidence = Taste.confidence(opinions)
            val personalShare = if (confidence >= SURE && byTaste.size >= ITEMS * 2) 1.0 else confidence
            val beginners = if (personalShare == 1.0 && profile.likedGenres.isEmpty() && profile.likedLanguages.isEmpty()) emptyList() else {
                RecommendationRules.beginners(wellKnown(taste), taste.neighbours, taste.genres, profile.likedGenres, day, accept)
            }
            val candidates = byTaste + beginners.filter { beginner -> byTaste.none { it.title.key == beginner.title.key } }
            val count = if (profile.maxAge != null) CHECKED else CHECKED_NAMES
            val (movies, shows) = mixed(candidates, personalShare).partition { it.title.title.movie }
            val allowed = session.check(movies, ((1 - showShare) * count).toInt(), taste.known) + session.check(shows, (showShare * count).toInt(), taste.known)

            // What the profile chose itself always has a place
            val asked = profile.likedGenres.isNotEmpty() || profile.likedLanguages.isNotEmpty()
            val items = RecommendationRules.arrange(allowed, ITEMS, showShare, if (asked) minOf(personalShare, 0.85) else personalShare, taste.languages)
            val rows = RecommendationRows.pick(
                allowed, items, short.map { it.key }.toSet(), taste.rated, profile.likedGenres, taste.languages, showShare, day,
            )
            return RecommendationResult(
                items.map(::recommendation),
                rows.map { RecommendationRow(it.kind, it.items.map(::recommendation), it.name, it.genre, it.language) },
                session.remembered(opinions), session.calls, session.failed,
            )
        }

        private fun recommendation(candidate: Candidate) = Recommendation(
            candidate.title.title, candidate.score, candidate.seeds.firstOrNull()?.first?.name ?: "", candidate.title.genres, session.age(candidate.title),
        )

        /** Both kinds in turn, so the ones that are well known are checked too when not many are */
        private fun mixed(candidates: List<Candidate>, personalShare: Double): List<Candidate> {
            val (personal, known) = candidates.partition { it.personal }
            if (known.isEmpty()) return personal
            val every = (known.size * personalShare / (1 - personalShare).coerceAtLeast(0.05)).coerceAtLeast(1.0)
            return (personal.mapIndexed { i, it -> i / every to it } + known.mapIndexed { i, it -> i.toDouble() / known.size to it }).sortedBy { it.first }.map { it.second }
        }

        private fun kinds(showShare: Double) = listOfNotNull(true.takeIf { showShare < 0.93 }, false.takeIf { showShare > 0.07 })

        /** The best rated titles of the kinds the profile likes. Of a list of which most is known already, also what comes after */
        private suspend fun bestRated(taste: ProfileTaste, accept: (CatalogTitle) -> Boolean): List<List<CatalogTitle>> {
            val ofShows = if (taste.showShare < 0.07) 0 else (LISTS * taste.showShare).roundToInt().coerceIn(1, LISTS)
            val wanted = RecommendationRules.pickLists(taste.rated, true, LISTS - ofShows, day) + RecommendationRules.pickLists(taste.rated, false, ofShows, day)
            val hidden = RecommendationRules.related(profile.hiddenGenres)
            return coroutineScope {
                wanted.filter { it.genres.none(hidden::contains) }.map { async { session.discover(it, NEW_PER_LIST, MAX_PAGES, accept) } }.awaitAll()
            }
        }

        /** Titles in the languages the profile watches a lot: TMDB recommends mostly English ones, whatever they are next to */
        private suspend fun inLanguages(taste: ProfileTaste, accept: (CatalogTitle) -> Boolean): List<List<CatalogTitle>> {
            val wanted = taste.languages.filter { it.key != "en" && it.key != Taste.OTHER && it.value >= 0.1 }.flatMap { (language, share) ->
                kinds(taste.showShare).flatMap { movie ->
                    // Twice as many as it takes, to have something to choose from
                    val need = (share * ITEMS * 2 * if (movie) 1 - taste.showShare else taste.showShare).roundToInt()
                    listOf(true, false).map { best -> Discovery(movie, language = language, best = best) to need }
                }
            }
            return coroutineScope { wanted.map { (list, need) -> async { session.discover(list, need, MAX_PAGES, accept) } }.awaitAll() }
        }

        /** For an evening without much time, only for who watches movies */
        private suspend fun shortMovies(taste: ProfileTaste): List<CatalogTitle> {
            if (taste.showShare > 0.8 || taste.rated.count { it.second.title.movie && it.first.value > 0.3 } < 3) return emptyList()
            val language = taste.languages.maxBy { it.value }.key.takeIf { it != Taste.OTHER && it != "en" }
            val genre = RecommendationRows.strongGenres(taste.rated, profile.likedGenres, day).firstOrNull()
            return session.discover(Discovery(true, listOfNotNull(genre.takeIf { language == null }), language, best = true, maxMinutes = SHORT_MINUTES))
        }

        /** Well known titles of the genres and languages the profile likes, and of all */
        private suspend fun wellKnown(taste: ProfileTaste): List<List<CatalogTitle>> {
            // Children's shows and movies have genres of their own, without those most of what is popular is not for them
            val young = if (profile.maxAge != null && profile.maxAge < 13) listOf(10751, 16, 10762) else emptyList()
            val chosen = profile.likedGenres.sorted().ifEmpty { young }
            fun genres(movie: Boolean): List<Int> {
                val ids = if (movie) MOVIE_GENRES else SHOW_GENRES
                if (chosen.isNotEmpty()) return RecommendationRules.related(chosen.toSet()).filter { it in ids }.sortedBy { RecommendationRules.draw("genre:$it", day) }.take(GENRES)
                // The first titles already say something
                return taste.rated.filter { it.first.value > 0.3 }.flatMap { it.second.genres }.filter { it in ids && it != 18 }
                    .groupingBy { it }.eachCount().entries.sortedByDescending { it.value + RecommendationRules.draw("genre:${it.key}", day) }.take(2).map { it.key }
            }
            val languages = taste.languages.filter { it.key != "en" && it.key != Taste.OTHER && it.value >= 0.2 }.keys
            val wanted = kinds(taste.showShare).flatMap { movie ->
                languages.map { Discovery(movie, language = it) } + genres(movie).map { Discovery(movie, listOf(it)) } +
                    if (chosen.isEmpty()) listOf(Discovery(movie)) else emptyList()
            }
            return coroutineScope { wanted.map { async { session.discover(it) } }.awaitAll() }
        }
    }

    companion object {
        const val ITEMS = 40
        const val SEEDS = 36
        const val DISLIKES = 6
        private const val MORE_LOOKUPS = 20
        private const val MORE_OWN_LOOKUPS = 60
        /** Lists of best rated titles, and how far to go into one until there is enough new in it */
        private const val LISTS = 8
        private const val MAX_PAGES = 3
        private const val NEW_PER_LIST = 8
        /** From this much known, about 25 titles, nothing is added only because it is well known */
        private const val SURE = 0.9
        private const val GENRES = 4
        /** Titles checked before choosing, more than are shown so there is something to choose from */
        private const val CHECKED = 90
        /** The same for names, where only the few that are not in English are a request */
        private const val CHECKED_NAMES = 300
        private const val SHORT_MINUTES = 95

        val MOVIE_GENRES = setOf(28, 12, 16, 35, 80, 99, 18, 10751, 14, 36, 27, 10402, 9648, 10749, 878, 10770, 53, 10752, 37)
        val SHOW_GENRES = setOf(10759, 16, 35, 80, 99, 18, 10751, 10762, 9648, 10763, 10764, 10765, 10766, 10767, 10768, 37)

        /** Some more titles each time, until the genres and names of the whole library are known. What was watched here comes first */
        fun moreToLearn(opinions: List<Opinion>, session: CatalogSession, already: List<Opinion>): List<Opinion> {
            val left = opinions.filter { !session.isLookedUp(it) } - already.toSet()
            return left.filter { it.own }.sortedByDescending { it.at ?: 0 }.take(MORE_OWN_LOOKUPS) +
                left.filter { !it.own }.sortedByDescending { abs(it.value) }.take(MORE_LOOKUPS)
        }

        fun learned(library: TasteLibrary, profile: Profile, opinions: List<Opinion>, session: CatalogSession, showShare: Double): ProfileTaste {
            val rated = opinions.mapNotNull { opinion -> session.found(opinion)?.let { opinion to it } }
            return ProfileTaste(opinions, rated, KnownLibrary(library, rated.map { it.second }), showShare, profile.likedLanguages)
        }
    }
}
