package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Someone who watches along, with what this computer knows of them. Never leaves it, see [Pool] */
data class Seat(
    val viewer: Viewer,
    /** Null for a guest, and for a profile whose PIN was not entered */
    val profile: Profile? = null,
    val library: TasteLibrary = TasteLibrary(),
    /** Keys of titles they saw and would watch again */
    val again: Set<String> = emptySet(),
    /** What is recommended to them already */
    val suggested: List<CatalogTitle> = emptyList(),
)

/** What TMDB said about titles and words, kept while the app runs */
class TonightMemory {
    internal val facts = ConcurrentHashMap<String, CatalogFacts>()
    /** 0 for a word that is no keyword */
    internal val words = ConcurrentHashMap<String, Int>()
    @Volatile
    internal var catalog = CatalogMemory()
}

/**
 * Finds the titles for one evening: what each viewer wishes for, what several of them wish for at once, and what suits the taste of who has
 * no wish. Every title is looked up before it is in the [pool], so the hard no's and the age limit are certain and an answer needs no request.
 */
class TonightSearch(
    private val catalog: Catalog,
    private val seats: List<Seat>,
    private val memory: TonightMemory,
    private val now: Long,
    private val today: LocalDate,
    private val allows: suspend (TmdbTitle, Int) -> Boolean = ContentLimit::allows,
) {
    private val never = seats.fold(HardNo()) { all, seat -> all + seat.viewer.never }

    /** The strictest of all: the lowest age limit, and what the profiles never want to be recommended */
    private val group = Profile(
        "", "", maxAge = seats.mapNotNull { it.viewer.maxAge }.minOrNull(),
        hiddenGenres = seats.flatMap { it.profile?.hiddenGenres.orEmpty() }.toSet() +
            WishRules.unwanted(Wish(withoutGenres = never.genres, withoutMoods = never.moods, withoutTopics = never.topics)),
    )
    private val session = CatalogSession(catalog, group, memory.catalog, now, today, allows)

    private class Taster(val seat: Seat, val opinions: List<Opinion>, val taste: ProfileTaste, val known: KnownLibrary, /** Next to what they liked */ val led: Map<String, List<Pair<Opinion, Double>>>) {
        val isChild = seat.viewer.maxAge.let { it != null && it < 13 }
        /** Whether there is anything to tell their taste by */
        val isKnown = opinions.isNotEmpty() || isChild || seat.profile?.likedGenres.orEmpty().isNotEmpty() || seat.profile?.likedLanguages.orEmpty().isNotEmpty()
    }

    private var tasters = emptyList<Taster>()
    /** The titles named in wishes, by that name */
    private var examples = emptyMap<String, CatalogTitle>()
    private var words = emptyMap<String, Int>()

    /** By viewer, what was in the wish and could not be used */
    var unused = emptyMap<String, List<String>>()
        private set

    /** Moods and genres that were wished for and that the settings of a profile keep out. Does not say whose */
    var hidden = emptyList<String>()
        private set

    private val waiting = LinkedHashMap<String, PoolTitle>()
    private val looked = HashSet<String>()
    private val ready = LinkedHashMap<String, PoolTitle>()
    private var round = 0
    private var isPrepared = false
    private var isOver = false

    /** Nothing more can be found */
    val isExhausted: Boolean get() = isOver && waiting.isEmpty()

    val calls: Int get() = session.calls

    val pool: Pool get() = Pool(ready.values.toList(), words)

    /** Adds titles to the [pool] until there are [enough] more that [evening] could still show. An exception when TMDB cannot be reached */
    suspend fun find(evening: Evening, enough: Int) {
        prepare()
        var good = 0
        while (good < enough && !isExhausted) {
            nextToYes(evening)
            if (!isOver && waiting.size < enough - good) nextRound()
            // The best first, by what is known without looking them up, with what was answered so far
            val batch = TonightRules.Ranking(evening, Pool(waiting.values + ready.values, words)).let { ranking ->
                waiting.values.sortedByDescending(ranking::score).take(LOOK_UP)
            }
            batch.forEach { waiting -= it.key }
            val found = coroutineScope { batch.map { async { lookUp(it) } }.awaitAll() }.filterNotNull()
            found.forEach { ready[it.key] = it }
            good += found.count { title -> evening.answers.none { it.title == title.key } }
        }
        memory.catalog = session.remembered(tasters.flatMap { it.opinions } + examplesAsked)
    }

    private var examplesAsked = emptyList<Opinion>()

    private suspend fun prepare() {
        if (isPrepared) return
        val opinions = seats.map { Taste.opinions(it.library, now) }
        // The recommendations mostly know the library already
        val latest = opinions.flatMap { all -> all.filter { it.own && it.watched }.sortedByDescending { it.at ?: 0 }.take(LOOKUPS / seats.size) }
        val named = seats.mapNotNull { seat -> seat.viewer.wish.like?.let { it to Opinion(TitleMatch.split(it).name, TitleMatch.split(it).year, seat.viewer.wish.movie, value = 1.0, weight = 1.0) } }
        examplesAsked = named.map { it.second }
        session.lookUp(latest + examplesAsked)
        examples = named.mapNotNull { (name, opinion) -> session.found(opinion)?.let { name to it } }.toMap()
        val asked = seats.flatMap { it.viewer.wish.words }.distinct()
        words = asked.associateWith { word -> memory.words[word] ?: session.request { catalog.keyword(word) ?: 0 }?.also { memory.words[word] = it } ?: 0 }.filterValues { it != 0 }
        unused = seats.associate { seat ->
            val wish = seat.viewer.wish
            seat.viewer.id to wish.words.filter { it !in words } + listOfNotNull(wish.like.takeIf { it !in examples }) + wish.ignored
        }.filterValues { it.isNotEmpty() }
        // What is next to the ones they liked the most says a lot when there are few
        val best = opinions.flatMap { all -> all.filter { it.watched && it.weight > 0 }.sortedByDescending { it.weight }.mapNotNull(session::found).distinctBy { it.key }.take((LEADING / seats.size).coerceAtLeast(2)) }
        coroutineScope { best.map { title -> async { session.list(title.key) { catalog.recommendations(title.title) } } }.awaitAll() }
        tasters = seats.mapIndexed { index, seat ->
            val profile = seat.profile ?: Profile(seat.viewer.id, seat.viewer.name)
            val taste = RecommendationEngine.learned(seat.library, profile, opinions[index], session, Taste.showShare(opinions[index]))
            val led = HashMap<String, MutableList<Pair<Opinion, Double>>>()
            taste.rated.filter { it.first.watched && session.hasList(it.second.key) }.forEach { (opinion, title) ->
                session.titlesOf(title.key).forEachIndexed { rank, next -> led.getOrPut(next.key) { ArrayList(2) } += opinion to opinion.weight * (1 - rank / 40.0) }
            }
            Taster(seat, opinions[index], taste, taste.known, led)
        }
        hidden = seats.flatMap { WishRules.allowed(it.viewer.wish, group.copy(maxAge = null, hiddenGenres = seats.flatMap { seat -> seat.profile?.hiddenGenres.orEmpty() }.toSet())).second }.distinct()
        examples.values.forEach { example -> session.list(example.key) { catalog.recommendations(example.title) } }
        add(examples.values.flatMap { session.titlesOf(it.key) }, emptySet())
        isPrepared = true
    }

    /** The wishes that can be searched for, without what nobody understood and what is kept out anyway */
    private val wishes: List<Wish> by lazy {
        seats.map { seat ->
            val wish = seat.viewer.wish.wanted().let { it.copy(words = it.words.filter(words::containsKey), like = it.like?.takeIf(examples::containsKey), ignored = emptyList()) }
            WishRules.allowed(never.limit(wish), group.copy(maxAge = null)).first
        }
    }

    private fun isWish(wish: Wish) = !wish.wanted().copy(minutes = null, years = null).isEmpty || wish.minutes != null && never.overMinutes == null || wish.years != null && never.beforeYear == null

    /** What several want at once, as far as that can be asked for */
    private fun together(all: List<Wish>): Wish = never.limit(
        all.reduce { a, b ->
            fun overlap(x: IntRange?, y: IntRange?): IntRange? = if (x == null || y == null) x ?: y else (maxOf(x.first, y.first)..minOf(x.last, y.last)).takeIf { !it.isEmpty() }
            Wish(
                if (a.movie == null || b.movie == null) a.movie ?: b.movie else a.movie.takeIf { it == b.movie }, a.moods + b.moods, a.withoutMoods + b.withoutMoods, a.genres + b.genres, a.withoutGenres + b.withoutGenres,
                a.topics + b.topics, a.withoutTopics + b.withoutTopics, if (a.length == null || b.length == null) a.length ?: b.length else a.length.takeIf { it == b.length }, overlap(a.minutes, b.minutes),
                overlap(a.years, b.years), if (a.languages.isEmpty() || b.languages.isEmpty()) a.languages + b.languages else a.languages intersect b.languages, a.withoutLanguages + b.withoutLanguages,
                a.country ?: b.country, a.like ?: b.like, (a.words + b.words).distinct(),
            )
        },
    )

    /** The searches of one round: first exactly what was asked for, then further down the lists, then less and less of it */
    private suspend fun nextRound() {
        val steps = maxOf(0, round - 1)
        val pages = if (round == 1) 2 else 1
        fun loosened(wish: Wish): Pair<Wish, Boolean>? {
            var current = wish to false
            repeat(steps) { current = WishRules.loosen(current.first, current.second, today.year) ?: return null }
            // Giving up a length must not bring back what is too long for somebody
            return never.limit(current.first) to current.second
        }
        val own = wishes.filter(::isWish).distinct()
        val all = if (own.size < 2) null else together(own)
        val shared = if (all == null) emptyList() else listOf(all to 6) +
            if (own.size < 3) emptyList() else own.indices.flatMap { i -> own.drop(i + 1).map { listOf(own[i], it) } }.sortedByDescending { RecommendationRules.chance(it.toString()) }.take(MOST_PAIRS).map { together(it) to 1 }
        val between = if (round > 0) emptyList() else TonightRules.bridges(own, never)
        val each = own.map { it to ((SEARCHES - between.size) / own.size).coerceIn(3, WishRules.MOST_SEARCHES) }
        val searches = between + (shared + each).mapNotNull { (wish, count) -> loosened(wish)?.let { it to count } }.flatMap { (wish, count) ->
            fun lists(lessKnown: Boolean) = WishRules.searches(wish.first, wish.first.words.map(words::getValue), wish.first.like?.let(examples::get), lessKnown).map { it.discovery }
            // There are few titles with all of it, so those that not many people know are welcome right away
            if (wish.first == all) lists(false).take(count / 2) + lists(true).take(count / 2) else lists(wish.second).take(count)
        }
        val general = if (round > 1) emptyList() else byTaste(own.isEmpty())
        isOver = round > 0 && searches.isEmpty() || round >= MOST_ROUNDS
        round++
        val lists = coroutineScope {
            (searches + general).distinctBy { it.key }.map { search -> async { search to session.discover(search, if (pages > 1) Int.MAX_VALUE else 0, pages) } }.awaitAll()
        }
        lists.forEach { (search, titles) -> add(titles, search.keywords, setOfNotNull(search.country)) }
        if (round == 1) tasters.filter { !isWish(wishes[tasters.indexOf(it)]) }.forEach { taster ->
            add(taster.seat.suggested, emptySet())
            // What is next to the titles they liked, that was asked for to learn their taste
            taster.taste.rated.filter { (opinion, _) -> opinion.weight > 0 }.forEach { add(session.titlesOf(it.second.key), emptySet()) }
        }
    }

    /** Lists for who has no wish, by what they watched. For a child without any, what is made for children, and what is well known when [nobody] wishes for anything */
    private fun byTaste(nobody: Boolean): List<Discovery> = tasters.filterIndexed { index, _ -> !isWish(wishes[index]) }.flatMap { taster ->
        val shows = taster.taste.showShare
        RecommendationRules.pickLists(taster.taste.rated, true, if (shows > 0.8) 0 else 2, today.toEpochDay()) +
            RecommendationRules.pickLists(taster.taste.rated, false, if (shows > 0.4) 2 else 0, today.toEpochDay())
    } + when {
        group.maxAge != null && group.maxAge < 13 -> listOf(10751, 16).flatMap { genre -> listOf(false, true).map { Discovery(true, listOf(genre), best = it) } } + Discovery(false, listOf(10751))
        nobody -> listOf(true, false).flatMap { movie -> listOf(false, true).map { Discovery(movie, best = it) } }
        else -> emptyList()
    }

    /** What TMDB has next to the titles that got a Yes */
    private suspend fun nextToYes(evening: Evening) {
        val liked = evening.answers.filter { it.answer == Answer.Yes }.map { it.title }.distinct().filter { it in ready && !session.hasList(it) }.takeLast(3)
        coroutineScope { liked.map { key -> async { session.list(key) { catalog.recommendations(ready.getValue(key).title.title) } } }.awaitAll() }
        liked.forEach { add(session.titlesOf(it), emptySet()) }
    }

    private fun isKnown(title: CatalogTitle): Boolean = tasters.any { title.key !in it.seat.again && it.known.has(title) }

    /** [keywords] are the ones of the list, a title most likely has them. That is certain once it was looked up */
    private fun add(titles: List<CatalogTitle>, keywords: Set<Int>, countries: Set<String> = emptySet()) = titles.forEach { title ->
        val before = waiting[title.key]
        if (before != null) {
            waiting[title.key] = before.copy(keywords = before.keywords + keywords, countries = before.countries + countries)
            return@forEach
        }
        if (title.key in looked || examples.values.any { it.key == title.key } || !session.accepts(title, NOTHING) || isKnown(title)) return@forEach
        val found = PoolTitle(
            title, keywords = keywords - TonightRules.keywordsOf(never), countries = countries, like = examples.mapValues { (_, example) -> alike(title, example) },
            liking = tasters.filter { it.isKnown }.associate { it.seat.viewer.id to liking(it, title) }, because = tasters.singleOrNull()?.let { because(it, title) },
        )
        if (TonightRules.isKeptOut(never, found, yet = true)) return@forEach
        looked += title.key
        waiting[title.key] = found
    }

    /** What the lists do not say. Null when it is not for this group, or when that could not be found out */
    private suspend fun lookUp(title: PoolTitle): PoolTitle? {
        val facts = memory.facts[title.key] ?: session.request { catalog.facts(title.title.title) }?.also { memory.facts[title.key] = it } ?: return null
        val found = title.copy(minutes = facts.minutes, keywords = facts.keywords, countries = facts.countries, overview = facts.overview)
        if (TonightRules.isKeptOut(never, found) || !session.fits(title.title, NOTHING)) return null
        return found.takeIf { tasters.all { title.key in it.seat.again || session.fits(title.title, it.known) } }
    }

    private fun alike(title: CatalogTitle, example: CatalogTitle): Double {
        val near = session.titlesOf(example.key).any { it.key == title.key }
        // One title alone is a quarter at most
        val similar = (WishRules.neighboursOf(example).fit(title) * 4).coerceIn(0.0, 1.0)
        return if (near) 0.7 + 0.3 * similar else 0.7 * similar
    }

    private fun liking(taster: Taster, title: CatalogTitle): Double {
        val taste = taster.taste
        val genres = RecommendationRules.movieGenres(title.genres)
        val byGenre = if (genres.isEmpty()) 0.0 else genres.sumOf { taste.genres[it] ?: 0.0 } / genres.size
        val led = taster.led[title.key].orEmpty().sumOf { it.second }.coerceIn(-1.0, 1.0)
        val chosen = if (title.genres.any { it in RecommendationRules.related(taster.seat.profile?.likedGenres.orEmpty()) } || title.language in taster.seat.profile?.likedLanguages.orEmpty()) 0.12 else 0.0
        // Made for children comes first for a child, a silent movie is allowed too
        val young = taster.isChild && title.genres.any { it in YOUNG }
        // One or two titles say little, but it is all there is to go by
        val few = 1 + 1.5 / maxOf(1, taster.opinions.size)
        return (0.5 + few * (0.35 * taste.neighbours.fit(title) + 0.2 * byGenre + 0.15 * led) + chosen + if (young) 0.25 else 0.0).coerceIn(0.0, 1.0)
    }

    private fun because(taster: Taster, title: CatalogTitle): String? =
        (taster.led[title.key].orEmpty().filter { it.first.watched && it.second > 0.1 }.maxByOrNull { it.second }?.first ?: taster.taste.neighbours.closest(title))?.name

    companion object {
        private val NOTHING = KnownLibrary(TasteLibrary())
        private val YOUNG = setOf(10751, 16, 10762)
        /** Titles of their own to look up, and those of them to look around, for all viewers together */
        private const val LOOKUPS = 24
        private const val LEADING = 6
        /** Lists for all wishes of a round together, and for pairs of them */
        private const val SEARCHES = 16
        private const val MOST_PAIRS = 5
        private const val MOST_ROUNDS = 9
        /** Titles looked up at a time, one request each */
        private const val LOOK_UP = 8
    }
}
