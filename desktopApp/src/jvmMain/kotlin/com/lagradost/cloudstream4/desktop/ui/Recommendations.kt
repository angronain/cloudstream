package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationEngine
import com.lagradost.cloudstream4.desktop.data.RecommendationFeed
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.WatchHabits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Suggests titles like the ones the active profile watched, liked or rated well, from TMDB. The lists are made in the background: soon
 * after the taste changed, once a day, and again later when TMDB could not be reached.
 */
object Recommendations {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The youngest age a title is for, null when that is not known. Only asked for profiles with an age limit */
    @Volatile
    var ageOf: suspend (TmdbTitle) -> Int? = { null }

    internal val engine = RecommendationEngine(TmdbCatalog, ageOf = { ageOf(it) })

    private val lock = Any()
    private var shownFor: Profile = Profiles.active.value
    private var cache: RecommendationCache = RecommendationCache.read(file(shownFor.id))
    private var job: Job? = null
    private var failures = 0
    private var failedAt = 0L

    private val _feed = MutableStateFlow(cache.feed(shownFor, library()))

    /** The newest list. Home does not change what is on screen when there is a new one, see [rememberSuggestions] */
    val feed: StateFlow<RecommendationFeed> = _feed.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val started = AtomicBoolean(false)

    private fun file(profileId: String) = RecommendationCache.file(AppDirs.cacheDir, profileId)

    internal fun library() = TasteLibrary(
        AppData.ratings.value.values.toList(), AppData.history.value, AppData.importedRatings.value.values.toList(),
        AppData.bookmarks.value, AppData.watchLists.value, AppData.dismissedRecommendations.value,
        AppData.episodeChecks.value.mapValues { it.value.count }, WatchHabits.of(Profiles.active.value.id),
    )

    init {
        scope.launch {
            Profiles.active.collectLatest { profile ->
                if (!show(profile)) return@collectLatest
                // Its library may still be loading, and someone looking for their profile passes others
                delay(SETTLE_MS)
                if (started.get()) refreshIfDue()
            }
        }
        scope.launch { WatchHabits.follow() }
        // What is watched, rated or saved is not suggested any more from that moment. A playback position is no change
        scope.launch {
            val history = AppData.history.map { list -> list.map { it.media.url }.toSet() }.distinctUntilChanged()
            combine(AppData.ratings, history, AppData.importedRatings, AppData.bookmarks, AppData.dismissedRecommendations) { _, _, _, _, _ -> }
                .drop(1).collectLatest {
                    delay(300)
                    synchronized(lock) { if (shownFor.id == Profiles.active.value.id) _feed.value = cache.feed(shownFor, library()) }
                }
        }
    }

    /** Keeps the lists fresh for as long as the app runs */
    @OptIn(FlowPreview::class)
    private fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // Several titles rated in a row are one change
            combine(AppData.ratings, AppData.history, AppData.importedRatings, AppData.bookmarks, AppData.watchLists) { _, _, _, _, _ -> }
                .conflate().map { library().fingerprint() }.distinctUntilChanged().drop(1).debounce(CHANGED_MS).collect { refreshIfDue() }
        }
        scope.launch {
            // Looks at the clock instead of waiting for a day, which would not count the time the computer sleeps
            while (true) {
                delay(LOOK_EVERY_MS)
                refreshIfDue()
            }
        }
    }

    /** Shows the saved list of [profile], false if that is what was shown already */
    private fun show(profile: Profile): Boolean = synchronized(lock) {
        val before = shownFor
        shownFor = profile
        if (profile.id != before.id) {
            job?.cancel()
            cache = RecommendationCache.read(file(profile.id))
            failures = 0
        }
        _feed.value = cache.feed(profile, library())
        profile.id != before.id || RecommendationCache.preferences(before) != RecommendationCache.preferences(profile)
    }

    /** Deletes what is saved for a profile that was removed */
    fun forget(profileId: String) {
        file(profileId).delete()
        WatchHabits.forget(profileId)
    }

    private fun today() = LocalDate.now().toEpochDay()

    /** After a failure, longer each time up to a quarter of an hour. Without internet it is four requests that end at once */
    internal fun waitsAfter(failures: Int): Long = if (failures == 0) 0 else minOf(60_000L shl minOf(failures - 1, 10), 15 * 60_000L)

    /** Makes a new list if the taste, the preferences or the language changed or another day began */
    fun refreshIfDue() {
        start()
        if (!AppData.settings.value.recommendations) return
        val profile = Profiles.active.value
        val library = library()
        val due = synchronized(lock) {
            System.currentTimeMillis() - failedAt !in 0 until waitsAfter(failures) &&
                (shownFor.id != profile.id || cache.isDue(library.fingerprint(), RecommendationCache.preferences(profile), I18n.current, today()))
        }
        if (due) refresh()
    }

    /** Makes a new list now, [another] one when the user asks and nothing changed */
    fun refresh(another: Boolean = false) {
        synchronized(lock) {
            if (job?.isActive == true) return
            _loading.value = true
            job = scope.launch {
                try {
                    // Once more if something was rated in the meantime, or the library of the profile only now came in
                    if (!build(another)) build(false)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logError(t)
                    failed()
                }
            }.also { started -> started.invokeOnCompletion { synchronized(lock) { if (job === started) _loading.value = false } } }
        }
    }

    private fun failed() = synchronized(lock) {
        failures++
        failedAt = System.currentTimeMillis()
    }

    /** False if the library changed while the list was made */
    private suspend fun build(another: Boolean): Boolean {
        val profile = Profiles.active.value
        val library = library()
        val language = I18n.current
        val today = LocalDate.now()
        val saved = synchronized(lock) { cache.takeIf { shownFor.id == profile.id && it.version == RecommendationCache.VERSION } }
        val turn = (saved?.turn ?: 0) + if (another) 1 else 0
        // TMDB answers in the language of the app
        val memory = saved?.memory?.takeIf { saved.language == language } ?: CatalogMemory()
        val result = engine.build(library, profile, memory, System.currentTimeMillis(), today, turn)
        synchronized(lock) {
            // Another profile is in use by now
            if (Profiles.active.value.id != profile.id || shownFor.id != profile.id) return true
            val preferences = RecommendationCache.preferences(profile)
            if (!cache.isReplacedBy(result, preferences)) {
                failed()
                return true
            }
            failures = 0
            cache = RecommendationCache(
                RecommendationCache.VERSION, library.fingerprint(), preferences, language, today.toEpochDay(), turn, result.items, result.rows, result.memory, result.calls,
            )
            val latest = library()
            _feed.value = cache.feed(Profiles.active.value, latest)
            cache.write(file(profile.id))
            return latest.fingerprint() == library.fingerprint() && RecommendationCache.preferences(Profiles.active.value) == preferences
        }
    }

    /** What TMDB answered so far for [profile], to use in the wish search */
    internal fun memory(profile: Profile): CatalogMemory =
        synchronized(lock) { cache.takeIf { shownFor.id == profile.id && it.version == RecommendationCache.VERSION && it.language == I18n.current }?.memory } ?: CatalogMemory()

    fun dismiss(item: Recommendation) {
        AppData.dismissRecommendation(item.title.key)
        _feed.value = _feed.value.filter { it.title.key != item.title.key }
    }

    private const val SETTLE_MS = 1_500L
    private const val CHANGED_MS = 20_000L
    private const val LOOK_EVERY_MS = 60_000L
}
