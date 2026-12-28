package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Candidate
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.CatalogTitle
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.KnownLibrary
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishEngine
import com.lagradost.cloudstream4.desktop.data.WishParser
import com.lagradost.cloudstream4.desktop.data.WishResult
import com.lagradost.cloudstream4.desktop.data.WishRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.random.Random

data class WishState(
    /** What is being typed, it becomes a part of [wish] when it is read */
    val text: String = "",
    val wish: Wish = Wish(),
    /** The choices are shown, and not only what was chosen */
    val isChoosing: Boolean = true,
    val isLooking: Boolean = false,
    val isOffline: Boolean = false,
    val result: WishResult? = null,
    val shown: Candidate? = null,
    val others: List<Candidate> = emptyList(),
    /** Everything that fits was shown */
    val isOver: Boolean = false,
)

/** The page for what someone feels like watching, of the active profile */
class WishViewModel(private val scope: CoroutineScope, private val engine: WishEngine = WishEngine(TmdbCatalog), seed: Long = Random.nextLong()) {
    private val _state = MutableStateFlow(WishState())
    val state: StateFlow<WishState> = _state.asStateFlow()
    private var job: Job? = null

    /** What was shown since the page was first opened, also for other wishes */
    private val seen = ArrayList<CatalogTitle>()
    /** Another one for each draw, so the same wish does not lead to the same titles every evening */
    private var turn = seed
    private var memory: Pair<String, CatalogMemory>? = null

    fun type(text: String) = _state.update { it.copy(text = text) }

    fun choose() = _state.update { it.copy(isChoosing = !it.isChoosing) }

    /** Taps on the choices only collect them, taking something out of a wish that has a result looks again */
    fun change(wish: Wish, find: Boolean = false) {
        val state = _state.value
        _state.update { it.copy(wish = wish) }
        if (find && (state.isLooking || state.result != null || state.isOffline)) if (wish.isEmpty) reset() else find()
    }

    private fun reset() {
        job?.cancel()
        _state.value = WishState()
    }

    fun find() {
        val before = _state.value
        val typed = if (before.text.isBlank()) Wish() else WishParser.parse(before.text, LocalDate.now().year)
        val wish = before.wish + typed
        if (wish.isEmpty) return
        job?.cancel()
        _state.value = WishState(wish = wish, isChoosing = false, isLooking = true)
        job = scope.launch(Dispatchers.IO) {
            val profile = Profiles.active.value
            val language = I18n.current
            try {
                val library = Recommendations.library(profile)
                val known = memory?.takeIf { it.first == language }?.second ?: Recommendations.memory(profile)
                val result = engine.find(wish, library, profile, known, System.currentTimeMillis(), LocalDate.now())
                memory = language to result.memory
                // What was of no use or is hidden is said once, and does not come back with the next search
                ensureActive()
                _state.update { if (it.wish != wish) it else it.copy(wish = result.wish, result = result, isLooking = false, isChoosing = result.candidates.isEmpty()) }
                next(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logError(t)
                _state.update { it.copy(isLooking = false, isOffline = true) }
            }
        }
    }

    /** Another title for the same wish, never one that was shown for it */
    fun another() {
        next(Profiles.active.value)
    }

    @Synchronized
    private fun next(profile: Profile) {
        val result = _state.value.result ?: return
        // Something can have been watched, or dismissed on Home, since it was found
        val known = KnownLibrary(Recommendations.library(profile))
        val left = result.copy(candidates = result.candidates.filter { !known.has(it.title) })
        turn++
        val isNew = _state.value.shown == null
        val pick = WishRules.next(left, seen, turn)
            // A new wish for the same evening may lead to one that was shown before
            ?: if (isNew) WishRules.next(left, emptyList(), turn) else null
        if (pick == null) return _state.update { it.copy(isOver = !isNew, others = emptyList(), shown = it.shown?.takeIf { shown -> !known.has(shown.title) }) }
        seen += pick.title
        _state.update { it.copy(shown = pick, others = WishRules.alternatives(left, pick.title, seen, OTHERS, turn), isOver = false) }
    }

    /** One of the others in the place of the large one */
    fun show(other: Candidate) {
        seen += other.title
        _state.update { state -> state.copy(shown = other, others = state.others.map { if (it.title.key == other.title.key) state.shown ?: it else it }) }
    }

    /** Counts as watched for the recommendations, without saying if it was any good */
    fun seenIt(title: CatalogTitle) {
        AppData.importRatings(listOf(ImportedRating(title.title.name, title.title.year, source = SOURCE, movie = title.title.movie, date = System.currentTimeMillis())))
        another()
    }

    /** Not suggested again. Nobody watched it, so it says nothing about titles like it */
    fun notForMe(title: CatalogTitle) {
        AppData.dismissRecommendation(title.key)
        another()
    }

    companion object {
        const val SOURCE = "CloudStream"
        private const val OTHERS = 8
    }
}
