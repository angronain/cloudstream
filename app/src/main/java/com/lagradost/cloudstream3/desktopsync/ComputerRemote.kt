package com.lagradost.cloudstream3.desktopsync

import android.os.SystemClock
import androidx.annotation.StringRes
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsDesktopSyncScreen.message
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream4.sync.RemoteAction
import com.lagradost.cloudstream4.sync.RemoteAnswer
import com.lagradost.cloudstream4.sync.RemoteLink
import com.lagradost.cloudstream4.sync.RemotePlay
import com.lagradost.cloudstream4.sync.RemoteRefusal
import com.lagradost.cloudstream4.sync.RemoteRefused
import com.lagradost.cloudstream4.sync.RemoteState
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/** What the page and the notification show of a computer */
data class ComputerShown(
    val id: String,
    val name: String,
    /** The last that it said, with what was pressed here since then. Null until it said something. */
    val state: RemoteState? = null,
    /** When that was, by [SystemClock.elapsedRealtime] */
    val at: Long = 0,
    /** Only what it said itself */
    val told: RemoteState? = null,
    /** Why there is no connection, null while there is one or it is being made */
    @StringRes val failure: Int? = null,
    val isConnected: Boolean = false,
) {
    /** Where the film is now, without being told every second */
    fun positionMs(now: Long = SystemClock.elapsedRealtime()): Long = state?.positionAfter(if (isConnected) now - at else 0) ?: 0

    fun sleepMs(now: Long = SystemClock.elapsedRealtime()): Long? = state?.sleepMs?.let { (it - (now - at)).coerceAtLeast(0) }

    /** With what was just pressed, so that a button does not wait for the computer. What it says next counts. */
    internal fun pressed(action: RemoteAction, value: Long?, track: String?, now: Long): ComputerShown {
        val state = state?.takeIf { isConnected && it.isOpen } ?: return this
        val place = positionMs(now)
        val here = state.copy(positionMs = place, sleepMs = sleepMs(now))
        fun Long.inside() = coerceIn(0, state.lengthMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val next = when (action) {
            RemoteAction.Play -> here.copy(playing = true)
            RemoteAction.Pause -> here.copy(playing = false)
            RemoteAction.SeekTo -> here.copy(positionMs = (value ?: place).inside())
            RemoteAction.SeekBy -> here.copy(positionMs = (place + (value ?: 0)).inside())
            RemoteAction.Volume -> here.copy(volume = (value ?: state.volume.toLong()).coerceIn(0, state.maxVolume.toLong()).toInt())
            RemoteAction.Audio -> here.copy(audioId = track)
            RemoteAction.Subtitle -> here.copy(subtitleId = track)
            RemoteAction.SubtitleDelay -> here.copy(subtitleDelayMs = value ?: 0)
            RemoteAction.Sleep -> here.copy(sleepMs = value?.takeIf { it > 0 }?.let { it * 60_000 }, sleepAtEnd = false)
            RemoteAction.SleepAtEnd -> here.copy(sleepMs = null, sleepAtEnd = true)
            RemoteAction.KeepWatching -> here.copy(stillWatching = false)
            // What comes after these only the computer knows
            RemoteAction.Next, RemoteAction.Skip -> return this
        }
        return copy(state = next, at = now)
    }
}

/**
 * This phone as a remote control for what plays in the desktop app. There is a connection only while the page about it is
 * open, see [open], and it goes on in the background only as long as something plays there.
 */
object ComputerRemote {
    private const val LONGEST_WAIT_MS = 10_000L

    /** Nothing plays there and nobody looks at it here, so there is nothing to stay connected for */
    private const val IDLE_MS = 60_000L

    /** Paused with the phone put away, long enough for a break */
    private const val PAUSED_MS = 15 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var idle: Job? = null

    @Volatile
    private var link: RemoteLink? = null

    private val _shown = MutableStateFlow<ComputerShown?>(null)

    /** Null while the page is closed */
    val shown: StateFlow<ComputerShown?> = _shown.asStateFlow()

    /** The computers that the account in use can steer. Not from a TV, which has a remote control itself. */
    fun computers(): List<PairedDesktop> =
        if (!DesktopSync.isAvailable || !isLayout(PHONE or EMULATOR)) emptyList()
        else DesktopSync.computers.value.filter { it.account == DataStoreHelper.selectedKeyIndex && it.remote && !it.forgotten }

    /** The page it is open for. One that is replaced ends after the next one has begun, and may not close that. */
    private var page: Any? = null

    /** Stays connected to the computer until [close], also when the connection is lost in between */
    @Synchronized
    fun open(id: String, page: Any) {
        this.page = page
        idle?.cancel()
        if (job?.isActive == true && _shown.value?.id == id) return
        disconnect()
        _shown.value = ComputerShown(id, nameOf(id))
        job = scope.launch { follow(id) }
    }

    /** Null closes it for whichever page there is */
    @Synchronized
    fun close(page: Any? = null) {
        if (page != null && page !== this.page) return
        this.page = null
        idle?.cancel()
        disconnect()
        _shown.value = null
    }

    @Synchronized
    private fun disconnect() {
        job?.cancel()
        job = null
        // Waiting for the computer to say something only ends with this
        link?.close()
        link = null
    }

    /** The app is in the background with the page open. What plays stays in the notification, else it ends in a moment. */
    @Synchronized
    fun left(page: Any) {
        if (page !== this.page) return
        val id = _shown.value?.id ?: return
        idle?.cancel()
        idle = scope.launch {
            var since = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(IDLE_MS / 4)
                val shown = _shown.value?.takeIf { it.id == id } ?: return@launch
                val now = SystemClock.elapsedRealtime()
                val open = shown.isConnected && shown.state?.isOpen == true
                if (open && shown.state?.playing == true) since = now
                if (now - since >= if (open) PAUSED_MS else IDLE_MS) {
                    synchronized(this@ComputerRemote) {
                        // Someone came back just now
                        if (!isActive) return@launch
                        disconnect()
                        // The page connects again then
                        _shown.value = ComputerShown(id, shown.name)
                    }
                    return@launch
                }
            }
        }
    }

    private fun nameOf(id: String) = DesktopSync.computers.value.firstOrNull { it.id == id }?.name.orEmpty()

    private suspend fun follow(id: String) {
        val job = currentCoroutineContext().job
        var wait = 1_000L
        while (true) {
            job.ensureActive()
            val failure = try {
                DesktopSync.reach(id) { address, key ->
                    var told = false
                    val own = RemoteLink({ state ->
                        told = true
                        wait = 1_000L
                        show(id) { it.copy(state = state, told = state, at = SystemClock.elapsedRealtime(), failure = null, isConnected = true) }
                    })
                    synchronized(this) {
                        // Else nobody would close it
                        job.ensureActive()
                        link = own
                    }
                    try {
                        own.run(address, key, DesktopSync.deviceName)
                        null
                    } catch (e: SyncException) {
                        // It was the right one, so there is no reason to look for another
                        if (told) R.string.desktop_sync_broken else throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.text
            }
            job.ensureActive()
            show(id) { it.copy(failure = failure, isConnected = false) }
            delay(wait)
            wait = (wait * 2).coerceAtMost(LONGEST_WAIT_MS)
        }
    }

    private fun show(id: String, change: (ComputerShown) -> ComputerShown) {
        while (true) {
            val before = _shown.value?.takeIf { it.id == id } ?: return
            if (_shown.compareAndSet(before, change(before))) return
        }
    }

    @get:StringRes
    private val Exception.text: Int
        get() = when {
            this is RemoteRefused && refusal == RemoteRefusal.Off -> R.string.computer_remote_off
            this is RemoteRefused -> R.string.computer_remote_busy
            this is SyncException && failure == SyncFailure.OldDesktop -> R.string.desktop_sync_old_desktop
            this is SyncException -> failure.message
            else -> R.string.desktop_sync_broken.also { logError(this) }
        }

    fun act(action: RemoteAction, value: Long? = null, track: String? = null) {
        link?.act(action, value, track)
        val id = _shown.value?.id ?: return
        show(id) { it.pressed(action, value, track, SystemClock.elapsedRealtime()) }
    }

    /** Pauses the film there and waits until it has, so that leaving the page does not cut that off */
    suspend fun pauseThere() {
        act(RemoteAction.Pause)
        withTimeoutOrNull(1_500) { shown.first { it?.told?.playing != true } }
    }

    /** What came of opening something there, with the words for it */
    class Sent(val opens: Boolean, @StringRes val text: Int)

    /** Opens a title there, without staying connected */
    suspend fun play(id: String, request: RemotePlay): Sent = try {
        when (DesktopSync.reach(id) { address, key -> RemoteLink.play(address, key, DesktopSync.deviceName, request) }) {
            RemoteAnswer.Opened -> Sent(true, R.string.computer_remote_opened)
            RemoteAnswer.Searches -> Sent(true, R.string.computer_remote_searches)
            RemoteAnswer.NotAllowed -> Sent(false, R.string.computer_remote_not_allowed)
            RemoteAnswer.Locked -> Sent(false, R.string.computer_remote_locked)
            RemoteAnswer.Failed -> Sent(false, R.string.computer_remote_failed)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Sent(false, e.text)
    }

    /** What to open there for [episode] of the page at [url]. Null if the address has a password in it, which stays here. */
    fun request(url: String, episode: ResultEpisode, poster: String?, year: Int?, positionMs: Long? = null, durationMs: Long? = null): RemotePlay? {
        val place = if (positionMs == null) getViewPos(episode.id) else null
        val position = positionMs ?: place?.position
        val duration = durationMs ?: place?.duration
        // What was watched to its end starts again
        val goesOn = position != null && duration != null && duration > 0 && !SyncRecord.isWatched(position, duration)
        return RemotePlay(
            SyncTitle(url, episode.apiName, episode.headerName, episode.tvType.name, poster?.takeIf { SyncRecord.isClean(it) }, year),
            movie = AgeLimit.isMovie(episode.tvType), season = episode.seasonIndex ?: episode.season, episode = episode.episode.takeIf { it > 0 },
            hash = SyncRecord.dataHash(episode.data),
            positionMs = position.takeIf { goesOn }, durationMs = duration.takeIf { goesOn },
        ).takeIf { it.isValid() }
    }

    /** What plays on the computer, to go on with here */
    class HandOver(val hash: String?, val season: Int?, val episode: Int?, val positionMs: Long, val durationMs: Long)

    private val handOver = AtomicReference<HandOver?>(null)

    /** Kept until the page of the title is loaded */
    fun handOver(value: HandOver) = handOver.set(value)

    fun takeHandOver(): HandOver? = handOver.getAndSet(null)

    /** The same episode among those of the page here */
    internal fun <T> pick(value: HandOver, episodes: List<T>, data: (T) -> String, season: (T) -> Int?, number: (T) -> Int?): T? =
        episodes.firstOrNull { SyncRecord.dataHash(data(it)) == value.hash }
            ?: value.episode?.let { wanted -> episodes.firstOrNull { number(it) == wanted && (season(it) ?: 1) == (value.season ?: 1) } }
            // A movie has only the one
            ?: episodes.singleOrNull()
}
