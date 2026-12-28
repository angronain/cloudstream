package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationEngine
import com.lagradost.cloudstream4.desktop.data.RecommendationFeed
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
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

    internal val engine = RecommendationEngine(TmdbCatalog)

    private val lock = Any()
    private var shownFor: Profile = Profiles.active.value
    private var cache: RecommendationCache = RecommendationCache.read(file(shownFor.id))
    private var job: Job? = null
    private var failures = 0
    private var failedAt = 0L

    private val _feed = MutableStateFlow(cache.feed(shownFor, library(shownFor)))

    /** The newest list. Home does not change what is on screen when there is a new one, see [rememberSuggestions] */
    val feed: StateFlow<RecommendationFeed> = _feed.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val started = AtomicBoolean(false)

    private fun file(profileId: String) = RecommendationCache.file(AppDirs.cacheDir, profileId)

    /** What [profile] watched and rated. Never another one's, also when the profile changes meanwhile */
    internal fun library(profile: Profile): TasteLibrary = AppData.store.data(profile.id)?.let(::libraryOf) ?: TasteLibrary()

    private fun libraryOf(data: ProfileData) = TasteLibrary(
        data.ratings.value.values.toList(), data.history.value, data.importedRatings.value.values.toList(), data.bookmarks.value, data.watchLists.value,
        data.dismissedRecommendations.value, data.episodeChecks.value.mapValues { it.value.count }, data.watchHabits.value,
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
        // What is saved for a profile goes with it
        scope.launch {
            Profiles.list.map { all -> all.map { it.id } }.distinctUntilChanged().collect { RecommendationCache.deleteOthers(AppDirs.cacheDir, it) }
        }
        // What is watched, rated or saved is not suggested any more from that moment. A playback position is no change
        scope.launch {
            val history = AppData.history.map { list -> list.map { it.media.url }.toSet() }.distinctUntilChanged()
            combine(AppData.ratings, history, AppData.importedRatings, AppData.bookmarks, AppData.dismissedRecommendations) { _, _, _, _, _ -> }
                .drop(1).collectLatest {
                    delay(300)
                    synchronized(lock) { if (shownFor.id == Profiles.active.value.id) _feed.value = cache.feed(shownFor, library(shownFor)) }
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
                .conflate().map { library(Profiles.active.value).fingerprint() }.distinctUntilChanged().drop(1).debounce(CHANGED_MS).collect { refreshIfDue() }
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
        _feed.value = cache.feed(profile, library(profile))
        profile.id != before.id || RecommendationCache.preferences(before) != RecommendationCache.preferences(profile)
    }

    private fun today() = LocalDate.now().toEpochDay()

    /** After a failure, longer each time up to a quarter of an hour. Without internet it is four requests that end at once */
    internal fun waitsAfter(failures: Int): Long = if (failures == 0) 0 else minOf(60_000L shl minOf(failures - 1, 10), 15 * 60_000L)

    /** Makes a new list if the taste, the preferences or the language changed or another day began */
    fun refreshIfDue() {
        start()
        if (!AppData.settings.value.recommendations) return
        val profile = Profiles.active.value
        // The app can ask before the change of profile was seen here
        if (shownFor.id != profile.id) show(profile)
        val library = library(profile)
        val due = synchronized(lock) {
            System.currentTimeMillis() - failedAt !in 0 until waitsAfter(failures) &&
                cache.isDue(library.fingerprint(), RecommendationCache.preferences(profile), I18n.current, today())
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
        val library = library(profile)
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
                RecommendationCache.VERSION, library.fingerprint(), preferences, profile.maxAge, language, today.toEpochDay(), turn, result.items, result.rows, result.memory, result.calls,
            )
            val latest = library(profile)
            _feed.value = cache.feed(Profiles.active.value, latest)
            cache.write(file(profile.id))
            return latest.fingerprint() == library.fingerprint() && RecommendationCache.preferences(Profiles.active.value) == preferences
        }
    }

    /** What was found for [profile] before, to choose with on the wish page. Read from its file when it is not the active one */
    internal fun saved(profile: Profile): RecommendationCache =
        (synchronized(lock) { cache.takeIf { shownFor.id == profile.id } } ?: RecommendationCache.read(file(profile.id)))
            .takeIf { it.version == RecommendationCache.VERSION && it.language == I18n.current } ?: RecommendationCache()

    fun dismiss(item: Recommendation) {
        AppData.dismissRecommendation(item.title.key)
        _feed.value = _feed.value.filter { it.title.key != item.title.key }
    }

    private const val SETTLE_MS = 1_500L
    private const val CHANGED_MS = 20_000L
    private const val LOOK_EVERY_MS = 60_000L
}
