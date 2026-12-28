package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.Upcoming
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.notify.EpisodeAlert
import com.lagradost.cloudstream4.desktop.notify.EpisodeAlerts
import com.lagradost.cloudstream4.desktop.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds new episodes of the shows in the history, every show with at least one watched episode.
 * Each show has to be loaded from its extension, so this runs in the background once a day.
 *
 * Only for the active profile: nobody is told about someone else's shows. The others are checked when they are active
 * again. A check that is running when the profile changes still saves what it finds for the profile it was started for.
 */
object NewEpisodes {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val INTERVAL_MS = 20L * 60 * 60 * 1000
    /** After a check where nothing loaded, as without internet right after waking up */
    private const val RETRY_MS = 60L * 60 * 1000
    private const val LOOK_EVERY_MS = 15L * 60 * 1000
    private const val AFTER_STARTUP_MS = 30_000L

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val keepsChecking = AtomicBoolean(false)
    /** When a check failed, by profile */
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** If a check is due, by the computer's clock. A clock that was set back does not stop the checks */
    internal fun isDue(now: Long, checkedAt: Long, failedAt: Long): Boolean =
        now - checkedAt !in 0 until INTERVAL_MS && now - failedAt !in 0 until RETRY_MS

    /** Checks if the setting is on and the last check is old enough */
    fun checkIfDue() {
        // Whose turn it is may not be said yet
        if (!Profiles.chosen.value) return
        val library = AppData.library
        if (!library.settings.value.newEpisodeChecks) return
        if (!isDue(System.currentTimeMillis(), library.episodesCheckedAt, failedAt[library.id] ?: 0L)) return
        check()
    }

    /**
     * Looks again every few minutes whether a check is due, for an app that stays open for days. Waiting for the whole
     * interval at once would not count the time the computer sleeps. Called once the extensions are loaded.
     */
    fun keepChecking() {
        if (!keepsChecking.compareAndSet(false, true)) return
        scope.launch {
            // Home and its pictures load first
            delay(AFTER_STARTUP_MS)
            if (AppData.settings.value.episodeAlerts) Notifier.start()
            Upcoming.start()
            while (true) {
                delay(LOOK_EVERY_MS)
                checkIfDue()
                Upcoming.refreshIfDue()
            }
        }
    }

    fun check() {
        if (!_checking.compareAndSet(false, true)) return
        val library = AppData.library
        scope.launch {
            try {
                // A few at a time, so the extensions' sites are not flooded
                val limit = Semaphore(3)
                val shows = library.history.value.filter { it.episodeName != null }
                val found = shows.map { progress ->
                    async { limit.withPermit { runCatching { check(library, progress) }.onFailure { logError(it) }.getOrNull() } }
                }.awaitAll()
                if (shows.isNotEmpty() && found.all { it == null }) {
                    failedAt[library.id] = System.currentTimeMillis()
                } else {
                    library.episodesCheckedAt = System.currentTimeMillis()
                }
                // Someone else is watching now, the shows are marked on Home for when this profile is back
                if (AppData.library === library && library.settings.value.episodeAlerts) EpisodeAlerts.notifications(found.filterNotNull()).forEach(Notifier::show)
            } finally {
                _checking.value = false
                if (AppData.library !== library) checkIfDue()
            }
        }
    }

    /** Saves the episodes of a show and says how many to notify about, null if it did not load */
    private suspend fun check(library: ProfileData, progress: WatchProgress): EpisodeAlert? {
        val seen = seenEpisodes(progress) ?: return null
        val url = progress.media.url
        // Not a word about what the profile may not see
        if (!ContentLimit.allows(progress.media, library.id)) return EpisodeAlert(url, progress.media.name, 0)
        val count = EpisodeAlerts.newEpisodes(library.episodeChecks.value[url], seen, progress.updatedAt)
        library.recordEpisodeCount(url, seen)
        return EpisodeAlert(url, progress.media.name, if (library.watchList(url) == WatchList.Dropped) 0 else count)
    }
}
