package com.lagradost.cloudstream4.desktop.cast

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The device answered that it cannot play the media */
class CastLoadException(message: String) : IOException(message)

/** What to play on the device, every url is one the device can reach */
data class CastLoad(
    val url: String,
    val contentType: String,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    /** A WebVTT file */
    val subtitleTrackUrl: String? = null,
    val subtitleLanguage: String = "en",
    val subtitleScale: Float = 1f,
    val subtitleBackground: Boolean = false,
    /** HLS with fragmented MP4 segments, the device expects MPEG-TS unless told */
    val fragmentedMp4: Boolean = false,
    val startMs: Long = 0,
    val autoplay: Boolean = true,
)

enum class CastEnd {
    /** The device or the network went away and did not come back */
    Lost,
    /** Stopped with the TV's remote, or another app took the TV over */
    Elsewhere,
}

data class CastStatus(
    val playing: Boolean = false,
    val buffering: Boolean = true,
    val finished: Boolean = false,
    /** Where the video was at [measuredAt], a System.nanoTime() */
    val positionMs: Long = 0,
    val measuredAt: Long = System.nanoTime(),
    val durationMs: Long = 0,
    /** 0 to 100, 0 while muted */
    val volume: Int = 0,
    val muted: Boolean = false,
    /** The device could not go on with the media after it started */
    val failed: Boolean = false,
    val reconnecting: Boolean = false,
    val end: CastEnd? = null,
) {
    fun positionNow(now: Long = System.nanoTime()): Long {
        if (!playing || buffering) return positionMs
        val position = positionMs + (now - measuredAt) / 1_000_000
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }
}

/**
 * Plays media on one Cast device with Google's Default Media Receiver, the player app every device has.
 * [connect] once, then [load] as many times as needed, and [stop].
 */
class CastSession(
    private val address: InetSocketAddress,
    private val heartbeatMs: Long = 5_000,
    private val reconnectDelaysMs: List<Long> = listOf(500, 1_000, 2_000, 4_000, 8_000),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(CastStatus())
    val status: StateFlow<CastStatus> = _status.asStateFlow()

    private val requestIds = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonNode>>()

    @Volatile
    private var channel: CastChannel? = null

    /** The receiver app as running on the device: the id to stop it with, and the address of its messages */
    @Volatile
    private var appSession: String? = null
    @Volatile
    private var transport: String? = null

    @Volatile
    private var mediaSession: Int? = null
    /** The load the device has not answered yet. What it says until then is about the media before it. */
    @Volatile
    private var loadRequest: Int? = null
    @Volatile
    private var ending = false
    private val reconnecting = AtomicBoolean(false)

    /** The position asked for, shown until the device confirms it. Statuses sent before it got there say the old one. */
    @Volatile
    private var seekingTo: Long? = null
    @Volatile
    private var volumeSetAt: Long? = null
    private val volumes = Channel<Int>(Channel.CONFLATED)

    /** This computer's address for the device */
    val localAddress: InetAddress? get() = channel?.localAddress

    /** Connects and opens the player app on the device */
    suspend fun connect() = withContext(Dispatchers.IO) {
        try {
            launchApp()
        } catch (t: Throwable) {
            close()
            throw t
        }
        startJobs()
    }

    private suspend fun launchApp() {
        open()
        val answer = request(RECEIVER, RECEIVER_ID, mapOf("type" to "LAUNCH", "appId" to PLAYER_APP), LAUNCH_TIMEOUT_MS)
        if (answer.type != "RECEIVER_STATUS") throw IOException("The device did not open its player: ${answer.type} ${answer.path("reason").asText()}")
        // The first status can come before the app is ready to talk to
        withTimeoutOrNull(LAUNCH_TIMEOUT_MS) { while (transport == null && channel != null) delay(50) }
        joinApp()
    }

    private fun startJobs() {
        scope.launch {
            // Dragging the volume makes many changes, only the last one matters
            for (level in volumes) runCatching {
                request(RECEIVER, RECEIVER_ID, mapOf("type" to "SET_VOLUME", "volume" to mapOf("level" to level / 100.0)))
                if (_status.value.muted) request(RECEIVER, RECEIVER_ID, mapOf("type" to "SET_VOLUME", "volume" to mapOf("muted" to false)))
            }
        }
        scope.launch {
            // The device only says where it is when something changes
            while (true) {
                delay(10_000)
                if (_status.value.playing) runCatching { refreshMedia() }
            }
        }
    }

    private fun open() {
        val opened = CastChannel.open(address, ::received, ::dropped)
        channel = opened
        send(CONNECTION, RECEIVER_ID, mapOf("type" to "CONNECT"))
        scope.launch {
            while (channel === opened) {
                runCatching { opened.send(message(HEARTBEAT, RECEIVER_ID, mapOf("type" to "PING"))) }
                delay(heartbeatMs)
                if (System.nanoTime() - opened.lastHeardAt > heartbeatMs * 3 * 1_000_000) opened.close()
            }
        }
    }

    private fun joinApp() = send(CONNECTION, transport ?: throw IOException("The player app is not running"), mapOf("type" to "CONNECT"))

    private fun dropped(from: CastChannel) {
        if (channel !== from) return
        channel = null
        failPending()
        startReconnect()
    }

    private fun startReconnect() {
        if (ending || appSession == null || !reconnecting.compareAndSet(false, true)) return
        scope.launch {
            reconnect()
            reconnecting.set(false)
            // Lost again at the very end of reconnecting
            if (channel == null) startReconnect()
        }
    }

    private fun failPending() {
        pending.keys.toList().forEach { id -> pending.remove(id)?.completeExceptionally(IOException("The connection to the device was lost")) }
    }

    /** Wi-Fi hiccups close the connection while the TV goes on playing, it is picked up again if the TV is still at it */
    private suspend fun reconnect() {
        AppLog.log("Cast: connection lost, trying again")
        _status.update { it.copy(reconnecting = true) }
        for (wait in reconnectDelaysMs) {
            delay(wait)
            if (ending) return
            try {
                open()
                request(RECEIVER, RECEIVER_ID, mapOf("type" to "GET_STATUS"))
                // Another app runs there now, noticed by the status itself
                if (_status.value.end != null) return
                joinApp()
                refreshMedia()
                _status.update { it.copy(reconnecting = false) }
                AppLog.log("Cast: connected again")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val failed = channel
                channel = null
                failed?.close()
            }
        }
        end(CastEnd.Lost)
    }

    private fun end(reason: CastEnd) {
        if (ending) return
        ending = true
        AppLog.log("Cast: ended, $reason")
        _status.update { it.copy(positionMs = it.positionNow(), measuredAt = System.nanoTime(), playing = false, reconnecting = false, end = reason) }
        close()
    }

    private fun close() {
        ending = true
        channel?.close()
        channel = null
        failPending()
        scope.cancel()
    }

    // Messages

    private fun message(namespace: String, destination: String, payload: Map<String, Any?>) =
        CastMessage(SENDER_ID, destination, namespace, mapper.writeValueAsString(payload))

    private fun send(namespace: String, destination: String, payload: Map<String, Any?>) =
        (channel ?: throw IOException("Not connected to the device")).send(message(namespace, destination, payload))

    private suspend fun request(namespace: String, destination: String, payload: Map<String, Any?>, timeoutMs: Long = REQUEST_TIMEOUT_MS, id: Int = requestIds.incrementAndGet()): JsonNode {
        val answer = CompletableDeferred<JsonNode>()
        pending[id] = answer
        try {
            withContext(Dispatchers.IO) { send(namespace, destination, payload + ("requestId" to id)) }
            return withTimeoutOrNull(timeoutMs) { answer.await() } ?: throw IOException("The device did not answer")
        } finally {
            pending.remove(id)
        }
    }

    private val JsonNode.type: String get() = path("type").asText()

    private fun received(message: CastMessage) {
        val json = runCatching { mapper.readTree(message.payload) }.getOrNull() ?: return
        when (message.namespace) {
            HEARTBEAT -> if (json.type == "PING") runCatching { send(HEARTBEAT, message.source, mapOf("type" to "PONG")) }
            CONNECTION -> if (json.type == "CLOSE") {
                if (message.source == transport) end(CastEnd.Elsewhere)
                else if (message.source == RECEIVER_ID) channel?.close()
            }
            RECEIVER -> if (json.type == "RECEIVER_STATUS") receiverStatus(json.path("status"))
            MEDIA -> if (json.type == "MEDIA_STATUS") mediaStatus(json)
        }
        json.path("requestId").asInt(0).takeIf { it != 0 }?.let { pending.remove(it)?.complete(json) }
    }

    private fun receiverStatus(status: JsonNode) {
        val volume = status.path("volume")
        // Answers to the previous changes come while the user still drags the volume
        val justSet = volumeSetAt?.let { System.nanoTime() - it < 1_000_000_000 } == true
        if (volume.has("level") && !justSet) {
            val muted = volume.path("muted").asBoolean(false)
            _status.update { it.copy(volume = if (muted) 0 else (volume.path("level").asDouble() * 100).toInt().coerceIn(0, 100), muted = muted) }
        }
        val app = status.path("applications").firstOrNull { it.path("appId").asText() == PLAYER_APP }
        val session = app?.path("sessionId")?.asText()
        val known = appSession
        if (known == null) {
            // Not answered yet on a device that is still opening it
            val address = app?.path("transportId")?.asText()?.ifEmpty { null } ?: return
            appSession = session
            transport = address
        } else if (session != known) end(CastEnd.Elsewhere)
    }

    private fun mediaStatus(json: JsonNode) {
        loadRequest?.let { if (json.path("requestId").asInt() == it) loadRequest = null else return }
        val status = json.path("status").firstOrNull() ?: return
        val id = status.path("mediaSessionId").asInt()
        val state = status.path("playerState").asText()
        val reason = status.path("idleReason").asText()
        val current = mediaSession
        if (state == "IDLE") {
            // The end of what a new load replaces, or of what we stopped ourselves
            if (if (current == null) reason != "ERROR" else id != current) return
            // Not by us, so with the TV's remote or by another phone or computer
            if (reason == "CANCELLED" || reason == "INTERRUPTED") return end(CastEnd.Elsewhere)
        }
        mediaSession = id
        val target = seekingTo
        _status.update {
            it.copy(
                playing = state == "PLAYING" || state == "BUFFERING" || state == "LOADING",
                buffering = state == "BUFFERING" || state == "LOADING",
                finished = state == "IDLE" && reason == "FINISHED",
                failed = state == "IDLE" && reason == "ERROR",
                positionMs = target ?: it.durationMs.takeIf { length -> reason == "FINISHED" && length > 0 } ?: status.path("currentTime").takeIf { time -> time.isNumber && state != "IDLE" }?.let { time -> (time.asDouble() * 1000).toLong() }
                    ?: it.positionNow(),
                measuredAt = System.nanoTime(),
                // Live streams have none, or -1
                durationMs = status.path("media").path("duration").takeIf { length -> length.isNumber && length.asDouble() > 0 }
                    ?.let { length -> (length.asDouble() * 1000).toLong() } ?: it.durationMs,
            )
        }
    }

    // Controls

    /** Starts [media] in place of what played before, throws [CastLoadException] when the device cannot play it */
    suspend fun load(media: CastLoad) {
        mediaSession = null
        // The device says 0 until it reached the place to start from
        seekingTo = media.startMs
        _status.update {
            CastStatus(volume = it.volume, muted = it.muted, reconnecting = it.reconnecting, positionMs = media.startMs, end = it.end)
        }
        val id = requestIds.incrementAndGet()
        loadRequest = id
        try {
            startLoad(media, id)
        } finally {
            if (loadRequest == id) loadRequest = null
            if (seekingTo == media.startMs) seekingTo = null
        }
    }

    private suspend fun startLoad(media: CastLoad, id: Int) {
        val answer = request(MEDIA, app(), loadMessage(media), LOAD_TIMEOUT_MS, id)
        if (answer.type != "MEDIA_STATUS") {
            throw CastLoadException(listOf(answer.type, answer.path("detailedErrorCode").asText(), answer.path("reason").asText()).filter { it.isNotEmpty() }.joinToString(" "))
        }
        // Accepted, but the video itself is only opened now
        val started = withTimeoutOrNull(LOAD_TIMEOUT_MS) { status.first { it.failed || it.end != null || !it.buffering } }
        if (started == null || started.failed) throw CastLoadException("The device gave up on the media")
    }

    private fun loadMessage(media: CastLoad): Map<String, Any?> = mapOf(
        "type" to "LOAD",
        "sessionId" to appSession,
        "autoplay" to media.autoplay,
        "currentTime" to media.startMs / 1000.0,
        "activeTrackIds" to if (media.subtitleTrackUrl != null) listOf(SUBTITLE_TRACK) else emptyList(),
        "media" to buildMap {
            put("contentId", media.url)
            put("contentUrl", media.url)
            put("contentType", media.contentType)
            put("streamType", "BUFFERED")
            put("metadata", buildMap {
                put("metadataType", 0)
                put("title", media.title)
                media.subtitle?.let { put("subtitle", it) }
                media.posterUrl?.let { put("images", listOf(mapOf("url" to it))) }
            })
            if (media.fragmentedMp4) {
                put("hlsSegmentFormat", "fmp4")
                put("hlsVideoSegmentFormat", "fmp4")
            }
            media.subtitleTrackUrl?.let { url ->
                put("tracks", listOf(mapOf(
                    "trackId" to SUBTITLE_TRACK, "type" to "TEXT", "subtype" to "SUBTITLES", "name" to "CloudStream",
                    "language" to media.subtitleLanguage, "trackContentId" to url, "trackContentType" to "text/vtt",
                )))
                put("textTrackStyle", mapOf(
                    "foregroundColor" to "#FFFFFFFF", "backgroundColor" to if (media.subtitleBackground) "#000000A0" else "#00000000",
                    "edgeType" to "OUTLINE", "edgeColor" to "#000000FF", "fontScale" to media.subtitleScale,
                ))
            }
        },
    )

    private fun app(): String = transport ?: throw IOException("The player app is not running")

    private suspend fun media(type: String, vararg extra: Pair<String, Any?>): JsonNode? {
        val id = mediaSession ?: return null
        return request(MEDIA, app(), mapOf("type" to type, "mediaSessionId" to id) + extra)
    }

    private suspend fun refreshMedia() = request(MEDIA, app(), mapOf("type" to "GET_STATUS"))

    suspend fun play() { media("PLAY") }
    suspend fun pause() { media("PAUSE") }

    suspend fun seek(positionMs: Long) {
        seekingTo = positionMs
        _status.update { it.copy(positionMs = positionMs, measuredAt = System.nanoTime()) }
        try {
            // Holding an arrow key asks for a new place many times a second, only the last one is sent
            delay(SEEK_SETTLE_MS)
            if (seekingTo != positionMs) return
            media("SEEK", "currentTime" to positionMs / 1000.0)
        } finally {
            // Not if the user moved on to another place meanwhile
            if (seekingTo == positionMs) seekingTo = null
        }
    }

    /** Shows or hides the subtitle track the media was loaded with */
    suspend fun showSubtitles(show: Boolean) {
        media("EDIT_TRACKS_INFO", "activeTrackIds" to if (show) listOf(SUBTITLE_TRACK) else emptyList<Int>())
    }

    /** [level] is 0 to 100 */
    fun setVolume(level: Int) {
        volumeSetAt = System.nanoTime()
        _status.update { it.copy(volume = level.coerceIn(0, 100)) }
        volumes.trySend(level.coerceIn(0, 100))
    }

    suspend fun toggleMute() {
        volumeSetAt = null
        request(RECEIVER, RECEIVER_ID, mapOf("type" to "SET_VOLUME", "volume" to mapOf("muted" to !_status.value.muted)))
    }

    /** Stops the media and keeps the player app open for the next one */
    suspend fun stopMedia() {
        val id = mediaSession ?: return
        // Forgotten first, so its end is not taken for someone else stopping it
        mediaSession = null
        _status.update { it.copy(playing = false, buffering = true) }
        request(MEDIA, app(), mapOf("type" to "STOP", "mediaSessionId" to id))
    }

    /** Closes the player app on the device, the TV goes back to where it was */
    suspend fun stop() {
        ending = true
        try {
            appSession?.let { id -> request(RECEIVER, RECEIVER_ID, mapOf("type" to "STOP", "sessionId" to id), STOP_TIMEOUT_MS) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Gone already
        } finally {
            close()
        }
    }

    private companion object {
        const val SENDER_ID = "sender-0"
        const val RECEIVER_ID = "receiver-0"
        /** Google's Default Media Receiver */
        const val PLAYER_APP = "CC1AD845"

        const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val MEDIA = "urn:x-cast:com.google.cast.media"

        const val SUBTITLE_TRACK = 1

        const val SEEK_SETTLE_MS = 200L
        const val REQUEST_TIMEOUT_MS = 8_000L
        const val STOP_TIMEOUT_MS = 2_000L
        /** Opening the app wakes a sleeping TV up */
        const val LAUNCH_TIMEOUT_MS = 30_000L
        const val LOAD_TIMEOUT_MS = 45_000L
    }
}
