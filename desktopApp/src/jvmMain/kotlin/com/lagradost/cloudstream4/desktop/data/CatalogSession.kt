package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

/** Keys of the titles TMDB recommends next to one, or has for a genre */
data class CatalogList(val keys: List<String> = emptyList(), val at: Long = 0)

/** What is known of a profile's taste: its opinions with the titles they are about */
class ProfileTaste(
    val opinions: List<Opinion>,
    val rated: List<Pair<Opinion, CatalogTitle>>,
    val known: KnownLibrary,
    val showShare: Double,
    likedLanguages: Set<String>,
) {
    val neighbours = RecommendationRules.Neighbours(rated)
    val genres = RecommendationRules.genreTaste(rated.filter { it.first.watched })
    val languages = Taste.languages(rated, likedLanguages)
}

/** Asks TMDB, a few requests at a time and nothing twice. One is used for each list that is made */
class CatalogSession(
    val catalog: Catalog,
    private val profile: Profile,
    memory: CatalogMemory,
    private val now: Long,
    today: LocalDate,
    private val ageOf: suspend (TmdbTitle) -> Int?,
) {
    private val limit = Semaphore(PARALLEL)
    private val asked = AtomicInteger()
    private val answered = AtomicInteger()
    private val failures = AtomicInteger()
    val calls: Int get() = asked.get()
    val failed: Int get() = failures.get()

    // An empty map entry stands for "not on TMDB", which a concurrent map cannot hold
    private val found: MutableMap<String, Lookup> = ConcurrentHashMap(memory.found.mapValues { Lookup(it.value) })
    private val titles: MutableMap<String, CatalogTitle> = ConcurrentHashMap(memory.titles)
    private val lists: MutableMap<String, CatalogList> = ConcurrentHashMap(memory.lists.filterValues { now - it.at in 0..LIST_AGE_MS })
    private val english = ConcurrentHashMap(memory.english)
    private val ages = ConcurrentHashMap(memory.ages)
    private val today = today.toString()

    private class Lookup(val title: CatalogTitle?)

    /** Null when the request failed, which is not the same as an empty answer. Gives up when nothing gets through, as without internet */
    private suspend fun <T> ask(request: suspend () -> T): Result<T>? = limit.withPermit {
        if (failures.get() >= PARALLEL && answered.get() == 0) throw IOException("TMDB does not answer")
        asked.incrementAndGet()
        try {
            Result.success(request()).also { answered.incrementAndGet() }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            failures.incrementAndGet()
            logError(t)
            null
        }
    }

    fun found(opinion: Opinion): CatalogTitle? = found[opinion.key]?.title

    fun isLookedUp(opinion: Opinion): Boolean = opinion.key in found

    suspend fun lookUp(opinions: List<Opinion>) = coroutineScope {
        opinions.distinctBy { it.key }.filter { !isLookedUp(it) }.map { opinion ->
            async { find(opinion)?.let { found[opinion.key] = it } }
        }.awaitAll()
        Unit
    }

    /** Null when a request failed, it is asked again another time then */
    private suspend fun find(opinion: Opinion): Lookup? {
        val results = ask { catalog.search(opinion.name, opinion.year, opinion.movie) }?.getOrNull() ?: return null
        pickFound(results, opinion)?.let { return Lookup(it) }
        // The year can be off by one between sites, and TMDB only looks for the exact one
        val more = if (results.isEmpty() && opinion.year != null && opinion.movie == true) {
            ask { catalog.search(opinion.name, null, true) }?.getOrNull() ?: return null
        } else results
        pickFound(more, opinion)?.let { return Lookup(it) }
        // TMDB also searches names it does not show, like a romanised one. Ask which it has before taking one that is named otherwise
        val likely = more.firstOrNull { TitleMatch.yearFits(opinion.year, it.title.year) } ?: return Lookup(null)
        val names = ask { catalog.otherNames(likely) }?.getOrNull() ?: return null
        return Lookup(likely.takeIf { names.any { name -> TitleMatch.sameName(name, opinion.name) } })
    }

    /** Asks for a list unless it is known, [titlesOf] then has it */
    suspend fun list(key: String, request: suspend () -> List<CatalogTitle>) {
        if (key in lists) return
        val answer = ask(request)?.getOrNull() ?: return
        answer.forEach { titles[it.key] = it }
        lists[key] = CatalogList(answer.map { it.key }, now)
    }

    fun titlesOf(key: String): List<CatalogTitle> = lists[key]?.keys.orEmpty().mapNotNull(titles::get)

    fun hasList(key: String): Boolean = key in lists

    /** [discovery] with what the profile never wants, page by page until [enough] of its titles are accepted */
    suspend fun discover(discovery: Discovery, enough: Int = 0, pages: Int = 1, accept: (CatalogTitle) -> Boolean = { true }): List<CatalogTitle> {
        val all = ArrayList<CatalogTitle>()
        for (page in discovery.page until discovery.page + pages) {
            val wanted = discovery.copy(withoutGenres = RecommendationRules.related(profile.hiddenGenres), maxAge = profile.maxAge, page = page)
            list(wanted.key) { catalog.discover(wanted) }
            val more = titlesOf(wanted.key)
            all += more
            if (more.size < PAGE || all.count(accept) >= enough) break
        }
        return all
    }

    /** Whether [title] can be suggested, by what TMDB's lists say about it. [check] is needed too */
    fun accepts(title: CatalogTitle, known: KnownLibrary): Boolean = title.title.posterPath != null && title.date != null && title.date <= today &&
        RecommendationRules.genresFit(profile.hiddenGenres, title.genres) && !known.has(title)

    fun age(title: CatalogTitle): Int? = ages[title.key]

    /** Asks what the lists do not say: the age it is for, and its English name when the library could have it under that */
    private suspend fun fits(title: CatalogTitle, known: KnownLibrary): Boolean {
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

    /** The first [need] of [candidates] that are right for the profile. In small groups: with an age limit each one is a request */
    suspend fun check(candidates: List<Candidate>, need: Int, known: KnownLibrary): List<Candidate> {
        if (profile.maxAge == null && !catalog.isTranslated) return candidates
        val good = ArrayList<Candidate>()
        for (group in candidates.take(need * 2).chunked(12)) {
            if (good.size >= need) break
            good += coroutineScope { group.map { async { it.takeIf { fits(it.title, known) } } }.awaitAll() }.filterNotNull()
        }
        return good
    }

    /** What is worth keeping: titles still in the library, and the lists asked for last */
    fun remembered(opinions: List<Opinion>): CatalogMemory {
        val names = opinions.map { it.key }.toSet()
        val kept = lists.entries.sortedByDescending { it.value.at }.take(MAX_LISTS).associate { it.key to it.value }
        val used = kept.values.flatMap { it.keys }.toSet()
        return CatalogMemory(
            found.filterKeys { it in names }.mapValues { it.value.title }, titles.filterKeys { it in used }, kept,
            english.filterKeys { it in used }, ages.filterKeys { it in used },
        )
    }

    companion object {
        const val PARALLEL = 4
        /** Titles on a page of TMDB */
        const val PAGE = 20
        private const val MAX_LISTS = 300
        private const val LIST_AGE_MS = 21L * 24 * 60 * 60 * 1000

        /** Which of the [results] of a search the user means, null when none clearly is */
        internal fun pickFound(results: List<CatalogTitle>, opinion: Opinion): CatalogTitle? {
            opinion.tmdbId?.let { id -> results.firstOrNull { it.title.id == id && (opinion.movie == null || it.title.movie == opinion.movie) }?.let { return it } }
            val candidates = results.map { TitleCandidate(it.title.id, it.title.movie, it.names, it.title.year) }
            val match = TitleMatch.pick(candidates, opinion.name, opinion.year) ?: return null
            return results.first { it.title.id == match.id && it.title.movie == match.movie }
        }
    }
}
