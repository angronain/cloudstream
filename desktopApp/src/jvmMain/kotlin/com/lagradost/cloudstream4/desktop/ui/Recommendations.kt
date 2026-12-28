package com.lagradost.cloudstream4.desktop.ui

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.KnownLibrary
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationEngine
import com.lagradost.cloudstream4.desktop.data.RecommendationRow
import com.lagradost.cloudstream4.desktop.data.RecommendationRules
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.WatchHabits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/** What Home shows for the profile [profileId]. Home compares it with the active one, so a list is never shown to someone else */
data class RecommendationFeed(
    val profileId: String,
    val items: List<Recommendation> = emptyList(),
    val rows: List<RecommendationRow> = emptyList(),
)

/** The saved list of one profile. Older files only have [items], without genres */
data class RecommendationCache(
    val version: Int = 0,
    /** Hash of the library and preferences it was made from */
    val made: Int = 0,
    val language: String = "",
    /** The day it was made, as days since 1970 */
    val day: Long = 0,
    val items: List<Recommendation> = emptyList(),
    val rows: List<RecommendationRow> = emptyList(),
    val memory: CatalogMemory = CatalogMemory(),
    /** Requests the last list took, to keep an eye on them */
    val calls: Int = 0,
) {
    fun isDue(made: Int, language: String, day: Long): Boolean = version != VERSION || made != this.made || language != this.language || day != this.day

    /** What of it can be shown to [profile] now: its preferences or library can have changed since */
    fun feed(profile: Profile, library: TasteLibrary): RecommendationFeed {
        val strict = profile.maxAge != null || profile.hiddenGenres.isNotEmpty()
        if (version != VERSION && strict) return RecommendationFeed(profile.id)
        val known = KnownLibrary(library)
        fun fits(item: Recommendation) = RecommendationRules.ageFits(profile.maxAge, item.age) &&
            RecommendationRules.genresFit(profile.hiddenGenres, item.genres) && !known.has(item.title)
        return RecommendationFeed(
            profile.id, items.filter(::fits), rows.map { it.copy(items = it.items.filter(::fits)) }.filter { it.items.isNotEmpty() },
        )
    }

    companion object {
        const val VERSION = 2
    }
}

/**
 * Suggests titles like the ones the active profile rated well, liked or watched, from TMDB's recommendations.
 * Ratings imported from Letterboxd or Trakt count too, that is what they are imported for.
 */
object Recommendations {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The youngest age a title is for, null when it is not known. Titles are asked for only when the profile has an age limit,
     * and one without a known age is then left out. Set before the first list is made.
     */
    @Volatile
    var ageOf: suspend (TmdbTitle) -> Int? = { null }

    private val lock = Any()
    private var cacheOf: String = Profiles.active.value.id
    private var cache: RecommendationCache = read(cacheFile(cacheOf))
    private var job: Job? = null

    private val _feed = MutableStateFlow(cache.feed(Profiles.active.value, library()))
    val feed: StateFlow<RecommendationFeed> = _feed.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    init {
        scope.launch {
            Profiles.active.collectLatest { profile ->
                val switched = show(profile)
                if (!switched) return@collectLatest
                // Its library may still be loading, and someone looking for their profile passes others
                delay(SETTLE_MS)
                refreshIfDue()
            }
        }
        scope.launch { WatchHabits.follow() }
        // What is watched, rated or saved is not suggested any more from that moment. A playback position is no change
        scope.launch {
            val history = AppData.history.map { list -> list.map { it.media.url }.toSet() }.distinctUntilChanged()
            combine(AppData.ratings, history, AppData.importedRatings, AppData.bookmarks, AppData.dismissedRecommendations) { _, _, _, _, _ -> }.drop(1).collectLatest {
                delay(300)
                synchronized(lock) { if (cacheOf == Profiles.active.value.id) _feed.value = cache.feed(Profiles.active.value, library()) }
            }
        }
    }

    /** Shows the saved list of [profile], false if it is the one that was already there with the same preferences */
    private fun show(profile: Profile): Boolean = synchronized(lock) {
        val switched = profile.id != cacheOf
        if (switched) {
            job?.cancel()
            cacheOf = profile.id
            cache = read(cacheFile(profile.id))
        }
        val before = shownFor
        shownFor = profile
        _feed.value = cache.feed(profile, library())
        switched || before.taste() != profile.taste()
    }

    private var shownFor: Profile = Profiles.active.value

    private fun Profile.taste() = listOf(likedGenres.sorted(), hiddenGenres.sorted(), maxAge)

    internal fun cacheFile(profileId: String): File = File(
        AppDirs.cacheDir,
        if (profileId == Profile.MAIN) "recommendations.json" else "recommendations-${profileId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json",
    )

    internal fun read(file: File): RecommendationCache =
        if (!file.exists()) RecommendationCache()
        else runCatching { mapper.readValue<RecommendationCache>(file) }.onFailure { logError(it) }.getOrDefault(RecommendationCache())

    private fun write(file: File, cache: RecommendationCache) {
        runCatching {
            val temp = File(file.path + ".tmp")
            mapper.writeValue(temp, cache)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { logError(it) }
    }

    /** Deletes what is saved for a profile that was removed */
    fun forget(profileId: String) {
        cacheFile(profileId).delete()
        WatchHabits.forget(profileId)
    }

    private fun library() = TasteLibrary(
        AppData.ratings.value.values.toList(), AppData.history.value, AppData.importedRatings.value.values.toList(),
        AppData.bookmarks.value, AppData.watchLists.value, AppData.dismissedRecommendations.value,
        AppData.episodeChecks.value.mapValues { it.value.count }, WatchHabits.of(Profiles.active.value.id),
    )

    private fun made(profile: Profile, library: TasteLibrary) = listOf(library.fingerprint(), profile.taste()).hashCode()

    private fun today() = LocalDate.now().toEpochDay()

    /** Makes a new list if what the profile rated or prefers changed, the language changed or another day began */
    fun refreshIfDue() {
        if (!AppData.settings.value.recommendations) return
        val profile = Profiles.active.value
        val due = synchronized(lock) { cacheOf != profile.id || cache.isDue(made(profile, library()), I18n.current, today()) }
        if (due) refresh()
    }

    fun refresh() {
        synchronized(lock) {
            if (job?.isActive == true) return
            _loading.value = true
            job = scope.launch {
                try {
                    // Once more if something was rated in the meantime, or the library of the profile only now came in
                    if (!build()) build()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logError(t)
                }
            }.also { started -> started.invokeOnCompletion { synchronized(lock) { if (job === started) _loading.value = false } } }
        }
    }

    /** False if the library changed while the list was made */
    private suspend fun build(): Boolean {
        val profile = Profiles.active.value
        val library = library()
        val made = made(profile, library)
        val language = I18n.current
        val saved = synchronized(lock) { cache.takeIf { cacheOf == profile.id && it.version == RecommendationCache.VERSION && it.language == language } }
        val result = RecommendationEngine(TmdbCatalog, ageOf = { ageOf(it) }).build(library, profile, saved?.memory ?: CatalogMemory(), System.currentTimeMillis(), today())
        synchronized(lock) {
            // Another profile is in use by now, what was found belongs to neither if its library came in halfway
            if (Profiles.active.value.id != profile.id || cacheOf != profile.id) return true
            val latest = library()
            val changed = made(Profiles.active.value, latest) != made
            // Without internet the last list is still better than none
            val offline = result.failed > result.calls / 2
            // With requests that failed the next start tries again
            val day = if (result.failed > 0) 0 else today()
            cache = if (offline) cache.copy(memory = saved?.memory ?: cache.memory) else RecommendationCache(
                RecommendationCache.VERSION, made, language, day, result.items, result.rows, result.memory, result.calls,
            )
            _feed.value = cache.feed(Profiles.active.value, latest)
            if (!offline) write(cacheFile(profile.id), cache)
            return !changed
        }
    }

    fun dismiss(item: Recommendation) {
        AppData.dismissRecommendation(item.title.key)
        _feed.value = _feed.value.let { feed ->
            fun List<Recommendation>.without() = filterNot { it.title.key == item.title.key }
            feed.copy(items = feed.items.without(), rows = feed.rows.map { it.copy(items = it.items.without()) }.filter { it.items.isNotEmpty() })
        }
    }

    private const val SETTLE_MS = 1_500L
}
