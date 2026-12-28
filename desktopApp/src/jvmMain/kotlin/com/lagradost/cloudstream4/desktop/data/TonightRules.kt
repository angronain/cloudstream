package com.lagradost.cloudstream4.desktop.data

import kotlin.math.max

/**
 * Decides what a group watches: which title comes next, whose turn it is and what is on the shortlist. Nothing here uses the network, the
 * clock, the screen or the app's data, an [Evening] goes in and the next one comes out.
 *
 * How it ranks:
 * 1. Each viewer gets a happiness with each title, from 0 to about 1: mostly how much of their wish it is, then their taste and how good
 *    it is. For who has no wish their taste takes its place, and who has neither is happy with anything.
 *    A mood is met by degrees, see [Closeness]: a war comedy is a little relaxing. What a wish is really about (mood, genre, subject,
 *    language, a title it is like) comes first, and the part of that which is met the least counts for as much as their average. The
 *    length, the years and movie or show count for next to nothing in a title that has none of it.
 * 2. Their answers tonight move that. An answer counts for what the title is (genres, mood, decade, language, movie or show), and the more
 *    for what few of the other titles are. The first No to a kind is mostly about that title and only the next ones about the kind, so
 *    one never wipes out a genre. They also say which part of a wish matters: a Yes to a title without it means they can do without.
 * 3. The group's score is not the average: the least happy viewer counts for two thirds and all of them together for the rest.
 * 4. Titles much like the last ones shown wait a little.
 * 5. For wishes that clash the search also asks for what lies in between, see [bridges]. When nothing that is left does, they take turns:
 *    a title that is mostly for the one, then one that is mostly for the other.
 *
 * Hard no's, a No from anyone and the strictest age limit come before all of it, those titles are not ranked at all.
 */
object TonightRules {
    /** How much the parts of a happiness count, together 1 */
    private const val WISH = 0.62
    private const val TASTE = 0.20
    private const val WORTH = 0.18
    /** The most that answers can move a happiness, up or down */
    private const val ANSWERS = 0.45
    /** How much of the group's score is the least happy one */
    private const val LEAST = 0.65
    private const val ALIKE = 0.05
    private const val SERIES = 0.3
    /** A movie shorter than this is not what an evening is for, unless it is asked for */
    private const val TINY = 45
    /** With less than this of what they could get, a title is nothing in between for somebody */
    private const val BRIDGE = 0.35
    /** From here on a part of a wish is met */
    const val MET = 0.5

    const val UP_NEXT = 4
    const val MOST_VIEWERS = 8

    // Hard no's

    /**
     * Whether [no] keeps [title] out. A movie whose length or year nobody knows is out too when that matters, unless it is not known [yet]
     * and will be looked up.
     */
    fun isKeptOut(no: HardNo, title: PoolTitle, yet: Boolean = false): Boolean {
        val genres = WishRules.unwanted(Wish(withoutGenres = no.genres, withoutMoods = no.moods, withoutTopics = no.topics))
        val keywords = keywordsOf(no)
        return title.title.genres.any(genres::contains) || title.keywords.any(keywords::contains) || title.title.language in no.languages ||
            no.overMinutes != null && (title.minutes?.let { it > no.overMinutes } ?: (title.title.title.movie && !yet)) ||
            no.beforeYear != null && (title.title.title.year ?: 0) < no.beforeYear
    }

    fun keywordsOf(no: HardNo): Set<Int> = (no.moods.flatMap { it.against?.keywords.orEmpty() } + no.topics.flatMap { it.keywords.toList() }).toSet()

    // Wishes

    /** Each thing [wish] asks for as a wish of its own, with how well [title] meets it from 0 to 1 and how much that matters */
    internal class Met(
        val part: Wish, val fit: Double, val weight: Double,
        /** What a wish is really about. How long it is and from when only matters once a title has some of that */
        val isCore: Boolean = true,
    )

    internal fun met(wish: Wish, title: PoolTitle, words: Map<String, Int>): List<Met> = buildList {
        val of = title.title
        fun part(part: Wish, fit: Double, weight: Double) = add(Met(part, fit, weight))
        fun rest(part: Wish, fit: Double, weight: Double) = add(Met(part, fit, weight, isCore = false))
        fun either(fits: Boolean) = if (fits) 1.0 else 0.0
        wish.moods.forEach { part(Wish(moods = setOf(it)), Closeness.of(it, of, title.keywords, wish.genres), 1.0) }
        wish.genres.forEach { part(Wish(genres = setOf(it)), either(WishRules.isOfGenre(it, of, title.keywords)), 1.0) }
        wish.topics.forEach { topic -> part(Wish(topics = setOf(topic)), either(topic.keywords.any(title.keywords::contains)), 1.0) }
        wish.words.forEach { word -> words[word]?.let { part(Wish(words = listOf(word)), either(it in title.keywords), 1.0) } }
        wish.like?.let { part(Wish(like = it), title.like[it] ?: 0.0, 1.2) }
        wish.movie?.let { rest(Wish(movie = it), either(of.title.movie == it), 0.7) }
        if (wish.languages.isNotEmpty()) part(Wish(languages = wish.languages), Closeness.ofLanguages(wish.languages, title), 0.9)
        wish.country?.let { part(Wish(country = it), either(it in title.countries), 0.9) }
        WishRules.minutes(wish, of.title.movie)?.let { wanted -> rest(Wish(length = wish.length, minutes = wish.minutes), near(title.minutes, wanted, 45.0), 0.6) }
        wish.years?.let { rest(Wish(years = it), near(of.title.year, it, 15.0), 0.6) }
    }

    /** 1 within [wanted], and less the further off it is. An unknown one is given the benefit of the doubt */
    private fun near(value: Int?, wanted: IntRange, most: Double): Double {
        if (value == null) return 0.6
        val off = max(wanted.first - value, value - wanted.last)
        return if (off <= 0) 1.0 else (0.8 - off / most).coerceAtLeast(0.0)
    }

    /** From 0 to 1, how much [title] is of the wish of [viewer]. [care] is how much each part turned out to matter, 1 when nothing is known */
    private fun wishFit(viewer: Viewer, title: PoolTitle, words: Map<String, Int>, care: Map<Wish, Double> = emptyMap()): Double {
        val met = met(viewer.wish, title, words)
        // Without a wish they are easy to please, not hard
        if (met.isEmpty()) return title.liking[viewer.id]?.let { (0.8 + 0.6 * (it - 0.5)).coerceIn(0.0, 1.0) } ?: 1.0
        fun care(met: Met) = care[met.part] ?: 1.0
        // Someone who said Yes without it can do without it
        fun fit(met: Met) = met.fit + (1 - met.fit) * (1 - care(met)).coerceAtLeast(0.0) * 0.5
        fun average(parts: List<Met>) = parts.sumOf { fit(it) * it.weight * care(it) } / parts.sumOf { it.weight * care(it) }
        val (core, rest) = met.partition { it.isCore }
        if (core.isEmpty()) return average(rest)
        // "Funny" and "sad" is a wish for some of both, not for either
        val real = (average(core) + core.minOf(::fit)) / 2
        val share = core.sumOf { it.weight * care(it) } / met.sumOf { it.weight * care(it) }
        return if (rest.isEmpty()) real else share * real + (1 - share) * average(rest) * (0.1 + 0.9 * real)
    }

    // Scores

    /** What a title is worth to anybody, from 0 to 1 */
    private fun worth(title: CatalogTitle): Double {
        val known = title.votes / (title.votes + if (title.language == "en") 300.0 else 40.0)
        return ((RecommendationRules.rating(title) - 5.4) / 2.6).coerceIn(0.0, 1.0) * known
    }

    /** What an answer can be about, the same names for movies and shows */
    private fun traits(title: PoolTitle): List<String> = buildList {
        RecommendationRules.movieGenres(title.title.genres).forEach { add("genre $it") }
        Mood.entries.forEach { if (WishRules.moodOf(it, title.title, title.keywords) >= 0.7) add("mood $it") }
        Topic.entries.forEach { topic -> if (topic.keywords.any(title.keywords::contains)) add("topic $topic") }
        title.title.title.year?.let { add("decade ${it / 10}") }
        add("language ${title.title.language}")
        add("movie ${title.title.title.movie}")
    }

    /** The [first] No to something can be about anything, see above */
    private fun value(answer: Answer, first: Boolean): Double = when (answer) {
        Answer.No -> if (first) -0.25 else -1.0
        Answer.Maybe -> 0.25
        Answer.Yes -> 1.0
    }

    /** Answers that it takes to believe half of what they say */
    private const val DOUBT = 2.0

    /** Ranks the titles of one evening. Reads each only once, as this runs with every answer */
    internal class Ranking(private val evening: Evening, private val pool: Pool) {
        private val never = evening.never
        private val traits = HashMap<String, List<String>>()
        private fun traitsOf(title: PoolTitle) = traits.getOrPut(title.key) { traits(title) }

        /** The part of the pool that is like that. What all titles are, like a comedy when comedies were asked for, says nothing */
        private val share: Map<String, Double> = pool.titles.flatMap(::traitsOf).groupingBy { it }.eachCount().mapValues { it.value.toDouble() / pool.titles.size }

        /** By viewer, what their answers say about each trait, from -1 to 1 */
        private val said: Map<String, Map<String, Double>> = evening.viewers.associate { viewer ->
            val sums = HashMap<String, Double>()
            val counts = HashMap<String, Int>()
            val refused = HashSet<String>()
            evening.answers.filter { it.viewer == viewer.id }.forEach { given ->
                pool.title(given.title)?.let(::traitsOf)?.forEach { trait ->
                    sums.merge(trait, value(given.answer, given.answer != Answer.No || refused.add(trait)), Double::plus)
                    counts.merge(trait, 1, Int::plus)
                }
            }
            viewer.id to sums.mapValues { (trait, sum) -> sum / (counts.getValue(trait) + DOUBT) }
        }

        /** What the answers of [viewer] tonight say about [title], from -1 to 1 */
        fun lean(viewer: Viewer, title: PoolTitle): Double {
            val said = said.getValue(viewer.id)
            if (said.isEmpty()) return 0.0
            var sum = 0.0
            var weights = 0.0
            traitsOf(title).forEach { trait ->
                val telling = 1 - (share[trait] ?: 0.0)
                sum += telling * (said[trait] ?: 0.0)
                weights += telling
            }
            return if (weights == 0.0) 0.0 else sum / weights
        }

        /** By viewer, how much the parts of their wish turned out to matter to them */
        private val care: Map<String, Map<Wish, Double>> = evening.viewers.associate { it.id to cared(it) }

        private fun cared(viewer: Viewer): Map<Wish, Double> {
            val care = HashMap<Wish, Double>()
            fun change(part: Wish, by: Double) = care.merge(part, by) { a, b -> (a * b).coerceIn(0.3, 2.0) }
            evening.answers.filter { it.viewer == viewer.id }.forEach { given ->
                val (has, lacks) = met(viewer.wish, pool.title(given.title) ?: return@forEach, pool.words).partition { it.fit >= MET }
                when (given.answer) {
                    Answer.Yes -> lacks.forEach { change(it.part, 0.5) }
                    // All they asked for and still a No is about something else
                    Answer.No -> if (lacks.isNotEmpty() && has.isNotEmpty()) {
                        has.forEach { change(it.part, 0.8) }
                        lacks.forEach { change(it.part, 1.4) }
                    }
                    Answer.Maybe -> Unit
                }
            }
            return care
        }

        private fun wish(viewer: Viewer, title: PoolTitle) = wishFit(viewer, title, pool.words, care[viewer.id].orEmpty())

        fun happiness(viewer: Viewer, title: PoolTitle): Double =
            WISH * wish(viewer, title) + TASTE * (title.liking[viewer.id] ?: if (viewer.wish.isEmpty) 1.0 else 0.5) + WORTH * worth(title.title) + ANSWERS * lean(viewer, title)

        fun score(title: PoolTitle): Double {
            val each = evening.viewers.map { happiness(it, title) }
            val chance = 0.07 * (RecommendationRules.chance("${title.key}#${evening.seed}") - 0.5)
            val later = if (WishRules.isLaterPart(title.title)) 0.08 else 0.0
            val tiny = if (title.title.title.movie && title.minutes != null && title.minutes < TINY && evening.viewers.none { (it.wish.minutes?.last ?: TINY) < TINY }) 0.15 else 0.0
            return LEAST * each.min() + (1 - LEAST) * each.average() + chance - later - tiny
        }

        /** Everything that can still be suggested, the best first */
        val all: List<Pair<PoolTitle, Double>> by lazy {
            val answered = evening.answers.map { it.title }.toSet()
            pool.titles.filter { it.key !in answered && !isKeptOut(never, it) }.map { it to score(it) }.sortedByDescending { it.second }
        }

        /**
         * Those with a wish of their own, when nothing that is left has a real part of each: then they take turns, instead of all getting
         * what none of them wants. A part of what is possible for them, someone who asked for a lot never gets all of it.
         */
        val inTurn: List<Viewer> by lazy {
            val asking = evening.viewers.filter { !it.wish.isEmpty }
            if (all.isEmpty() || conflicts(asking).none { it.instead != null }) return@lazy emptyList()
            val possible = asking.associate { viewer -> viewer.id to all.map { wish(viewer, it.first) }.sortedDescending().take(3).average().coerceIn(0.4, 1.0) }
            if (all.any { (title) -> asking.all { wish(it, title) >= BRIDGE * possible.getValue(it.id) } }) emptyList() else asking
        }

        /** What [title] is worth when it is the turn of [viewer] */
        private fun scoreFor(viewer: Viewer, title: PoolTitle, score: Double) = 0.75 * happiness(viewer, title) + 0.25 * score

        /** The next [count] titles, not many alike in a row. [after] is what is on screen already */
        fun queue(count: Int, after: PoolTitle? = null): List<PoolTitle> {
            val shown = evening.answers.map { it.title }.distinct().takeLast(3).mapNotNull(pool::title) + listOfNotNull(after)
            val picked = ArrayList<PoolTitle>()
            // Further down nothing can catch up
            val left = all.filter { it.first.key != after?.key }.take(60).toMutableList()
            val first = evening.answers.map { it.title }.distinct().count { it != after?.key } + if (after == null) 0 else 1
            while (picked.size < count && left.isNotEmpty()) {
                val favoured = if (inTurn.isEmpty()) null else inTurn[(first + picked.size) % inTurn.size]
                val best = left.maxBy { (title, group) ->
                    val score = if (favoured == null) group else scoreFor(favoured, title, group)
                    val before = (shown + picked).takeLast(4)
                    score - before.sumOf { other ->
                        if (RecommendationRules.sameSeries(other.title.title.name, title.title.title.name)) SERIES else if (WishRules.isAlike(other.title, title.title)) ALIKE else 0.0
                    }
                }
                left -= best
                picked += best.first
            }
            return picked
        }
    }

    // The evening

    /** Titles for [evening] to look at, from what is in [pool] now. The one on screen stays, unless it cannot be suggested any more */
    fun refilled(evening: Evening, pool: Pool): Evening {
        val ranking = Ranking(evening, pool)
        val current = pool.title(evening.current)?.takeIf { !evening.isOut(it.key) && !isKeptOut(evening.never, it) && evening.viewers.any { viewer -> evening.answer(viewer.id, it.key) == null } }
            ?: ranking.queue(1).firstOrNull()
        return evening.copy(current = current?.key, next = ranking.queue(UP_NEXT, current).map { it.key })
    }

    /** [answer] of [viewer] to [title], which does not have to be the one on screen or their turn: phones answer whenever they like */
    fun answered(evening: Evening, pool: Pool, viewer: String, title: String, answer: Answer): Evening {
        if (evening.viewer(viewer) == null || pool.title(title) == null) return evening
        val given = evening.answers.filterNot { it.viewer == viewer && it.title == title } + GivenAnswer(viewer, title, answer)
        return refilled(evening.copy(answers = given, calledOn = null), pool)
    }

    /** Takes the last answer back and shows its title again */
    fun undone(evening: Evening, pool: Pool): Evening {
        val last = evening.answers.lastOrNull() ?: return evening
        return refilled(evening.copy(answers = evening.answers.dropLast(1), current = last.title, calledOn = last.viewer, step = EveningStep.Choosing, votes = emptyMap(), chosen = null), pool)
    }

    /** Someone else answers or votes first */
    fun calledOn(evening: Evening, viewer: String) = evening.copy(calledOn = viewer)

    /** What there is to vote on, [MOST_VOTED] at most */
    fun ballot(evening: Evening): List<String> = evening.shortlist.take(MOST_VOTED)

    const val MOST_VOTED = 6

    fun voting(evening: Evening) = evening.copy(step = EveningStep.Voting, votes = emptyMap(), calledOn = null, chosen = null)

    /** A vote for [title], null for none. With the last one it is decided */
    fun voted(evening: Evening, pool: Pool, viewer: String, title: String?): Evening {
        if (evening.viewer(viewer) == null) return evening
        val next = evening.copy(votes = evening.votes + (viewer to title.orEmpty()), calledOn = null)
        return if (next.viewers.all { it.id in next.votes }) decided(next, pool) else next
    }

    /** The most votes win. Without votes or with as many for each, the title whose least happy viewer is the happiest does */
    fun decided(evening: Evening, pool: Pool): Evening {
        val ballot = ballot(evening)
        val ranking = Ranking(evening, pool)
        val chosen = if (ballot.isEmpty()) ranking.queue(1).firstOrNull()?.key
        else ballot.withIndex().maxWithOrNull(
            compareBy<IndexedValue<String>> { (_, title) -> evening.votes.values.count { it == title } }.thenBy { (_, title) -> agreement(evening, title) }
                .thenBy { (_, title) -> pool.title(title)?.let(ranking::score) ?: 0.0 }.thenByDescending { it.index },
        )?.value
        return if (chosen == null) evening else evening.copy(chosen = chosen, step = EveningStep.Decided)
    }

    /** The answer of the least convinced viewer, then of all */
    private fun agreement(evening: Evening, title: String): Int =
        evening.viewers.map { evening.answer(it.id, title)?.ordinal ?: 1 }.let { it.min() * 100 + it.sum() }

    /** Without what is not known to everybody, the age limit and the taste, only what [title] is and what each one gets and gives up */
    fun suggestion(evening: Evening, pool: Pool, title: String?): Suggestion? {
        val found = pool.title(title) ?: return null
        val met = evening.viewers.associate { it.id to met(it.wish, found, pool.words) }.filterValues { it.isNotEmpty() }
        return Suggestion(
            found.title.title, found.minutes, found.title.rating, found.overview, found.because.takeIf { !evening.together },
            met.mapValues { (_, parts) -> parts.filter { it.fit >= MET }.map { it.part } }, met.mapValues { (_, parts) -> parts.filter { it.fit < MET }.map { it.part } },
        )
    }

    // Wishes that do not go together

    /** Pairs of wishes that contradict each other: one wants what another never does, or what hardly anything is at the same time */
    fun conflicts(viewers: List<Viewer>): List<Conflict> = viewers.flatMap { a ->
        viewers.filter { it.id != a.id }.flatMap { b -> refused(a.wish, b.never).map { Conflict(a.id, it, b.id) } }
    } + viewers.indices.flatMap { i ->
        viewers.drop(i + 1).mapNotNull { b -> opposites(viewers[i].wish, b.wish)?.let { (wants, instead) -> Conflict(viewers[i].id, wants, b.id, instead) } }
    }

    private fun refused(wish: Wish, no: HardNo): List<Wish> {
        val out = WishRules.unwanted(Wish(withoutGenres = no.genres, withoutMoods = no.moods, withoutTopics = no.topics))
        return wish.moods.filter { it in no.moods || it.genre in out }.map { Wish(moods = setOf(it)) } + wish.genres.filter { it in out }.map { Wish(genres = setOf(it)) } +
            wish.topics.filter { it in no.topics }.map { Wish(topics = setOf(it)) } +
            listOfNotNull(
                Wish(languages = wish.languages).takeIf { wish.languages.isNotEmpty() && no.languages.containsAll(wish.languages) },
                Wish(length = wish.length, minutes = wish.minutes).takeIf { no.overMinutes != null && (WishRules.minutes(wish, true)?.first ?: 0) >= no.overMinutes },
                Wish(years = wish.years).takeIf { no.beforeYear != null && wish.years != null && wish.years.last < no.beforeYear },
            )
    }

    private fun opposites(a: Wish, b: Wish): Pair<Wish, Wish>? {
        fun genres(mood: Mood) = RecommendationRules.related(listOfNotNull(mood.genre).toSet() + mood.movies.first().genres)
        a.moods.forEach { mood ->
            b.moods.firstOrNull { other -> other !in a.moods && mood !in b.moods && (genres(other).any(mood.never::contains) || genres(mood).any(other.never::contains)) }
                ?.let { return Wish(moods = setOf(mood)) to Wish(moods = setOf(it)) }
        }
        // "Relaxing" and a war film
        fun spoiled(mood: Mood, by: Wish) = by.genres.firstOrNull { RecommendationRules.related(setOf(it)).any(mood.never::contains) }?.let { Wish(moods = setOf(mood)) to Wish(genres = setOf(it)) }
        a.moods.firstNotNullOfOrNull { spoiled(it, b) }?.let { return it }
        b.moods.firstNotNullOfOrNull { spoiled(it, a) }?.let { (mood, genre) -> return genre to mood }
        if (a.movie != null && b.movie != null && a.movie != b.movie) return Wish(movie = a.movie) to Wish(movie = b.movie)
        if (a.languages.isNotEmpty() && b.languages.isNotEmpty() && a.languages.none(b.languages::contains)) return Wish(languages = a.languages) to Wish(languages = b.languages)
        fun apart(x: IntRange?, y: IntRange?) = x != null && y != null && (x.last < y.first || y.last < x.first)
        if (apart(a.years, b.years)) return Wish(years = a.years) to Wish(years = b.years)
        if (apart(WishRules.minutes(a, true), WishRules.minutes(b, true))) return Wish(length = a.length, minutes = a.minutes) to Wish(length = b.length, minutes = b.minutes)
        return null
    }

    /**
     * Lists of what lies between [wishes] that clash: the genre of the one with those that come close to the mood of the other, or what two
     * countries made together. At most [MOST_BRIDGES], each is a request.
     */
    fun bridges(wishes: List<Wish>, never: HardNo): List<Discovery> {
        val pairs = conflicts(wishes.mapIndexed { index, wish -> Viewer("$index", "", wish = wish) }).mapNotNull { conflict -> conflict.instead?.let { conflict.wants to it } }
        fun genreOf(wish: Wish) = wish.genres.firstOrNull() ?: wish.moods.firstOrNull()?.let { it.genre ?: it.movies.first().genres.firstOrNull() }
        fun genres(hard: Wish, soft: Wish): List<Wish> {
            val genre = genreOf(hard) ?: return emptyList()
            return soft.moods.firstOrNull()?.let(Closeness::softer).orEmpty().filter { it != genre }.take(3).map { Wish(hard.movie ?: soft.movie ?: true, genres = setOf(genre, it)) }
        }
        fun countries(a: Wish, b: Wish): List<Wish> = if (a.languages.isEmpty()) emptyList() else Closeness.countriesOf(b.languages).take(1).map { Wish(languages = a.languages, country = it) }
        // The best of the genres, there are plenty. Films of two countries are few, so all kinds of them
        val between = pairs.flatMap { (a, b) -> (genres(a, b) + genres(b, a)).map { it to false } + (countries(a, b) + countries(b, a)).map { it to true } }.distinct()
        return between.mapNotNull { (wish, rare) -> WishRules.searches(never.limit(wish), lessKnown = rare).firstOrNull()?.discovery }.distinctBy { it.key }.take(MOST_BRIDGES)
    }

    private const val MOST_BRIDGES = 6

    /** Whose turn [title] is when the wishes clash and nothing is in between, null when they do not take turns */
    fun turnOf(evening: Evening, pool: Pool, title: PoolTitle): Viewer? {
        val ranking = Ranking(evening, pool)
        return ranking.inTurn.maxByOrNull { ranking.happiness(it, title) }
    }

    /** Whether [title] does not give both what they want, so it is only what comes closest */
    fun isCompromise(conflict: Conflict, title: PoolTitle, words: Map<String, Int>): Boolean =
        listOfNotNull(conflict.wants, conflict.instead).any { wish -> met(wish, title, words).any { it.fit < MET } }

    /** Someone whose No's take out everything, after [count] titles in a row. They can be asked what they would like instead */
    fun refuses(evening: Evening, count: Int = 5): Viewer? {
        val last = evening.answers.map { it.title }.distinct().takeLast(count)
        if (last.size < count) return null
        return evening.viewers.firstOrNull { viewer -> last.all { evening.answer(viewer.id, it) == Answer.No } }
    }

    /** One letter for each, two where that is not enough to tell them apart */
    fun initials(viewers: List<Viewer>): Map<String, String> {
        fun first(name: String, count: Int) = name.trim().codePoints().limit(count.toLong()).toArray().joinToString("") { String(Character.toChars(it)) }
        val single = viewers.associate { it.id to first(it.name, 1).uppercase() }
        return viewers.associate { viewer ->
            val letter = single.getValue(viewer.id)
            viewer.id to if (single.values.count { it == letter } == 1) letter else first(viewer.name, 2).replaceFirstChar { it.uppercase() }
        }
    }
}
