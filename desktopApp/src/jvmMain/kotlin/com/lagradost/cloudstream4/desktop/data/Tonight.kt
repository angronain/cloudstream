package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore

/** What someone says to a title, only for tonight. A [No] is not a thumb down: it can be a great film for another day */
enum class Answer { No, Maybe, Yes }

/** What someone will not watch tonight, whatever the others want. Unlike a [Wish] nothing of it is ever given up */
data class HardNo(
    /** Ids of the genres of movies on TMDB */
    val genres: Set<Int> = emptySet(),
    /** Only those that can be kept out, see [Mood.against] */
    val moods: Set<Mood> = emptySet(),
    val topics: Set<Topic> = emptySet(),
    /** ISO 639-1 */
    val languages: Set<String> = emptySet(),
    /** Nothing longer than this. Of a show it is an episode */
    val overMinutes: Int? = null,
    /** Nothing from before this year */
    val beforeYear: Int? = null,
) {
    @get:JsonIgnore
    val isNothing: Boolean get() = this == HardNo()

    /** Both at once, the stricter of two limits */
    operator fun plus(other: HardNo) = HardNo(
        genres + other.genres, moods + other.moods, topics + other.topics, languages + other.languages,
        listOfNotNull(overMinutes, other.overMinutes).minOrNull(), listOfNotNull(beforeYear, other.beforeYear).maxOrNull(),
    )

    /** One thing that is not wanted, to show, and what is left [without] it */
    data class Part(val title: String, val without: HardNo)

    fun parts(): List<Part> = buildList {
        moods.forEach { add(Part(tr("Not: {0}", it.title), copy(moods = moods - it))) }
        genres.forEach { add(Part(tr("Not: {0}", Wish.genreName(it)), copy(genres = genres - it))) }
        topics.forEach { add(Part(tr("Not: {0}", it.title), copy(topics = topics - it))) }
        if (languages.isNotEmpty()) add(Part(tr("Not: {0}", languages.map(::languageName).distinct().joinToString(", ")), copy(languages = emptySet())))
        overMinutes?.let { add(Part(tr("Never over {0} min", it), copy(overMinutes = null))) }
        beforeYear?.let { add(Part(tr("Never before {0}", it.toString()), copy(beforeYear = null))) }
    }

    /** The searches of [wish] with this kept out. What contradicts it is dropped from the wish, a no counts more */
    fun limit(wish: Wish): Wish {
        val minutes = overMinutes?.let { most ->
            val asked = wish.minutes ?: WishRules.minutes(wish, true)
            when {
                asked == null || asked.first >= most -> Wish.atMost(most)
                asked.last > most -> asked.first..most
                else -> wish.minutes
            }
        } ?: wish.minutes
        val years = beforeYear?.let { first ->
            val asked = wish.years
            if (asked == null || asked.last < first) Wish.since(first) else maxOf(asked.first, first)..asked.last
        } ?: wish.years
        val out = RecommendationRules.related(genres)
        return wish.copy(
            moods = wish.moods.filter { it !in moods && it.genre !in out }.toSet(), withoutMoods = wish.withoutMoods + moods,
            genres = wish.genres.filter { it !in out }.toSet(), withoutGenres = wish.withoutGenres + genres,
            topics = wish.topics - topics, withoutTopics = wish.withoutTopics + topics,
            languages = wish.languages - languages, withoutLanguages = wish.withoutLanguages + languages,
            minutes = minutes, length = wish.length.takeIf { minutes == null }, years = years,
        )
    }

    companion object {
        /** What is too long, and too old, when someone only says so */
        const val LONG = 120
        const val OLD = 1990

        /** The part of a wish that says what is not wanted, as in "funny, no horror" */
        fun of(wish: Wish) = HardNo(wish.withoutGenres, wish.withoutMoods.filter { it.against != null }.toSet(), wish.withoutTopics, wish.withoutLanguages)

        /** Reads "horror, too long, French" as what is not wanted, and gives back what nothing can be done with */
        fun read(text: String, thisYear: Int): Pair<HardNo, List<String>> {
            val wish = WishParser.parse(text, thisYear)
            val (moods, unclear) = (wish.moods + wish.withoutMoods).partition { it.against != null }
            // "Over two hours" and "not over two hours" mean the same here
            val over = wish.minutes?.let { if (it.first > 0 && it.last > 1000) it.first else it.last.takeIf { _ -> it.first == 0 } }
            val old = wish.years?.let { if (it.first == 0) it.last + 1 else it.first.takeIf { _ -> it.last > 3000 } }
            // "Old" is a lot further back in a wish than it is as a reason not to watch something
            val no = HardNo(
                wish.genres + wish.withoutGenres, moods.toSet(), wish.topics + wish.withoutTopics, wish.languages + wish.withoutLanguages,
                over ?: LONG.takeIf { wish.length == WishLength.Long }, if (old == 1980 && "80" !in text) OLD else old,
            )
            return no to unclear.map { it.title } + wish.words + wish.ignored + listOfNotNull(wish.like)
        }
    }
}

/** Someone who watches along: a profile of this app or a guest with only a name */
data class Viewer(
    val id: String,
    val name: String,
    /** Null for a guest */
    val profileId: String? = null,
    /** Whether the taste of the profile may be used, for one with a PIN only after that was entered */
    val opened: Boolean = false,
    /** The age limit of the profile, which counts whether it is [opened] or not */
    val maxAge: Int? = null,
    /** What they want, nothing in it is an absolute must */
    val wish: Wish = Wish(),
    val never: HardNo = HardNo(),
)

data class GivenAnswer(val viewer: String, /** Key of a title, like "movie:1" */ val title: String, val answer: Answer)

enum class EveningStep {
    /** Everybody says what they feel like */
    Wishes,
    /** One title at a time */
    Choosing,
    /** One tap each on what is on the shortlist */
    Voting,
    Decided,
}

/**
 * Choosing together what to watch, from who is there to what it became. Plain data without anything of this computer in it, so that it
 * can be saved, or sent to a phone that votes from the sofa. It has what people said tonight and nothing of what a profile watched or
 * rated: that is only in the [Pool], which stays here. Changed with [TonightRules].
 */
data class Evening(
    val viewers: List<Viewer>,
    val step: EveningStep = EveningStep.Wishes,
    /** In the order they were given */
    val answers: List<GivenAnswer> = emptyList(),
    /** The title everybody is looking at */
    val current: String? = null,
    /** What comes after it, as far as it is shown */
    val next: List<String> = emptyList(),
    /** Someone who answers before it is their turn */
    val calledOn: String? = null,
    /** The title each of them voted for, "" for no vote */
    val votes: Map<String, String> = emptyMap(),
    val chosen: String? = null,
    /** Another one each evening, so the same wish does not lead to the same titles */
    val seed: Long = 0,
) {
    @get:JsonIgnore
    val together: Boolean get() = viewers.size > 1

    /** The strictest limit of all counts */
    @get:JsonIgnore
    val maxAge: Int? get() = viewers.mapNotNull { it.maxAge }.minOrNull()

    /** What nobody has to put up with: the hard no's of all */
    @get:JsonIgnore
    val never: HardNo get() = viewers.fold(HardNo()) { all, viewer -> all + viewer.never }

    fun viewer(id: String?): Viewer? = viewers.firstOrNull { it.id == id }

    fun answer(viewer: String, title: String): Answer? = answers.lastOrNull { it.viewer == viewer && it.title == title }?.answer

    /** One No is enough */
    fun isOut(title: String): Boolean = answers.any { it.title == title && it.answer == Answer.No }

    /**
     * Whose turn it is. The first one to answer changes with each title, so it is not always the same person who decides before the
     * others. Null when all did.
     */
    @get:JsonIgnore
    val turn: Viewer?
        get() = when (step) {
            EveningStep.Choosing -> {
                val title = current ?: return null
                val waiting = inTurn(answers.map { it.title }.filter { it != title }.distinct().size).filter { answer(it.id, title) == null }
                waiting.firstOrNull { it.id == calledOn } ?: waiting.firstOrNull()
            }
            EveningStep.Voting -> viewers.filter { it.id !in votes }.let { left -> left.firstOrNull { it.id == calledOn } ?: left.firstOrNull() }
            else -> null
        }

    private fun inTurn(first: Int) = viewers.indices.map { viewers[(it + first) % viewers.size] }

    /**
     * What somebody liked and nobody said No to: first the titles whose least convinced viewer is the most convinced, then by all of
     * them together. The one that is still being asked about is not on it.
     */
    @get:JsonIgnore
    val shortlist: List<String>
        get() = answers.map { it.title }.distinct().filter { it != current || step != EveningStep.Choosing }.filter { !isOut(it) }
            .sortedWith(compareByDescending<String> { title -> viewers.minOf { points(it.id, title) } }.thenByDescending { title -> viewers.sumOf { points(it.id, title) } })

    private fun points(viewer: String, title: String): Int = answer(viewer, title)?.ordinal ?: 1

    /** Everybody said Yes */
    fun isAgreed(title: String): Boolean = viewers.all { answer(it.id, title) == Answer.Yes }
}

/** A title that could be watched tonight, with all it takes to rank it without asking anyone */
data class PoolTitle(
    val title: CatalogTitle,
    /** Of a movie or of an episode, null when TMDB does not know */
    val minutes: Int? = null,
    val keywords: Set<Int> = emptySet(),
    val countries: Set<String> = emptySet(),
    val overview: String? = null,
    /** From 0 to 1, how much it is like the titles that were named in wishes, by that name */
    val like: Map<String, Double> = emptyMap(),
    /** From 0 to 1, how much each viewer would like it by what they watched and rated. Without those that nothing is known of */
    val liking: Map<String, Double> = emptyMap(),
    /** The title of their own that led to it. Only for someone who chooses alone, it would tell the others what was watched */
    val because: String? = null,
) {
    @get:JsonIgnore
    val key: String get() = title.key
}

/**
 * The titles of the evening. They never leave this computer and are never shown as they are: [PoolTitle.liking] comes from what people
 * watched and rated. What may be seen by everybody is in a [Suggestion].
 */
data class Pool(
    val titles: List<PoolTitle> = emptyList(),
    /** Ids of keywords of TMDB for the words of wishes that nobody translated */
    val words: Map<String, Int> = emptyMap(),
) {
    private val byKey by lazy { titles.associateBy { it.key } }

    fun title(key: String?): PoolTitle? = byKey[key]
}

/** One title as it is shown to everybody, on this screen or another */
data class Suggestion(
    val title: TmdbTitle,
    val minutes: Int?,
    val rating: Double,
    val overview: String?,
    val because: String?,
    /** What each viewer with a wish gets of it, by their id and one part of the wish at a time */
    val gets: Map<String, List<Wish>>,
    /** And what they give up */
    val givesUp: Map<String, List<Wish>>,
)

/** Two wishes that do not go together */
data class Conflict(
    val viewer: String,
    /** What they want */
    val wants: Wish,
    val other: String,
    /** What the other one wants instead, null when they said No to it */
    val instead: Wish? = null,
)
