package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationFeed
import com.lagradost.cloudstream4.desktop.data.RecommendationResult
import com.lagradost.cloudstream4.desktop.data.RowKind
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.ui.Recommendations
import com.lagradost.cloudstream4.sync.SuggestedRow
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SuggestedTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * The suggestions of a profile as its phones and TVs get them. [Recommendations] makes them for the profile in use, so
 * for the others, like one that is only ever watched on the TV, they are made here in the same way. Each profile has
 * its own file, whoever made it.
 */
internal class PhoneSuggestions(
    private val folder: File,
    private val computer: String,
    private val isOn: () -> Boolean,
    /** Null for a profile that was deleted */
    private val profile: (String) -> Profile?,
    private val active: () -> String,
    private val library: (Profile) -> TasteLibrary,
    /** Whether a title is for someone of an age, as far as that is known */
    private val allowed: (RatedTitle, Int) -> Boolean,
    private val build: suspend (TasteLibrary, Profile, CatalogMemory, turn: Int) -> RecommendationResult,
    private val language: () -> String = { I18n.current },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Read(val at: Long, val cache: RecommendationCache)

    private val read = ConcurrentHashMap<String, Read>()
    private val tried = ConcurrentHashMap<String, Long>()
    private val building = Mutex()

    private fun file(profileId: String) = RecommendationCache.file(folder, profileId)

    /** Without the answers of TMDB, which are most of the file */
    private fun saved(profileId: String): Read {
        val file = file(profileId)
        val at = file.lastModified()
        read[profileId]?.takeIf { it.at == at }?.let { return it }
        return Read(at, RecommendationCache.read(file).copy(memory = CatalogMemory())).also { read[profileId] = it }
    }

    /** What to send now, null if there is nothing yet. Empty rows when the user turned them off, so that a device shows none either. */
    fun rows(profileId: String): SuggestedRows? {
        val profile = profile(profileId) ?: return null
        val saved = saved(profileId)
        // Not a later time, or they would not be shown when they are turned on again
        if (!isOn()) return SuggestedRows(saved.at, computer)
        if (saved.at == 0L) return null
        val feed = saved.cache.feed(profile, library(profile)).filter { item -> profile.maxAge.let { it == null || allowed(RatedTitle.of(item.title), it) } }
        return SuggestedRows(saved.at, computer, rowsOf(feed)).checked()
    }

    /** Changes when there are others, for what looks often if there is something new */
    fun state(profileId: String): Long = if (isOn()) file(profileId).lastModified() else -1

    /** Makes new ones for a profile that is not in use here, when the taste changed or another day began */
    suspend fun refresh(profileId: String) = building.withLock {
        val profile = profile(profileId)
        if (profile == null || !isOn() || active() == profileId || now() - (tried[profileId] ?: 0) in 0 until AT_MOST_EVERY_MS) return@withLock
        val before = RecommendationCache.read(file(profileId))
        val library = library(profile)
        val preferences = RecommendationCache.preferences(profile)
        val today = LocalDate.now().toEpochDay()
        if (!before.isDue(library.fingerprint(), preferences, language(), today)) return@withLock
        tried[profileId] = now()
        val isUsable = before.version == RecommendationCache.VERSION
        val memory = before.memory.takeIf { isUsable && before.language == language() } ?: CatalogMemory()
        val result = build(library, profile, memory, if (isUsable) before.turn else 0)
        // In use by now, or deleted, or its limit was changed meanwhile
        if (active() == profileId || profile(profileId)?.let(RecommendationCache::preferences) != preferences || !before.isReplacedBy(result, preferences)) return@withLock
        RecommendationCache(
            RecommendationCache.VERSION, library.fingerprint(), preferences, profile.maxAge, language(), today, before.turn, result.items, result.rows, result.memory, result.calls,
        ).write(file(profileId))
    }

    companion object {
        /** A TV that is on for an evening changes the taste with every episode */
        private const val AT_MOST_EVERY_MS = 3 * 60 * 60_000L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val instance by lazy {
            PhoneSuggestions(
                AppDirs.cacheDir, AppData.store.deviceId, { AppData.settings.value.recommendations }, { id -> Profiles.list.value.firstOrNull { it.id == id } },
                { Profiles.active.value.id }, Recommendations::library, { title, age -> ContentLimit.known(title, age) == true },
                { library, profile, memory, turn -> Recommendations.engine.build(library, profile, memory, System.currentTimeMillis(), LocalDate.now(), turn) },
            )
        }

        /** In the background, after a device of the profile was here */
        fun refreshSoon(profileId: String) {
            scope.launch {
                try {
                    instance.refresh(profileId)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logError(t)
                }
            }
        }

        internal fun rowsOf(feed: RecommendationFeed): List<SuggestedRow> =
            listOf(SuggestedRow(SuggestedRow.ALL, titles = feed.items.map(::titleOf))) + feed.rows.map { row ->
                SuggestedRow(
                    when (row.kind) {
                        RowKind.Watched -> SuggestedRow.WATCHED
                        RowKind.Finished -> SuggestedRow.FINISHED
                        RowKind.Genre -> SuggestedRow.GENRE
                        RowKind.Short -> SuggestedRow.SHORT
                    }, row.name, row.genre, row.language, row.items.map(::titleOf),
                )
            }

        private fun titleOf(item: Recommendation) = with(item.title) { SuggestedTitle(id, movie, name, year, posterPath, item.because) }
    }
}
