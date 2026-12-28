package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

/** Titles like one that was watched, a row of its own */
data class RecommendationRow(val because: String, val items: List<Recommendation>)

/** What TMDB answered, kept so that a new list needs few requests */
data class CatalogMemory(
    /** By [Opinion.key], null if TMDB does not have it */
    val found: Map<String, CatalogTitle?> = emptyMap(),
    /** The titles of [lists], each is in many of them */
    val titles: Map<String, CatalogTitle> = emptyMap(),
    val lists: Map<String, CatalogList> = emptyMap(),
    /** English names by TMDB key, only for an app in another language */
    val english: Map<String, String> = emptyMap(),
    /** Ages by TMDB key, only the ones that are known */
    val ages: Map<String, Int> = emptyMap(),
)

/** Keys of the titles TMDB recommends next to one, or for a genre */
data class CatalogList(val keys: List<String> = emptyList(), val at: Long = 0)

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
    private val limit = Semaphore(PARALLEL)

    suspend fun build(library: TasteLibrary, profile: Profile, memory: CatalogMemory, now: Long, day: Long): RecommendationResult =
        Build(library, profile, memory, now, day).run()

    private inner class Build(val library: TasteLibrary, val profile: Profile, val memory: CatalogMemory, val now: Long, val day: Long) {
        private val calls = AtomicInteger()
        private val failed = AtomicInteger()
        private val found = HashMap(memory.found)
        private val titles = HashMap(memory.titles)
        private val lists = HashMap(memory.lists.filterValues { now - it.at in 0..LIST_AGE_MS })
        private val english = ConcurrentHashMap(memory.english)
        private val ages = ConcurrentHashMap(memory.ages)
        private val today = java.time.LocalDate.ofEpochDay(day).toString()

        /** Null when the request failed, which is not the same as an empty answer */
        private suspend fun <T : Any> ask(request: suspend () -> T?): Result<T?>? = limit.withPermit {
            calls.incrementAndGet()
            try {
                Result.success(request())
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failed.incrementAndGet()
                logError(t)
                null
            }
        }

        suspend fun run(): RecommendationResult {
            val opinions = Taste.opinions(library, now)
            val showShare = Taste.showShare(opinions)
            val liked = RecommendationRules.pickSeeds(opinions, day, SEEDS, showShare)
            val disliked = RecommendationRules.pickDislikes(opinions, day, DISLIKES)
            val byStrength = opinions.sortedByDescending { kotlin.math.abs(it.value) }
            // A few more each time, until the genres and names of the whole library are known
            val more = (opinions.filter { it.own } + byStrength).filter { it.key !in found && it !in liked && it !in disliked }.distinct().take(MORE_LOOKUPS)
            lookUp((liked + disliked + more).distinctBy { it.key })

            val known = KnownLibrary(library, opinions.mapNotNull { found[it.key] })
            val seeds = (liked + disliked).mapNotNull { opinion -> found[opinion.key]?.let { opinion to it } }.distinctBy { it.second.key }
            coroutineScope { seeds.map { (_, title) -> async { list(title.key) { catalog.recommendations(title.title) } } }.awaitAll() }
            val rated = opinions.mapNotNull { opinion -> found[opinion.key]?.let { opinion to it } }
            val taste = RecommendationRules.genreTaste(rated.filter { it.first.watched })

            val accept = { title: CatalogTitle ->
                title.title.posterPath != null && title.date != null && title.date <= today &&
                    RecommendationRules.genresFit(profile.hiddenGenres, title.genres) && !known.has(title)
            }
            val neighbours = RecommendationRules.Neighbours(rated)
            val byTaste = RecommendationRules.score(
                seeds.map { (opinion, title) -> Seed(opinion, title, titlesOf(title.key)) }, bestRated(rated, showShare, accept),
                neighbours, taste, profile.likedGenres, day, weights, accept,
            )
            val confidence = Taste.confidence(opinions)
            val personalShare = if (confidence >= SURE && byTaste.size >= ITEMS * 2) 1.0 else confidence
            val beginners = if (personalShare == 1.0 && profile.likedGenres.isEmpty()) emptyList() else {
                RecommendationRules.beginners(discover(showShare, opinions.isEmpty()), neighbours, taste, profile.likedGenres, day, accept)
            }
            val candidates = byTaste + beginners.filter { beginner -> byTaste.none { it.title.key == beginner.title.key } }
            // With nothing watched yet there is no share to follow, some of both
            val share = if (opinions.isEmpty()) 0.4 else showShare
            val allowed = check(candidates, share, known)

            val items = RecommendationRules.arrange(allowed, ITEMS, share, minOf(personalShare, if (profile.likedGenres.isEmpty()) 1.0 else 0.85))
            return RecommendationResult(items.map(::recommendation), rows(allowed, items), remembered(opinions), calls.get(), failed.get())
        }

        private fun recommendation(candidate: Candidate) = Recommendation(
            candidate.title.title, candidate.score, candidate.seeds.firstOrNull()?.first?.name ?: "", candidate.title.genres, ages[candidate.title.key],
        )

        private suspend fun lookUp(opinions: List<Opinion>) {
            coroutineScope {
                opinions.filter { it.key !in found }.map { opinion -> async { opinion.key to ask { Lookup(find(opinion)) } } }.awaitAll()
            }.forEach { (key, answer) -> answer?.getOrNull()?.let { found[key] = it.title } }
        }

        private suspend fun find(opinion: Opinion): CatalogTitle? {
            val results = catalog.search(opinion.name, opinion.year, opinion.movie)
            pickFound(results, opinion, catalog.isTranslated)?.let { return it }
            // The year can be off by one between sites, and TMDB only looks for the exact one
            if (results.isNotEmpty() || opinion.year == null || opinion.movie != true) return null
            calls.incrementAndGet()
            return pickFound(catalog.search(opinion.name, null, true), opinion, catalog.isTranslated)
        }

        private suspend fun list(key: String, request: suspend () -> List<CatalogTitle>) {
            if (synchronized(lists) { key in lists }) return
            val answer = ask(request)?.getOrNull() ?: return
            synchronized(lists) {
                answer.forEach { titles[it.key] = it }
                lists[key] = CatalogList(answer.map { it.key }, now)
            }
        }

        private fun titlesOf(key: String): List<CatalogTitle> = lists[key]?.keys.orEmpty().mapNotNull(titles::get)

        /** The best rated titles of the kinds the profile likes. Of a list of which most is known already, also what comes after */
        private suspend fun bestRated(rated: List<Pair<Opinion, CatalogTitle>>, showShare: Double, accept: (CatalogTitle) -> Boolean): List<List<CatalogTitle>> {
            val ofShows = if (showShare == 0.0) 0 else (LISTS * showShare).toInt().coerceAtLeast(2)
            val wanted = RecommendationRules.pickLists(rated, true, LISTS - ofShows, day) + RecommendationRules.pickLists(rated, false, ofShows, day)
            val hidden = RecommendationRules.related(profile.hiddenGenres)
            return coroutineScope {
                wanted.filter { it.genres.none(hidden::contains) }.map { list ->
                    async {
                        val titles = ArrayList<CatalogTitle>()
                        for (page in 1..MAX_PAGES) {
                            val discovery = list.copy(withoutGenres = hidden, maxAge = profile.maxAge, page = page)
                            list(discovery.key) { catalog.discover(discovery) }
                            val more = synchronized(lists) { titlesOf(discovery.key) }
                            titles += more
                            if (more.size < 20 || titles.count(accept) >= NEW_PER_LIST) break
                        }
                        titles
                    }
                }.awaitAll()
            }
        }

        /** Well known titles of the genres the profile likes, or of all when it chose none */
        private suspend fun discover(showShare: Double, nothingYet: Boolean): List<List<CatalogTitle>> {
            // Children's shows and movies have genres of their own, without those most of what is popular is not for them
            val young = if (profile.maxAge != null && profile.maxAge < 13) listOf(10751, 16, 10762) else emptyList()
            val genres = profile.likedGenres.sorted().ifEmpty { young }
            fun wanted(movie: Boolean): List<List<Int>> = RecommendationRules.related(genres.toSet()).filter { it in if (movie) MOVIE_GENRES else SHOW_GENRES }
                .sortedBy { RecommendationRules.chance("$it@${day / 7}") }.take(GENRES).map { listOf(it) }.ifEmpty { listOf(emptyList()) }

            val hidden = RecommendationRules.related(profile.hiddenGenres)
            val kinds = if (nothingYet) listOf(true, false) else listOfNotNull(true.takeIf { showShare < 1 }, false.takeIf { showShare > 0 })
            val wanted = kinds.flatMap { movie -> wanted(movie).map { Discovery(movie, it, withoutGenres = hidden, maxAge = profile.maxAge) } }
            coroutineScope { wanted.map { async { list(it.key) { catalog.discover(it) } } }.awaitAll() }
            return wanted.map { titlesOf(it.key) }
        }

        /** The best of [candidates] that are certainly right for the profile, asking TMDB where its lists do not say */
        private suspend fun check(candidates: List<Candidate>, showShare: Double, known: KnownLibrary): List<Candidate> {
            if (profile.maxAge == null && !catalog.isTranslated) return candidates
            suspend fun fits(title: CatalogTitle): Boolean {
                if (profile.maxAge != null) {
                    val age = ages[title.key] ?: ask { ageOf(title.title) }?.getOrNull()?.also { ages[title.key] = it }
                    if (!RecommendationRules.ageFits(profile.maxAge, age)) return false
                }
                // The library mostly has English names. TMDB gives the translated and the original one, for a movie in English that is it
                if (catalog.isTranslated && title.language != "en" && known.mayHave(title.title)) {
                    val name = english[title.key] ?: ask { catalog.englishName(title.title) }?.getOrNull()?.also { english[title.key] = it }
                    if (name != null && known.has(name, title.title)) return false
                }
                return true
            }
            val (movies, shows) = candidates.sortedBy { !it.personal }.partition { it.title.title.movie }
            // In small groups, and no more than needed: with an age limit each one is a request
            suspend fun some(from: List<Candidate>, need: Int): List<Candidate> {
                val good = ArrayList<Candidate>()
                for (group in from.take(need * 2).chunked(12)) {
                    if (good.size >= need) break
                    good += coroutineScope { group.map { async { it.takeIf { fits(it.title) } } }.awaitAll() }.filterNotNull()
                }
                return good
            }
            val count = if (profile.maxAge != null) CHECKED else CHECKED_NAMES
            return (some(movies, ((1 - showShare) * count).toInt()) + some(shows, (showShare * count).toInt())).sortedByDescending { it.score }
        }

        /** Rows for single titles, of what is not in the list already */
        private fun rows(candidates: List<Candidate>, items: List<Candidate>): List<RecommendationRow> {
            val taken = items.map { it.title.key }.toMutableSet()
            val bySeed = LinkedHashMap<Opinion, MutableList<Candidate>>()
            candidates.forEach { candidate -> candidate.seeds.filter { it.first.watched }.forEach { bySeed.getOrPut(it.first) { ArrayList() } += candidate } }
            // The latest that was watched here, then another liked one that changes from day to day
            val latest = bySeed.keys.filter { it.own && it.at != null }.sortedByDescending { it.at }.take(3)
            val others = (bySeed.keys - latest.toSet()).filter { it.value >= 0.75 }.sortedByDescending { RecommendationRules.chance("${it.key}@$day") }
            val rows = ArrayList<RecommendationRow>()
            for (group in listOf(latest, others + latest.drop(1))) {
                for (seed in group) {
                    if (rows.any { it.because == seed.name }) continue
                    val row = RecommendationRules.arrange(bySeed.getValue(seed).filter { it.title.key !in taken }, ROW_ITEMS, if (seed.movie == false) 1.0 else 0.0)
                    if (row.size < MIN_ROW) continue
                    taken += row.map { it.title.key }
                    rows += RecommendationRow(seed.name, row.map { recommendation(it).copy(because = seed.name) })
                    break
                }
            }
            return rows
        }

        /** What is worth keeping: titles still in the library, and the lists used last */
        private fun remembered(opinions: List<Opinion>): CatalogMemory {
            val names = opinions.map { it.key }.toSet()
            val kept = lists.entries.sortedByDescending { it.value.at }.take(MAX_LISTS).associate { it.key to it.value }
            val used = kept.values.flatMap { it.keys }.toSet()
            return CatalogMemory(
                found.filterKeys { it in names }, titles.filterKeys { it in used }, kept, english.filterKeys { it in used }, ages.filterKeys { it in used },
            )
        }
    }

    /** So that "not on TMDB" can be told from no answer */
    private class Lookup(val title: CatalogTitle?)

    companion object {
        const val PARALLEL = 4
        const val ITEMS = 40
        const val SEEDS = 36
        const val DISLIKES = 6
        const val MORE_LOOKUPS = 20
        /** Lists of best rated titles, and how far to go into one until there is enough new in it */
        private const val LISTS = 8
        private const val MAX_PAGES = 3
        private const val NEW_PER_LIST = 8
        /** From this much known, about 25 titles, nothing is added only because it is well known */
        private const val SURE = 0.9
        private const val GENRES = 4
        /** Titles checked before choosing, more than are shown so there is something to choose from */
        private const val CHECKED = 60
        /** The same for names, where only the few that are not in English are a request */
        private const val CHECKED_NAMES = 240
        private const val ROW_ITEMS = 15
        private const val MIN_ROW = 6
        private const val MAX_LISTS = 300
        private const val LIST_AGE_MS = 21L * 24 * 60 * 60 * 1000

        val MOVIE_GENRES = setOf(28, 12, 16, 35, 80, 99, 18, 10751, 14, 36, 27, 10402, 9648, 10749, 878, 10770, 53, 10752, 37)
        val SHOW_GENRES = setOf(10759, 16, 35, 80, 99, 18, 10751, 10762, 9648, 10763, 10764, 10765, 10766, 10767, 10768, 37)

        /** Which of the [results] of a search the user means, null when none clearly is */
        internal fun pickFound(results: List<CatalogTitle>, opinion: Opinion, translated: Boolean): CatalogTitle? {
            opinion.tmdbId?.let { id -> results.firstOrNull { it.title.id == id && (opinion.movie == null || it.title.movie == opinion.movie) }?.let { return it } }
            val candidates = results.map { TitleCandidate(it.title.id, it.title.movie, it.names, it.title.year) }
            TitleMatch.pick(candidates, opinion.name, opinion.year)?.let { match ->
                return results.first { it.title.id == match.id && it.title.movie == match.movie }
            }
            // TMDB also searches names it does not show, like the English one of a French movie. The year says if that is it
            val first = results.firstOrNull() ?: return null
            return first.takeIf { if (opinion.year == null) translated else first.title.year != null && TitleMatch.yearFits(opinion.year, first.title.year) }
        }
    }
}
