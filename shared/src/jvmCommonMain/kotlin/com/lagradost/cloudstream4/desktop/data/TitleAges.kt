package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A title whose rating is asked for, on a computer, phone or TV */
interface TitleToRate {
    val name: String
    val year: Int?
    /** Null when it is not known if it is a movie or a show */
    val movie: Boolean?
    val tmdbId: Int?
    val imdbId: String?
    /** The extension it is from, null for a title of TMDB itself, whose id is then sure */
    val apiName: String?
}

/** Finds the ages titles are rated for, a few requests at a time, and keeps them in [store] */
class TitleAges(
    private val store: Store,
    private val source: Source,
    private val country: () -> String = { Locale.getDefault().country },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** TMDB as this needs it, so it can be tested without the network */
    interface Source {
        /** Titles named like [name], best known first, in [language], null for the app's */
        suspend fun candidates(name: String, year: Int?, movie: Boolean?, language: String?): List<TitleCandidate>
        suspend fun otherNames(candidate: TitleCandidate): List<String>
        suspend fun byImdbId(imdbId: String): TitleCandidate?
        suspend fun byId(id: Int, movie: Boolean): TitleCandidate
        /** By country code */
        suspend fun ratings(id: Int, movie: Boolean): Map<String, List<String>>
        /** Languages to search in besides the app's */
        fun otherLanguages(title: TitleToRate): List<String>
    }

    /** Where the answers are kept, by key. One that cannot be read is null. */
    interface Store {
        fun keys(): Collection<String>
        fun lookup(key: String): Lookup?
        fun ratings(key: String): Ratings?
        fun set(key: String, value: Lookup)
        fun set(key: String, value: Ratings)
        fun remove(key: String)
    }

    /** Which titles of TMDB a name can be, as "movie:1" */
    @Serializable
    data class Lookup(val titles: List<String>, val at: Long)

    @Serializable
    data class Ratings(val byCountry: Map<String, List<String>>, val at: Long)

    private val lookups = ConcurrentHashMap<String, Lookup>()
    private val ratings = ConcurrentHashMap<String, Ratings>()

    init {
        store.keys().forEach { key ->
            // Long after it stopped being used
            fun keep(at: Long) = (now() - at < FORGET_MS).also { if (!it) store.remove(key) }
            if (key.startsWith(LOOKUP)) store.lookup(key)?.takeIf { keep(it.at) }?.let { lookups[key.removePrefix(LOOKUP)] = it }
            else store.ratings(key)?.takeIf { keep(it.at) }?.let { ratings[key] = it }
        }
    }

    private fun key(title: TitleToRate) = listOf(title.name.trim().lowercase(), title.year, title.movie, title.tmdbId, title.imdbId).joinToString("|") { it?.toString().orEmpty() }

    private fun titleKey(id: Int, movie: Boolean) = (if (movie) "movie:" else "tv:") + id

    private fun ageOf(ratings: Ratings) = AgeRating.age(ratings.byCountry, country())

    private fun isFresh(lookup: Lookup) = now() - lookup.at < if (lookup.titles.isEmpty()) NOT_FOUND_MS else FOUND_MS

    private fun isFresh(ratings: Ratings) = now() - ratings.at < if (ageOf(ratings) == null) NOT_FOUND_MS else FOUND_MS

    /** The ages of every title it could be, if they are all known already. An old answer is still one */
    fun known(title: TitleToRate): List<Int?>? {
        val titles = if (title.isSure) listOf(titleKey(title.tmdbId!!, title.movie!!)) else lookups[key(title)]?.takeIf { it.titles.isNotEmpty() || isFresh(it) }?.titles
        return titles?.map { id -> ageOf(ratings[id]?.takeIf { ageOf(it) != null || isFresh(it) } ?: return null) }
    }

    private val TitleToRate.isSure get() = apiName == null && tmdbId != null && movie != null

    private val limit = Semaphore(PARALLEL)
    /** The same title is often in several rows, it is only asked for once */
    private val running = ConcurrentHashMap<String, Mutex>()

    private val failures = AtomicInteger()
    @Volatile
    private var pausedUntil = 0L

    /** Empty when it is not found or TMDB does not answer, which is tried again the next time */
    suspend fun find(title: TitleToRate): List<Int?> {
        val key = key(title)
        return running.getOrPut(key) { Mutex() }.withLock {
            val ids = if (title.isSure) listOf(titleKey(title.tmdbId!!, title.movie!!)) else {
                val saved = lookups[key]
                if (saved != null && isFresh(saved)) saved.titles
                else request { search(title) }?.also { save(key, Lookup(it, now())) } ?: saved?.titles ?: return@withLock emptyList()
            }
            ids.map { id ->
                val saved = ratings[id]
                val found = if (saved != null && isFresh(saved)) saved
                else request { Ratings(source.ratings(id.substringAfter(':').toInt(), id.startsWith("movie:")), now()) }?.also { save(id, it) } ?: saved
                found?.let(::ageOf)
            }
        }
    }

    private fun save(key: String, lookup: Lookup) {
        lookups[key] = lookup
        store.set(LOOKUP + key, lookup)
    }

    private fun save(id: String, found: Ratings) {
        ratings[id] = found
        store.set(id, found)
    }

    /** Null when it failed. After several failures in a row, as without a connection, nothing is asked for a while */
    private suspend fun <T> request(block: suspend () -> T): T? = limit.withPermit {
        if (now() < pausedUntil) return@withPermit null
        try {
            block().also { failures.set(0) }
        } catch (t: Throwable) {
            if (t is CancellationException && t !is kotlinx.coroutines.TimeoutCancellationException) throw t
            logError(t)
            if (failures.incrementAndGet() >= MAX_FAILURES) {
                failures.set(0)
                pausedUntil = now() + PAUSE_MS
            }
            null
        }
    }

    private suspend fun search(title: TitleToRate): List<String> {
        fun List<TitleCandidate>.keys() = map { titleKey(it.id, it.movie) }
        val name = TitleMatch.split(title.name).name
        title.imdbId?.takeIf { Regex("""tt\d{5,}""").matches(it) }?.let { imdbId -> source.byImdbId(imdbId)?.let { return listOf(it).keys() } }
        val id = title.tmdbId
        val movie = title.movie
        if (id != null && movie != null) {
            // Movies and shows are numbered apart, a movie the extension calls a show would be something else entirely
            val match = source.byId(id, movie)
            if (TitleMatch.fits(name, title.year, match) || (title.year != null && match.year == title.year)) return listOf(match).keys()
        }
        val year = title.year ?: TitleMatch.split(title.name).year
        val seen = ArrayList<TitleCandidate>()
        suspend fun matching(filterYear: Int?, language: String?): List<TitleCandidate> {
            val results = source.candidates(name, filterYear, title.movie, language)
            seen += results
            return couldBe(results, title.name, year)
        }
        // With the year first, a remake nobody knows is far down the results otherwise
        if (year != null && title.movie == true) matching(year, null).let { if (it.isNotEmpty()) return it.keys() }
        matching(null, null).let { if (it.isNotEmpty()) return it.keys() }
        // The extension's name is in its own language whatever the app's is
        source.otherLanguages(title).forEach { language -> matching(null, language).let { if (it.isNotEmpty()) return it.keys() } }
        // Found by another of its names, like the Japanese one of an anime
        val likely = seen.firstOrNull { TitleMatch.yearFits(year, it.year) } ?: return emptyList()
        return if (source.otherNames(likely).any { TitleMatch.sameName(it, name) }) listOf(likely).keys() else emptyList()
    }

    companion object {
        /** [ages] are those of every title it could be, null for one without a rating */
        fun isAllowed(ages: List<Int?>, maxAge: Int): Boolean = ages.isNotEmpty() && ages.all { it != null && it <= maxAge }

        /** What the keys of a [Lookup] start with */
        const val LOOKUP = "name:"
        private const val PARALLEL = 4
        private const val MAX_FAILURES = 5
        private const val PAUSE_MS = 30_000L
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val FOUND_MS = 60 * DAY_MS
        private const val NOT_FOUND_MS = 3 * DAY_MS
        private const val FORGET_MS = 180 * DAY_MS

        /**
         * Which of [candidates] the title [name] can be. Only those of the very same name, a similar one can be about
         * anything. Several are left when nothing tells them apart, then all of them have to be allowed. One that hardly
         * anybody knows next to another does not count: a card without a year would never be shown otherwise, and the
         * page behind it, which does say the year, is checked again.
         */
        fun couldBe(candidates: List<TitleCandidate>, name: String, year: Int?): List<TitleCandidate> {
            val parts = TitleMatch.split(name)
            val named = candidates.distinctBy { it.movie to it.id }.filter { candidate ->
                candidate.names.any { TitleMatch.sameName(it, parts.name) || TitleMatch.sameName(it, name) } &&
                    (parts.country == null || candidate.countries.isEmpty() || parts.country in candidate.countries) &&
                    // The year of a show can be the one of its latest season
                    (year == null || candidate.year == null || if (candidate.movie) abs(candidate.year - year) <= 1 else candidate.year <= year + 1)
            }
            val exact = named.filter { it.movie && year != null && it.year == year }
            val possible = if (exact.isNotEmpty() && named.all { it.movie }) exact else named
            val most = possible.maxOfOrNull { it.votes } ?: return emptyList()
            return possible.filter { it.votes * 5 >= most }.take(5)
        }
    }
}
