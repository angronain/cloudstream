package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** What was found for a wish */
data class WishResult(
    /** The best first */
    val candidates: List<Candidate>,
    /** The wish it is for, without what is in [hidden] and [unused] */
    val wish: Wish,
    val loosened: List<Loosened> = emptyList(),
    /** How many of [loosened] it took to find a title, by its key. None for the others */
    val steps: Map<String, Int> = emptyMap(),
    /** What is left of [wish] after each of [loosened], itself first */
    val stages: List<Wish> = listOf(wish),
    /** Keys of the titles that really are like the one that was named, and do not only have a genre in common */
    val alike: Set<String> = emptySet(),
    /** Names of moods and genres this profile never gets */
    val hidden: List<String> = emptyList(),
    /** Words that nothing could be done with */
    val unused: List<String> = emptyList(),
    val memory: CatalogMemory = CatalogMemory(),
    val calls: Int = 0,
) {
    fun loosenedFor(title: CatalogTitle): Int = steps[title.key] ?: 0
}

/** Finds titles for a wish, for one profile: never one that it knows, that is hidden from it or that is for older people */
class WishEngine(
    private val catalog: Catalog,
    private val allows: suspend (TmdbTitle, Int) -> Boolean = ContentLimit::allows,
) {
    /** Keywords TMDB has for a word, kept while the app runs. 0 for none */
    private val keywords = ConcurrentHashMap<String, Int>()
    private val lengths = ConcurrentHashMap<String, Int>()

    /** An exception when TMDB cannot be reached */
    suspend fun find(asked: Wish, library: TasteLibrary, profile: Profile, memory: CatalogMemory, now: Long, today: LocalDate): WishResult {
        val session = CatalogSession(catalog, profile, memory, now, today, allows)
        val opinions = Taste.opinions(library, now)
        val (wish, hidden) = WishRules.allowed(asked, profile)
        // Nothing is left of the wish, anything else would not be what was asked for
        if (hidden.isNotEmpty() && wish.moods.isEmpty() && wish.genres.isEmpty() && wish.topics.isEmpty() && wish.like == null) return WishResult(emptyList(), wish, hidden = hidden)

        // The recommendations mostly know the library already
        val latest = opinions.filter { it.own && it.watched }.sortedByDescending { it.at ?: 0 }.take(LOOKUPS)
        val example = wish.like?.let { Opinion(TitleMatch.split(it).name, TitleMatch.split(it).year, wish.movie, value = 1.0, weight = 1.0) }
        session.lookUp(latest + listOfNotNull(example))
        val like = example?.let(session::found)
        val words = wish.words.associateWith { word -> keywords[word] ?: session.request { catalog.keyword(word) ?: 0 }?.also { keywords[word] = it } ?: 0 }
        val unused = words.filterValues { it == 0 }.keys.toList() + listOfNotNull(wish.like.takeIf { like == null }) + wish.ignored
        val understood = wish.copy(like = wish.like.takeIf { like != null }, words = wish.words - unused.toSet(), ignored = emptyList())
        // Any movie at all is not what someone meant who asked for something nobody knows
        if (understood.isEmpty || unused.isNotEmpty() && understood.copy(movie = null).isEmpty) return WishResult(emptyList(), understood, hidden = hidden, unused = unused, calls = session.calls)

        val taste = RecommendationEngine.learned(library, profile, opinions, session, Taste.showShare(opinions))
        val seeds = taste.rated.filter { it.first.watched && session.hasList(it.second.key) }.map { (opinion, title) -> Seed(opinion, title, session.titlesOf(title.key)) }
        if (like != null) session.list(like.key) { catalog.recommendations(like.title) }

        var current = understood
        var lessKnown = false
        val loosened = ArrayList<Loosened>()
        val stages = arrayListOf(understood)
        val found = LinkedHashMap<String, WishRules.Found>()
        var good = emptyList<Candidate>()
        while (true) {
            val lists = coroutineScope {
                WishRules.searches(current, current.words.map(words::getValue), like, lessKnown).map { search -> async { search.weight to session.discover(search.discovery) } }.awaitAll()
            }
            // What TMDB has next to a title is the closest to it
            val next = if (like == null) emptyList() else listOf(1.3 to session.titlesOf(like.key).filter { WishRules.fits(current, it) })
            val unwanted = WishRules.unwanted(current)
            val more = WishRules.merge(next + lists, loosened.size).filter {
                it.title.key !in found && session.accepts(it.title, taste.known) && it.title.key != like?.key && it.title.language !in current.withoutLanguages &&
                    it.title.genres.none(unwanted::contains)
            }
            more.forEach { found[it.title.key] = it }
            val ranked = session.check(WishRules.rank(more, taste, seeds, profile, like), CHECKED, taste.known)
            good = good + ofLength(ranked, current, session)
            if (good.size >= ENOUGH || loosened.size == MOST_LOOSENED) break
            val (looser, known, what) = WishRules.loosen(current, lessKnown, today.year) ?: break
            current = looser
            lessKnown = known
            loosened += what
            stages += looser
        }
        val likeIt = like?.let(WishRules::neighboursOf)
        val nextTo = like?.let { session.titlesOf(it.key) }.orEmpty().map { it.key }.toSet()
        return WishResult(
            good, understood, if (good.isEmpty()) emptyList() else loosened, good.associate { it.title.key to found.getValue(it.title.key).loosened }, stages,
            if (likeIt == null) emptySet() else good.map { it.title }.filter { it.key in nextTo || likeIt.closest(it) != null }.map { it.key }.toSet(), hidden, unused,
            session.remembered(opinions), session.calls,
        )
    }

    /** The best of [ranked] that really are as long as was asked for, one request for each. TMDB's own search is not strict */
    private suspend fun ofLength(ranked: List<Candidate>, wish: Wish, session: CatalogSession): List<Candidate> {
        if (wish.length == null && wish.minutes == null) return ranked
        val good = ArrayList<Candidate>()
        for (group in ranked.chunked(CatalogSession.PARALLEL * 2)) {
            if (good.size >= MEASURED) break
            good += coroutineScope {
                group.map { candidate ->
                    async {
                        val title = candidate.title.title
                        val minutes = lengths[title.key] ?: session.request { catalog.minutes(title) }?.also { lengths[title.key] = it }
                        candidate.takeIf { minutes == null || minutes in WishRules.minutes(wish, title.movie)!! }
                    }
                }.awaitAll()
            }.filterNotNull()
        }
        return good
    }

    private companion object {
        const val LOOKUPS = 12
        /** Titles to have something to choose from, and "another one" a few times */
        const val ENOUGH = 6
        const val CHECKED = 36
        const val MEASURED = 14
        const val MOST_LOOSENED = 5
    }
}
