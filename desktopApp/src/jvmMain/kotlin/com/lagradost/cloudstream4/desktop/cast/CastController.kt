package com.lagradost.cloudstream4.desktop.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import com.lagradost.cloudstream4.desktop.player.RemoteHost
import com.lagradost.cloudstream4.desktop.player.RemotePlayer
import com.lagradost.cloudstream4.desktop.player.RemoteState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** A video as the player knows it, with what the TV shows while it loads */
class CastMedia(
    val link: ExtractorLink,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val posterHeaders: Map<String, String> = emptyMap(),
)

/**
 * Plays the player's video on a TV: connects, serves the video on the network, keeps [host] showing what the TV does
 * and passes its controls on. Everything here runs on the thread of [scope], the UI's.
 */
class CastController(private val host: RemoteHost, private val scope: CoroutineScope) : RemotePlayer {
    /** The TV in use, null while the video plays here */
    var device by mutableStateOf<CastDevice?>(null)
        private set
    var isConnecting by mutableStateOf(false)
        private set
    /** Said for a few seconds over the player */
    var notice by mutableStateOf<String?>(null)
        private set

    /** Playback comes back here: the place the TV was at, and whether to go on playing */
    var onReturn: (positionMs: Long, play: Boolean) -> Unit = { _, _ -> }

    private enum class Phase { Nothing, Loading, Playing }

    private var phase = Phase.Nothing
    private var session: CastSession? = null
    private var server: CastServer? = null
    private var media: CastMedia? = null
    /** Where the media is loaded from, its place until the TV says one */
    private var startMs = 0L
    private var jobs = mutableListOf<Job>()
    private var loading: Job? = null
    private var shutdownHook: Thread? = null

    /** What the TV was given for the current media, kept when it is loaded again for another subtitle */
    private class Served(val media: CastMedia, val url: String, val format: CastFormat, val posterUrl: String?)
    private var served: Served? = null

    private data class Subtitle(val file: File, val changedAt: Long, val delayMs: Long)
    private val wantedSubtitle: Subtitle? get() = host.subtitleFile?.let { Subtitle(it, it.lastModified(), host.subtitleDelayMs) }
    /** The subtitle track the TV has, which can be hidden */
    private var subtitleOnTv: Subtitle? = null
    private var subtitleUrl: String? = null
    private var subtitleShown = false

    // Starting and ending

    fun start(device: CastDevice, media: CastMedia, positionMs: Long) {
        AppLog.log("Cast: connecting to a ${device.model ?: "device"}")
        if (this.device == null) host.startRemote(this) else closeSession()
        this.device = device
        this.media = media
        startMs = positionMs
        notice = null
        isConnecting = true
        val session = CastSession(InetSocketAddress(device.address, device.port)).also { session = it }
        shutdownHook = Thread { runBlocking { session.stop() } }.also { Runtime.getRuntime().addShutdownHook(it) }
        jobs += scope.launch {
            try {
                session.connect()
                server = withContext(Dispatchers.IO) { CastServer(session.localAddress ?: throw java.io.IOException("Not connected to the device")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("Cast: could not connect, ${e.message}")
                giveBack(tr("Could not connect to {0}", device.name), play = true)
                return@launch
            }
            isConnecting = false
            watch(session)
            // The one of now, the user may have moved on to another source while it connected
            load(startMs)
        }
    }

    /**
     * Plays [media] on the TV in place of what it plays now.
     * @return false when not casting, the video is then for the player here
     */
    fun open(media: CastMedia, positionMs: Long): Boolean {
        if (device == null) return false
        host.openRemote(positionMs)
        this.media = media
        startMs = positionMs
        if (!isConnecting) load(positionMs)
        return true
    }

    /** The user is done with the TV */
    fun stop() {
        if (device != null) giveBack(null, play = true)
    }

    /** The player closes. The video ends on the TV too, it comes from this computer and nothing here could control it. */
    fun release() {
        if (device == null) return
        closeSession()
        device = null
    }

    private fun giveBack(message: String?, play: Boolean) {
        val position = position()
        val finished = phase == Phase.Playing && session?.status?.value?.finished == true
        closeSession()
        device = null
        host.stopRemote()
        message?.let(::say)
        onReturn(position, play && !finished)
    }

    private fun closeSession() {
        val session = session
        val hook = shutdownHook
        this.session = null
        shutdownHook = null
        isConnecting = false
        phase = Phase.Nothing
        jobs.forEach { it.cancel() }
        jobs.clear()
        loading?.cancel()
        served = null
        subtitleOnTv = null
        subtitleUrl = null
        subtitleShown = false
        val server = server
        this.server = null
        // Outlives the player, the TV is told to stop even when the window closes
        cleanup.launch {
            server?.close()
            session?.stop()
            // Refused when the app is quitting, the hook then does the same again
            hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        }
    }

    private fun say(text: String) {
        notice = text
        scope.launch {
            delay(NOTICE_MS)
            if (notice == text) notice = null
        }
    }

    // Playing

    private fun position(): Long = session?.takeIf { phase == Phase.Playing }?.status?.value?.positionNow() ?: startMs

    private fun watch(session: CastSession) {
        jobs += scope.launch {
            session.status.collect { status ->
                val name = device?.name
                when {
                    status.end == CastEnd.Lost -> giveBack(tr("Lost the connection to {0}", name), play = false)
                    status.end == CastEnd.Elsewhere -> giveBack(tr("Stopped on {0}", name), play = false)
                    status.failed && phase == Phase.Playing -> giveBack(tr("{0} could not go on playing this video", name), play = true)
                    else -> show(session)
                }
            }
        }
        jobs += scope.launch {
            // The TV only says something when it changes, the time moves on in between
            while (true) {
                delay(250)
                show(session)
            }
        }
        jobs += scope.launch {
            snapshotFlow { wantedSubtitle }.collectLatest {
                // Changing the delay takes a few clicks
                delay(SUBTITLE_SETTLE_MS)
                loading?.join()
                if (phase == Phase.Playing) updateSubtitle(session)
            }
        }
    }

    private fun show(session: CastSession) {
        val status = session.status.value
        when (phase) {
            Phase.Nothing -> Unit
            Phase.Loading -> host.showRemote(RemoteState(playing = false, buffering = true, startMs, 0, status.volume, finished = false))
            Phase.Playing -> host.showRemote(
                RemoteState(
                    playing = status.playing && !status.finished,
                    buffering = status.buffering || status.reconnecting,
                    timeMs = status.positionNow(),
                    lengthMs = status.durationMs,
                    volume = status.volume,
                    finished = status.finished,
                )
            )
        }
    }

    private fun load(fromMs: Long, autoplay: Boolean = true, settleMs: Long = 0) {
        val session = session ?: return
        val server = server ?: return
        val media = media ?: return
        startMs = fromMs
        phase = Phase.Loading
        show(session)
        loading?.cancel()
        loading = scope.launch {
            try {
                delay(settleMs)
                val served = served?.takeIf { it.media === media } ?: run {
                    // Another video, nothing of the last one is served anymore
                    subtitleOnTv = null
                    subtitleUrl = null
                    serve(server, media).also { served = it }
                }
                val subtitle = wantedSubtitle
                if (subtitle != subtitleOnTv) {
                    subtitleUrl?.let(server::remove)
                    subtitleUrl = subtitle?.let { withContext(Dispatchers.IO) { serveSubtitle(server, it) } }
                    subtitleOnTv = subtitle
                }
                subtitleShown = subtitleUrl != null
                val settings = AppData.settings.value
                session.load(
                    CastLoad(
                        url = served.url,
                        contentType = served.format.contentType,
                        fragmentedMp4 = served.format.fragmentedMp4,
                        title = media.title,
                        subtitle = media.subtitle,
                        posterUrl = served.posterUrl,
                        subtitleTrackUrl = subtitleUrl,
                        subtitleLanguage = I18n.current,
                        subtitleScale = settings.subtitleScale / 100f,
                        subtitleBackground = settings.subtitleBackground,
                        startMs = fromMs,
                        autoplay = autoplay,
                    )
                )
                phase = Phase.Playing
                show(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Ended while it loaded, the status says why
                if (session.status.value.end != null) return@launch
                AppLog.log("Cast: the video did not load, ${e.message}. The TV asked for ${server.requestCount} files.")
                val name = device?.name
                giveBack(
                    when {
                        e is CastUnsupportedException -> tr("This source cannot be sent to a TV, try another one")
                        e !is CastLoadException -> tr("Lost the connection to {0}", name)
                        // It never came for the video, so the format has nothing to do with it
                        server.requestCount == 0 -> tr("{0} could not reach this computer. Check that a firewall does not block CloudStream.", name)
                        else -> tr("{0} cannot play this video, its picture or sound format may not be supported. It plays here instead.", name)
                    },
                    play = true,
                )
            }
        }
    }

    private suspend fun serve(server: CastServer, media: CastMedia): Served = withContext(Dispatchers.IO) {
        server.clear()
        val link = media.link
        val headers = HlsPlaylist.requestHeaders(link.headers, link.referer)
        val client = app.baseClient.newBuilder().callTimeout(PROBE_TIMEOUT_S, TimeUnit.SECONDS).build()
        val format = CastProbe.format(link.url, headers, link.type, client)
        AppLog.log("Cast: sending ${format.contentType}${if (format.fragmentedMp4) " in MP4 pieces" else ""}")
        Served(
            media, server.addUrl(link.url, headers), format,
            media.posterUrl?.takeIf { it.startsWith("http") }?.let { server.addUrl(it, HlsPlaylist.requestHeaders(media.posterHeaders, null)) },
        )
    }

    private fun serveSubtitle(server: CastServer, subtitle: Subtitle): String? = try {
        server.addText(WebVtt.convert(subtitle.file, subtitle.delayMs), "text/vtt; charset=utf-8", "vtt")
    } catch (e: Exception) {
        logError(e)
        null
    }

    /** Tracks are only given when a video loads, so another subtitle or delay loads it again at the same place */
    private suspend fun updateSubtitle(session: CastSession) {
        val wanted = wantedSubtitle
        when {
            wanted != null && wanted != subtitleOnTv -> if (!session.status.value.finished) load(position(), autoplay = session.status.value.playing)
            (wanted != null) != subtitleShown && subtitleUrl != null -> ask {
                session.showSubtitles(wanted != null)
                subtitleShown = wanted != null
            }
        }
    }

    // The user's controls

    private suspend fun ask(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The connection's own checks notice a device that is gone
            AppLog.log("Cast: ${e.message}")
        }
    }

    private fun control(block: suspend (CastSession) -> Unit) {
        val session = session ?: return
        jobs.removeAll { it.isCompleted }
        jobs += scope.launch { ask { block(session) } }
    }

    private val isFinished: Boolean get() = session?.status?.value?.finished == true

    override fun setPaused(paused: Boolean) {
        if (phase != Phase.Playing) return
        if (isFinished) {
            if (!paused) load(0)
        } else control { if (paused) it.pause() else it.play() }
    }

    override fun seekTo(ms: Long) {
        when {
            phase == Phase.Playing && !isFinished -> control { it.seek(ms) }
            isConnecting -> startMs = ms
            phase != Phase.Nothing -> load(ms, settleMs = 300)
        }
    }

    override fun changeVolume(value: Int) {
        session?.setVolume(value)
    }

    override fun toggleMute() = control { it.toggleMute() }

    override fun stopMedia() {
        phase = Phase.Nothing
        loading?.cancel()
        control { it.stopMedia() }
    }

    private companion object {
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val NOTICE_MS = 8_000L
        const val SUBTITLE_SETTLE_MS = 1_200L
        const val PROBE_TIMEOUT_S = 20L
    }
}
