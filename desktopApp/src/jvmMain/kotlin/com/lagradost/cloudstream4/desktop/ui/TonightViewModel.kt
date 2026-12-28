package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.Conflict
import com.lagradost.cloudstream4.desktop.data.Evening
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.Pool
import com.lagradost.cloudstream4.desktop.data.PoolTitle
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Seat
import com.lagradost.cloudstream4.desktop.data.Suggestion
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TonightMemory
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.TonightSearch
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishParser
import com.lagradost.cloudstream4.desktop.data.title
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.random.Random

/** The last answer, for as long as something more can be said about its title */
data class AfterAnswer(
    val viewer: Viewer,
    val title: PoolTitle,
    val answer: Answer,
    val step: Step = Step.Offered,
) {
    enum class Step {
        Offered,
        /** They saw it. Would they watch it again? */
        Again,
        /** Something lasting was saved */
        NeverAgain, Seen,
    }

    /** Only a profile that is open has something to save it in */
    val canLast: Boolean get() = viewer.opened
}

data class TonightState(
    val evening: Evening,
    /** Whose wish is asked for */
    val asking: String,
    /** What is being typed, it becomes a part of their wish when it is read */
    val text: String = "",
    val noText: String = "",
    /** What was typed as not wanted and nothing can be done with */
    val unclear: List<String> = emptyList(),
    val isLooking: Boolean = false,
    val isOffline: Boolean = false,
    /** More is looked for, while titles are shown */
    val isFilling: Boolean = false,
    /** Never to be shown as it is, see [Pool] */
    val pool: Pool = Pool(),
    /** What was in the wishes and could not be used */
    val unused: List<String> = emptyList(),
    /** What was wished for and the settings of a profile keep out */
    val hidden: List<String> = emptyList(),
    val after: AfterAnswer? = null,
) {
    val asked: Viewer get() = evening.viewer(asking) ?: evening.viewers.first()

    val card: Suggestion? by lazy { TonightRules.suggestion(evening, pool, if (evening.step == EveningStep.Decided) evening.chosen else evening.current) }
    val upNext: List<PoolTitle> by lazy { evening.next.mapNotNull(pool::title) }
    val shortlist: List<PoolTitle> by lazy { evening.shortlist.mapNotNull(pool::title) }

    /** Wishes that do not go together, at the start and only when it makes a difference */
    val conflict: Conflict? by lazy {
        if (evening.answers.distinctBy { it.title }.size >= 3) null
        else TonightRules.conflicts(evening.viewers).firstOrNull { it.instead == null || pool.title(evening.current)?.let { title -> TonightRules.isCompromise(it, title, pool.words) } == true }
    }

    /** Whom the current title is for, when nothing is in between and they take turns */
    val turnOf: Viewer? by lazy { pool.title(evening.current)?.let { TonightRules.turnOf(evening, pool, it) } }
}

/**
 * Choosing what to watch, for the active profile alone or with others. What is decided is in [TonightRules], this has what belongs to this
 * computer: the profiles, the search and what is saved for good.
 */
class TonightViewModel(
    private val scope: CoroutineScope,
    private val seed: () -> Long = Random::nextLong,
    private val newSearch: (List<Seat>, TonightMemory) -> TonightSearch = { seats, memory -> TonightSearch(TmdbCatalog, seats, memory, System.currentTimeMillis(), LocalDate.now()) },
) {
    private val _state = MutableStateFlow(start())
    val state: StateFlow<TonightState> = _state.asStateFlow()

    private var job: Job? = null
    private var search: TonightSearch? = null
    /** What was found in the background, for the next answer: nothing moves while someone looks at it */
    private var incoming: Pool? = null
    private var memory = I18n.current to TonightMemory()
    /** Takes back what was saved for good after the last answer */
    private var undoLasting: (() -> Unit)? = null
    private var usedAt = System.currentTimeMillis()

    private fun viewer(profile: Profile, opened: Boolean) = Viewer(profile.id, profile.title, profile.id, opened, profile.maxAge)

    private fun start(): TonightState = Profiles.active.value.let { TonightState(Evening(listOf(viewer(it, true)), seed = seed()), it.id) }

    @Synchronized
    private fun change(transform: (TonightState) -> TonightState) {
        usedAt = System.currentTimeMillis()
        _state.value = transform(_state.value)
    }

    private fun changeEvening(transform: (Evening) -> Evening) = change { it.copy(evening = transform(it.evening)) }

    /** Answers only count for one evening, also when the app is never closed */
    fun opened(now: Long = System.currentTimeMillis()) {
        if (now - usedAt > EVENING_MS) restart()
    }

    fun restart() {
        job?.cancel()
        search = null
        incoming = null
        undoLasting = null
        change { start() }
    }

    // Who is watching

    /** Someone else watches too. The taste of a profile with a PIN is only used once that was entered, see [open] */
    fun add(profile: Profile) = changeViewers { if (it.any { viewer -> viewer.id == profile.id }) it else it + viewer(profile, opened = profile.pin == null) }

    /** The PIN of [profileId] was entered */
    fun open(profileId: String) = changeViewers { viewers -> viewers.map { if (it.profileId == profileId) it.copy(opened = true) else it } }

    fun addGuest(name: String) {
        val clean = name.trim().take(30)
        if (clean.isNotEmpty()) changeViewers { viewers -> viewers + Viewer("guest:" + generateSequence(1) { it + 1 }.first { n -> viewers.none { it.id == "guest:$n" } }, clean) }
    }

    /** Never the profile this is for, its age limit always counts */
    fun remove(id: String) = changeViewers { viewers -> viewers.filter { it.id != id || it.id == viewers.first().id } }

    /** What was found and answered was for the others */
    private fun changeViewers(transform: (List<Viewer>) -> List<Viewer>) = change { state ->
        val viewers = transform(state.evening.viewers).take(TonightRules.MOST_VIEWERS)
        if (viewers == state.evening.viewers) return@change state
        job?.cancel()
        incoming = null
        val evening = Evening(viewers, seed = state.evening.seed)
        state.copy(evening = evening, asking = state.asking.takeIf { evening.viewer(it) != null } ?: viewers.first().id, pool = Pool(), after = null)
    }

    // What they want

    fun type(text: String) = change { it.copy(text = text) }

    fun typeNo(text: String) = change { it.copy(noText = text) }

    fun wish(wish: Wish) = changeAsked { it.copy(wish = wish) }

    fun never(never: HardNo) = changeAsked { it.copy(never = never) }

    private fun changeAsked(transform: (Viewer) -> Viewer) = change { state -> state.with(state.asking, transform) }

    private fun TonightState.with(id: String, transform: (Viewer) -> Viewer) =
        copy(evening = evening.copy(viewers = evening.viewers.map { if (it.id == id) transform(it) else it }))

    /** What was typed becomes part of the wish. A "no horror" in it is a hard no */
    private fun TonightState.read(): TonightState {
        val year = LocalDate.now().year
        val typed = if (text.isBlank()) Wish() else WishParser.parse(text, year)
        val (no, unclear) = if (noText.isBlank()) HardNo() to emptyList() else HardNo.read(noText, year)
        return with(asking) { it.copy(wish = (it.wish + typed).wanted(), never = it.never + HardNo.of(typed) + no) }.copy(text = "", noText = "", unclear = unclear)
    }

    /** Reads what is not wanted without going on, so that it can be seen what it was taken for */
    fun readNo() = change { state -> state.copy(text = "").read().copy(text = state.text) }

    /** The wish of someone else, to go on with or to change */
    fun ask(id: String) = change { it.read().copy(asking = id) }

    /** On to the next one, or to the titles after the last */
    fun next() {
        change { it.read() }
        val state = _state.value
        val index = state.evening.viewers.indexOfFirst { it.id == state.asking }
        val following = state.evening.viewers.getOrNull(index + 1)
        when {
            // They should know that something is not kept out, going on once more accepts it
            state.unclear.isNotEmpty() -> Unit
            following != null -> change { it.copy(asking = following.id) }
            else -> find()
        }
    }

    /** Back to the wishes, first of whose turn it is */
    fun changeWishes(id: String? = null) = change {
        val viewers = it.evening.viewers
        it.copy(evening = it.evening.copy(step = EveningStep.Wishes), asking = id ?: viewers.first().id, isOffline = false, unclear = emptyList())
    }

    /** Takes a part out of what [viewer] wants while titles are shown. What is there is ranked again at once, more is looked for quietly */
    fun withdraw(viewer: String, wish: Wish? = null, never: HardNo? = null) {
        change { state ->
            val next = state.with(viewer) { it.copy(wish = wish ?: it.wish, never = never ?: it.never) }
            next.copy(evening = TonightRules.refilled(next.evening, next.pool))
        }
        find(quietly = true)
    }

    // Looking for titles

    private fun seats(evening: Evening): List<Seat> = evening.viewers.map { viewer ->
        val profile = Profiles.list.value.firstOrNull { it.id == viewer.profileId }
        // Nothing of a profile is read before its PIN
        if (profile == null || !viewer.opened) return@map Seat(viewer)
        val saved = Recommendations.saved(profile)
        Seat(viewer, profile, Recommendations.library(profile), dataOf(viewer)?.watchAgain?.value.orEmpty(), saved.items.mapNotNull { saved.memory.titles[it.title.key] })
    }

    private fun memoryOf(evening: Evening): TonightMemory {
        val language = I18n.current
        // TMDB answers in the language of the app
        if (memory.first != language) memory = language to TonightMemory()
        val saved = evening.viewers.filter { it.opened }.mapNotNull { viewer -> Profiles.list.value.firstOrNull { it.id == viewer.profileId } }.map { Recommendations.saved(it).memory }
        return memory.second.also { it.catalog = saved.fold(CatalogMemory(), CatalogMemory::plus) + it.catalog }
    }

    fun find(quietly: Boolean = false) {
        job?.cancel()
        incoming = null
        // An age limit can have changed since they were added, what was checked for the last one is of no use then
        val limits = _state.value.evening.viewers.map { viewer -> Profiles.list.value.firstOrNull { it.id == viewer.profileId }?.let { viewer.copy(maxAge = it.maxAge) } ?: viewer }
        if (limits != _state.value.evening.viewers) change { it.copy(evening = Evening(limits, seed = it.evening.seed), pool = Pool()) }
        val evening = _state.value.evening
        if (!quietly) {
            undoLasting = null
            change { it.copy(isLooking = true, isOffline = false, after = null, evening = it.evening.copy(votes = emptyMap(), chosen = null)) }
        }
        job = scope.launch(Dispatchers.IO) {
            try {
                val search = newSearch(seats(evening), memoryOf(evening)).also { search = it }
                search.find(evening, FIRST)
                ensureActive()
                if (quietly) offer(search.pool)
                else change { state ->
                    val pool = merged(search.pool, state.pool)
                    // Something that was fine before can be a hard no now
                    val answers = state.evening.answers.filter { given -> pool.title(given.title)?.let { !TonightRules.isKeptOut(state.evening.never, it) } == true }
                    state.copy(
                        evening = TonightRules.refilled(state.evening.copy(step = EveningStep.Choosing, answers = answers, current = null, calledOn = null), pool), pool = pool, isLooking = false, isFilling = true,
                        unused = search.unused.values.flatten().distinct(), hidden = search.hidden,
                    )
                }
                fill(search)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logError(t)
                if (!quietly) change { it.copy(isLooking = false, isOffline = true) }
            }
        }
    }

    /** [new] titles, and those of [old] that were answered already or are still good */
    private fun merged(new: Pool, old: Pool): Pool {
        val keys = new.titles.mapTo(HashSet()) { it.key }
        return Pool(new.titles + old.titles.filter { it.key !in keys }, old.words + new.words)
    }

    /** Looks for more until there are plenty, some at a time as there may be little left to look at */
    private suspend fun fill(search: TonightSearch) {
        try {
            while (!search.isExhausted) {
                val left = TonightRules.Ranking(_state.value.evening, merged(search.pool, _state.value.pool)).all.size
                if (left >= PLENTY) break
                change { it.copy(isFilling = true) }
                search.find(_state.value.evening, minOf(PLENTY - left, FIRST))
                currentCoroutineContext().ensureActive()
                offer(search.pool)
            }
        } finally {
            change { it.copy(isFilling = false) }
        }
    }

    /** Titles for the next answer. Right away only when there is nothing to look at, or too little next to it */
    @Synchronized
    private fun offer(pool: Pool) {
        val state = _state.value
        if (state.evening.step == EveningStep.Choosing && state.upNext.size < TonightRules.UP_NEXT) change { it.copy(pool = merged(pool, it.pool)).refilled() }
        else incoming = pool
    }

    private fun TonightState.refilled() = copy(evening = TonightRules.refilled(evening, pool))

    private fun fillIfLow() {
        val search = search ?: return
        val state = _state.value
        if (job?.isActive == true || search.isExhausted || TonightRules.Ranking(state.evening, state.pool).all.size >= LOW) return
        job = scope.launch(Dispatchers.IO) {
            try {
                fill(search)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Without internet there still is what was found before, the next answer tries again
                logError(t)
            }
        }
    }

    // Answers

    /** The answer of whose turn it is to the title on screen */
    fun answer(answer: Answer) {
        val before = _state.value
        val viewer = before.evening.turn ?: return
        val title = before.pool.title(before.evening.current) ?: return
        if (before.evening.step != EveningStep.Choosing || before.isLooking) return
        change { state ->
            undoLasting = null
            val pool = incoming?.let { merged(it, state.pool) } ?: state.pool
            incoming = null
            state.copy(evening = TonightRules.answered(state.evening, pool, viewer.id, title.key, answer), pool = pool, after = AfterAnswer(viewer, title, answer))
        }
        fillIfLow()
    }

    fun callOn(viewer: String) = changeEvening { TonightRules.calledOn(it, viewer) }

    /** First what was saved for good, then the answer, then the ones before it */
    fun undo() {
        val lasting = undoLasting
        undoLasting = null
        if (lasting != null) return lasting()
        change { state ->
            if (state.after?.step == AfterAnswer.Step.Again) return@change state.copy(after = state.after.copy(step = AfterAnswer.Step.Offered))
            if (state.evening.answers.isEmpty() || state.evening.step != EveningStep.Choosing) return@change state
            state.copy(evening = TonightRules.undone(state.evening, state.pool), after = null)
        }
    }

    private fun dataOf(viewer: Viewer): ProfileData? = viewer.profileId?.takeIf { viewer.opened }?.let { AppData.store.data(it) }

    /** Not only for tonight. Nobody watched it, so it says nothing about titles like it */
    fun neverSuggest() {
        val after = _state.value.after ?: return
        val data = dataOf(after.viewer) ?: return
        val key = after.title.key
        if (key !in data.dismissedRecommendations.value) data.dismissRecommendation(key)
        undoLasting = {
            data.allowRecommendation(key)
            change { it.copy(after = after) }
        }
        change { it.copy(after = after.copy(step = AfterAnswer.Step.NeverAgain)) }
    }

    /** Asks whether they would watch it again */
    fun seenIt() = change { state -> state.copy(after = state.after?.copy(step = AfterAnswer.Step.Again)) }

    /** They saw the title of the last answer, which counts as watched for the recommendations, without saying if it was any good */
    fun seenAndAgain(again: Boolean) {
        val before = _state.value
        val after = before.after ?: return
        val data = dataOf(after.viewer)
        val title = after.title.title.title
        val rating = ImportedRating(title.name, title.year, source = SOURCE, movie = title.movie, date = System.currentTimeMillis())
        // What they rated before stays as it is
        val isNew = data != null && rating.key !in data.importedRatings.value
        val hadAgain = data != null && title.key in data.watchAgain.value
        if (isNew) data?.importRatings(listOf(rating))
        data?.setWatchAgain(title.key, again)
        undoLasting = {
            if (isNew) data?.removeImportedRating(rating.key)
            data?.setWatchAgain(title.key, hadAgain)
            change { state -> state.copy(evening = before.evening, after = after.copy(step = AfterAnswer.Step.Offered)) }
        }
        change { state ->
            val evening = if (again || after.answer == Answer.No) state.evening else TonightRules.answered(state.evening, state.pool, after.viewer.id, title.key, Answer.No)
            state.copy(evening = evening, after = after.copy(step = AfterAnswer.Step.Seen))
        }
    }

    // The end

    fun startVote() = changeEvening { if (it.shortlist.isEmpty()) it else TonightRules.voting(it) }

    /** Null for no vote */
    fun vote(title: String?) = change { state -> state.evening.turn?.let { state.copy(evening = TonightRules.voted(state.evening, state.pool, it.id, title)) } ?: state }

    /** The best of the shortlist, or of everything while that is empty */
    fun pickForUs() = change { it.copy(evening = TonightRules.decided(it.evening, it.pool)) }

    /** [title] is what they watch, without a vote */
    fun take(title: String) = changeEvening { it.copy(step = EveningStep.Decided, chosen = title) }

    fun backToChoosing() = change { it.copy(evening = it.evening.copy(step = EveningStep.Choosing, votes = emptyMap(), chosen = null, calledOn = null)).refilled() }

    companion object {
        const val SOURCE = "CloudStream"
        /** Titles before the first is shown, to have in the background, and when to look for more */
        private const val FIRST = 14
        private const val PLENTY = 40
        private const val LOW = 14
        private const val EVENING_MS = 6 * 60 * 60 * 1000L
    }
}
