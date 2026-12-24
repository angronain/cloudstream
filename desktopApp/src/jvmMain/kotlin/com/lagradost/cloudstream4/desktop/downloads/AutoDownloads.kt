package com.lagradost.cloudstream4.desktop.downloads

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.WATCHED_FRACTION
import com.lagradost.cloudstream4.desktop.ui.showSeasons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Where the user is in a show whose next episodes could not be looked up yet */
data class PendingShow(val media: MediaEntry, val episodeData: String)

/**
 * Keeps the next episodes of the shows the user turned it on for downloaded, and deletes them once watched if that
 * is wanted. Looks a show up when one of its episodes starts or was watched, never on a timer.
 */
object AutoDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = JsonFileStore(File(AppDirs.dataDir, "auto-downloads.json"))

    /** One show at a time, each is loaded from its extension's site */
    private val lookup = Mutex()

    private val _followed = MutableStateFlow(store.get("followed", emptySet<String>()))
    /** The urls of the shows this is on for */
    val followed: StateFlow<Set<String>> = _followed.asStateFlow()

    /** Shows that could not be loaded, as without a connection. Tried again when the app starts, by url. */
    private val pending = MutableStateFlow(store.get("pending", emptyMap<String, PendingShow>()))

    private fun setPending(url: String, show: PendingShow?) {
        pending.update { if (show != null) it + (url to show) else it - url }
        synchronized(pending) { store.set("pending", pending.value) }
    }

    internal fun isPending(url: String) = url in pending.value

    fun setFollowed(media: MediaEntry, on: Boolean) {
        _followed.update { if (on) it + media.url else it - media.url }
        synchronized(_followed) { store.set("followed", _followed.value) }
        if (!on) return setPending(media.url, null)
        val last = AppData.history.value.firstOrNull { it.media.url == media.url }?.episodeData ?: return
        scope.launch { lookUp(media, last) }
    }

    private var watching: Job? = null

    /** Called once extensions are loaded, which downloads need. Again after the language changed, that does nothing new. */
    @Synchronized
    fun start() {
        DownloadManager.resumeAutomatic(_followed.value)
        if (watching != null) return
        watching = scope.launch { watch() }
        scope.launch {
            pending.value.values.forEach { lookUp(it.media, it.episodeData) }
            deleteWatched()
        }
    }

    private data class Progress(val episodeData: String?, val watched: Boolean, val newEpisodes: Int)

    /** Looks up the next episodes of a show when one was watched, here or on a synced computer, or a new one came out */
    private suspend fun watch() {
        var before: Map<String, Progress>? = null
        combine(AppData.history, AppData.positions, AppData.episodeChecks, _followed) { history, positions, checks, followed ->
            history.filter { it.media.url in followed }.associate { entry ->
                entry.media.url to Progress(
                    entry.episodeData, (positions[entry.episodeData]?.fraction ?: 0f) >= WATCHED_FRACTION,
                    checks[entry.media.url]?.newCount ?: 0,
                )
            }
        }.collect { now ->
            val last = before
            before = now
            if (last == null || last == now) return@collect
            now.forEach { (url, progress) ->
                val previous = last[url] ?: return@forEach
                val isWatched = progress.watched && (!previous.watched || progress.episodeData != previous.episodeData)
                if (!isWatched && progress.newEpisodes <= previous.newEpisodes) return@forEach
                val media = AppData.history.value.firstOrNull { it.media.url == url }?.media ?: return@forEach
                scope.launch { lookUp(media, progress.episodeData ?: return@launch) }
                if (isWatched) deleteWatchedSoon()
            }
        }
    }

    /** Downloads the episodes after [episodeData] that should be there and are not */
    internal suspend fun lookUp(media: MediaEntry, episodeData: String) = lookup.withLock {
        if (media.url !in _followed.value) return@withLock
        // Until it worked, the app may also be closed halfway
        setPending(media.url, PendingShow(media, episodeData))
        try {
            val (entry, seasons) = showSeasons(media, episodeData) ?: return@withLock
            val positions = AppData.positions.value
            val next = DownloadRules.following(seasons, episodeData, AppData.settings.value.autoDownloadCount) {
                (positions[it.data]?.fraction ?: 0f) >= WATCHED_FRACTION
            }
            // Turned off while the page loaded
            if (media.url !in _followed.value) return@withLock
            val added = DownloadManager.enqueueAutomatic(entry, next)
            AppLog.log("Downloads: ${next.size} next episodes wanted, $added added")
            setPending(media.url, null)
        } catch (t: Throwable) {
            logError(t)
        }
    }

    /** What the player has open, playing or paused */
    private val open = MutableStateFlow<Set<String>>(emptySet())
    private var starting: Job? = null

    internal fun opened(media: MediaEntry, episodeData: String) {
        open.update { it + episodeData }
        starting?.cancel()
        if (media.url !in _followed.value) return
        starting = scope.launch {
            // Not for an episode opened by mistake, and the player finds its own links first
            delay(START_DELAY_MS)
            // On its own, closing the player does not stop it anymore
            scope.launch { lookUp(media, episodeData) }
        }
    }

    internal fun closed(episodeData: String) {
        starting?.cancel()
        open.update { it - episodeData }
        deleteWatchedSoon()
    }

    /** A moment later, so the player has let go of the file and going right back to the episode still finds it */
    private fun deleteWatchedSoon() {
        if (!AppData.settings.value.deleteWatchedDownloads) return
        scope.launch {
            delay(DELETE_DELAY_MS)
            deleteWatched()
        }
    }

    internal fun deleteWatched() {
        if (!AppData.settings.value.deleteWatchedDownloads) return
        val positions = AppData.positions.value
        DownloadRules.watched(DownloadManager.downloads.value, { positions[it]?.fraction ?: 0f }, open.value).forEach { item ->
            val deleted = DownloadManager.deleteWatched(item.id)
            AppLog.log(if (deleted) "Downloads: deleted a watched episode" else "Downloads: a watched episode is still in use, kept for now")
        }
    }

    private const val START_DELAY_MS = 15_000L
    private const val DELETE_DELAY_MS = 20_000L
}

/** Tells [AutoDownloads] what the player has open, for as long as it does */
@Composable
fun TrackForDownloads(media: MediaEntry, playable: Playable) {
    DisposableEffect(media.url, playable.data) {
        AutoDownloads.opened(media, playable.data)
        onDispose { AutoDownloads.closed(playable.data) }
    }
}
