package com.lagradost.cloudstream4.desktop.downloads

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.ActiveFlow
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.ProfileData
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where the user is in a show whose next episodes could not be looked up yet */
data class PendingShow(val media: MediaEntry, val episodeData: String)

/** The shows one profile wants the next episodes of, kept in [store] */
internal class FollowedShows(private val store: JsonFileStore) {
    private val _urls = MutableStateFlow(store.get("followed", emptySet<String>()))
    val urls: StateFlow<Set<String>> = _urls.asStateFlow()

    /** Shows that could not be loaded, as without a connection. Tried again when the app starts, by url. */
    private val _pending = MutableStateFlow(store.get("pending", emptyMap<String, PendingShow>()))
    val pending: Map<String, PendingShow> get() = _pending.value

    fun set(url: String, on: Boolean) = synchronized(_urls) {
        _urls.update { if (on) it + url else it - url }
        store.set("followed", _urls.value)
    }

    fun setPending(url: String, show: PendingShow?) = synchronized(_pending) {
        _pending.update { if (show != null) it + (url to show) else it - url }
        store.set("pending", _pending.value)
    }
}

/**
 * Keeps the next episodes of the shows the user turned it on for downloaded, and deletes them once watched if that
 * is wanted. Looks a show up when one of its episodes starts or was watched, never on a timer.
 *
 * Only what the active profile watches starts a lookup. One that is running when the profile changes is finished for
 * the profile it was started for. The files are shared, one is only deleted once everybody it is there for watched it.
 */
object AutoDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** One show at a time, each is loaded from its extension's site */
    private val lookup = Mutex()

    /** The urls of the shows this is on for in the active profile */
    val followed: StateFlow<Set<String>> = ActiveFlow(AppData.store) { it.followedShows.urls }

    internal fun isPending(url: String) = url in AppData.library.followedShows.pending

    fun setFollowed(media: MediaEntry, on: Boolean) {
        val library = AppData.library
        library.followedShows.set(media.url, on)
        if (!on) return library.followedShows.setPending(media.url, null)
        val last = library.history.value.firstOrNull { it.media.url == media.url }?.episodeData ?: return
        scope.launch { lookUp(media, last, library) }
    }

    private var watching: Job? = null

    /** Called once extensions are loaded, which downloads need. Again after the language changed, that does nothing new. */
    @Synchronized
    fun start() {
        DownloadManager.resumeAutomatic(AppData.store.all.flatMapTo(HashSet()) { it.followedShows.urls.value })
        if (watching != null) return
        watching = scope.launch {
            AppData.libraries.collectLatest { library ->
                scope.launch { library.followedShows.pending.values.forEach { lookUp(it.media, it.episodeData, library) } }
                watch(library)
            }
        }
        scope.launch { deleteWatched() }
    }

    private data class Progress(val episodeData: String?, val watched: Boolean, val newEpisodes: Int)

    /** Looks up the next episodes of a show when one was watched, here or on a synced computer, or a new one came out */
    private suspend fun watch(library: ProfileData) {
        var before: Map<String, Progress>? = null
        combine(library.history, library.positions, library.episodeChecks, library.followedShows.urls) { history, positions, checks, followed ->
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
                val media = library.history.value.firstOrNull { it.media.url == url }?.media ?: return@forEach
                scope.launch { lookUp(media, progress.episodeData ?: return@launch, library) }
                if (isWatched) deleteWatchedSoon()
            }
        }
    }

    /** Downloads the episodes after [episodeData] that should be there and are not */
    internal suspend fun lookUp(media: MediaEntry, episodeData: String, library: ProfileData = AppData.library) = lookup.withLock {
        val shows = library.followedShows
        if (media.url !in shows.urls.value) return@withLock
        // Until it worked, the app may also be closed halfway
        shows.setPending(media.url, PendingShow(media, episodeData))
        try {
            val (entry, seasons) = showSeasons(media, episodeData) ?: return@withLock
            // A limit set since the show was turned on. Tried again later, the rating may just not have loaded
            if (!ContentLimit.allows(entry, library.id)) return@withLock
            val positions = library.positions.value
            val next = DownloadRules.following(seasons, episodeData, AppData.settings.value.autoDownloadCount) {
                (positions[it.data]?.fraction ?: 0f) >= WATCHED_FRACTION
            }
            // Turned off while the page loaded
            if (media.url !in shows.urls.value) return@withLock
            val added = DownloadManager.enqueueAutomatic(entry, next, library.id)
            AppLog.log("Downloads: ${next.size} next episodes wanted, $added added")
            shows.setPending(media.url, null)
        } catch (t: Throwable) {
            logError(t)
        }
    }

    /** What the player has open, playing or paused */
    private val open = MutableStateFlow<Set<String>>(emptySet())
    private var starting: Job? = null

    internal fun opened(media: MediaEntry, episodeData: String, library: ProfileData = AppData.library) {
        open.update { it + episodeData }
        starting?.cancel()
        if (media.url !in library.followedShows.urls.value) return
        starting = scope.launch {
            // Not for an episode opened by mistake, and the player finds its own links first
            delay(START_DELAY_MS)
            // On its own, closing the player does not stop it anymore
            scope.launch { lookUp(media, episodeData, library) }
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
        val libraries = AppData.store.all
        val items = DownloadManager.downloads.value.associateBy { it.id }
        // As far as whoever is the least far: who it was downloaded for, and everyone else following the show
        fun fraction(id: String): Float = items[id]?.let { item ->
            libraries.filter { it.id == item.profile || item.media.url in it.followedShows.urls.value }.minOfOrNull { it.positions.value[id]?.fraction ?: 0f }
        } ?: 0f
        DownloadRules.watched(items.values.toList(), ::fraction, open.value).forEach { item ->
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
    val library = remember { AppData.library }
    DisposableEffect(media.url, playable.data) {
        AutoDownloads.opened(media, playable.data, library)
        onDispose { AutoDownloads.closed(playable.data) }
    }
}
