package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.abs

/**
 * The phone as a remote control for what plays on the computer. It goes over the same encrypted connection as a sync,
 * which stays open for as long as the phone shows it: the desktop app says what changed when it changes, and the phone
 * says what was pressed. Both say something every [RemoteProtocol.BEAT_MS], so that each notices when the other is gone.
 */
object RemoteProtocol {
    const val BEAT_MS = 8_000L

    /** How often the desktop app looks if there is something to say */
    internal const val LOOK_MS = 150L

    /** The place moved by more than playing on explains */
    internal const val JUMP_MS = 1_500L
    internal const val MAX_TRACKS = 60
    internal const val MAX_TRACK_NAME = 120
    internal const val MAX_REQUEST = 64_000
    internal const val MAX_STATE = 256_000
    internal const val MAX_LENGTH_MS = 100L * 60 * 60 * 1000
}

/** An audio track or a subtitle. What the [id] means is up to the desktop app. */
@Serializable
data class RemoteTrack(val id: String, val name: String)

/** The movie or episode that plays */
@Serializable
data class RemoteEpisode(
    /** As the extension calls it, null for a movie */
    val name: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** Of what the extension calls the episode, the same on both, see [SyncRecord.dataHash] */
    val hash: String? = null,
)

/** Which part the skip button skips, each app has its own words for them */
@Serializable
enum class RemoteSkip { Intro, Recap, Preview, Credits }

/** What the computer plays, all that the page on the phone shows */
@Serializable
data class RemoteState(
    /** Someone else's profile is open there, or nobody's yet. Nothing about what plays is told then. */
    val locked: Boolean = false,
    /** What plays, null for nothing. The url is empty when the extension puts a password into it, see [SyncRecord.isClean]. */
    val title: SyncTitle? = null,
    val episode: RemoteEpisode? = null,
    /** The picture of the episode, or of the title */
    val picture: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    /** 0 until it is known, and for live channels */
    val lengthMs: Long = 0,
    val volume: Int = 0,
    val maxVolume: Int = 100,
    val hasNext: Boolean = false,
    /** The name of the [RemoteSkip] that is offered right now. Not the kind itself, a newer desktop app can have more of them. */
    val skip: String? = null,
    val audio: List<RemoteTrack> = emptyList(),
    val audioId: String? = null,
    val subtitles: List<RemoteTrack> = emptyList(),
    /** Null when they are off */
    val subtitleId: String? = null,
    val subtitleDelayMs: Long = 0,
    /** Until the sleep timer pauses it, null while it is off */
    val sleepMs: Long? = null,
    val sleepAtEnd: Boolean = false,
    /** The next episode waits for someone to say that they are still there */
    val stillWatching: Boolean = false,
) {
    val isOpen: Boolean get() = title != null

    /** Where it is [sinceMs] after this was said, so that not every second of it has to be sent */
    fun positionAfter(sinceMs: Long): Long {
        val moved = if (playing && !buffering) positionMs + sinceMs.coerceAtLeast(0) else positionMs
        return if (lengthMs > 0) moved.coerceAtMost(lengthMs) else moved
    }

    /** If someone who was told [last], [sinceMs] ago, can work out this one without being told */
    internal fun follows(last: RemoteState, sinceMs: Long): Boolean =
        copy(positionMs = 0, sleepMs = null) == last.copy(positionMs = 0, sleepMs = null) && (sleepMs == null) == (last.sleepMs == null) &&
            abs(positionMs - last.positionAfter(sinceMs)) < RemoteProtocol.JUMP_MS

    /** Nothing longer than what a real player has, from either side */
    internal fun checked(): RemoteState {
        if (locked) return RemoteState(locked = true)
        val length = lengthMs.coerceIn(0, RemoteProtocol.MAX_LENGTH_MS)
        val max = maxVolume.coerceIn(1, 1_000)
        return copy(
            title = title?.checked(),
            episode = episode?.run { copy(name = name?.take(SyncRecord.MAX_NAME), hash = hash?.takeIf(SyncRecord::isHash)) },
            picture = picture?.takeIf(::isPicture),
            positionMs = positionMs.coerceIn(0, RemoteProtocol.MAX_LENGTH_MS), lengthMs = length,
            volume = volume.coerceIn(0, max), maxVolume = max,
            audio = audio.checked(), subtitles = subtitles.checked(),
            sleepMs = sleepMs?.coerceIn(0, RemoteProtocol.MAX_LENGTH_MS),
        )
    }

    private fun List<RemoteTrack>.checked() = take(RemoteProtocol.MAX_TRACKS).map { it.copy(id = it.id.take(100), name = it.name.take(RemoteProtocol.MAX_TRACK_NAME)) }

    private fun SyncTitle.checked() = SyncTitle(
        url.takeIf { it.length <= SyncRecord.MAX_URL && SyncRecord.isClean(it) }.orEmpty(),
        api.take(200), name.take(SyncRecord.MAX_NAME), type?.take(40), poster?.takeIf(::isPicture), year?.takeIf { it in 0..9999 },
    )

    private fun isPicture(url: String) = url.length <= SyncRecord.MAX_URL && url.startsWith("http") && SyncRecord.isClean(url)
}

/** What can be pressed on the phone. An older desktop app skips those it does not know. */
enum class RemoteAction {
    Play, Pause,
    /** To a place in milliseconds, or by a number of them */
    SeekTo, SeekBy,
    Volume, Next, Skip,
    /** The id of a track, none turns subtitles off */
    Audio, Subtitle,
    SubtitleDelay,
    /** Minutes, 0 is off */
    Sleep, SleepAtEnd,
    KeepWatching,
}

/** A title to open on the computer, and where to go on in it. Its page is loaded with the extension there. */
@Serializable
data class RemotePlay(
    val title: SyncTitle,
    val movie: Boolean? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** See [RemoteEpisode.hash], null opens the page only */
    val hash: String? = null,
    /** Null goes on where the computer left it */
    val positionMs: Long? = null,
    val durationMs: Long? = null,
) {
    fun isValid(): Boolean = title.url.length in 1..SyncRecord.MAX_URL && SyncRecord.isClean(title.url) &&
        title.api.length in 1..200 && title.name.length in 1..SyncRecord.MAX_NAME && (title.type?.length ?: 0) <= 40 &&
        (title.poster == null || title.poster.length <= SyncRecord.MAX_URL && SyncRecord.isClean(title.poster)) &&
        (title.year == null || title.year in 0..9999) && (hash == null || SyncRecord.isHash(hash)) &&
        listOfNotNull(season, episode).all { abs(it.toLong()) <= 10_000_000 } &&
        listOfNotNull(positionMs, durationMs).all { it in 0..RemoteProtocol.MAX_LENGTH_MS }
}

/** What came of a [RemotePlay] */
enum class RemoteAnswer {
    /** The computer opens it */
    Opened,
    /** It does not have the extension and searches the others for it */
    Searches,
    /** Not for the profile that the phone is paired with, or the one in use there */
    NotAllowed,
    /** The profile that is open there needs a PIN */
    Locked,
    Failed,
}

/** From the phone. Without anything in it, it only says that the phone is still there. */
@Serializable
internal data class RemoteRequest(
    val version: Int = SyncProtocol.VERSION,
    /** The name of a [RemoteAction], not the action itself so that a newer phone can have more of them */
    val action: String? = null,
    val value: Long? = null,
    val track: String? = null,
    val play: RemotePlay? = null,
)

/** From the desktop app. Without anything in it, it only says that nothing changed. */
@Serializable
internal data class RemoteMessage(
    val version: Int = SyncProtocol.VERSION,
    /** The first one says so, any other answer is of an app that knows nothing of this and began to sync */
    val remote: Boolean,
    /** The name of a [RemoteRefusal], the connection ends with it */
    val refused: String? = null,
    val state: RemoteState? = null,
    /** The name of a [RemoteAnswer] */
    val answer: String? = null,
)

enum class RemoteRefusal {
    /** It is turned off on the computer */
    Off,
    /** Too many phones at once */
    Busy,
}

class RemoteRefused(val refusal: RemoteRefusal) : java.io.IOException(refusal.name)

/** The computer, as far as a phone may see and steer it */
interface DesktopRemote {
    /** False ends the connection, looked at all the time and before anything is done */
    val isOpen: Boolean

    fun state(): RemoteState

    /** Returns at once */
    fun act(action: RemoteAction, value: Long?, track: String?)

    /** May take a while */
    fun play(request: RemotePlay): RemoteAnswer
}

/** The desktop's side of the connection, until one of the two ends it */
internal class RemoteServer(private val channel: SecureChannel, private val remote: DesktopRemote, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val sending = ReentrantLock()
    private val over = AtomicBoolean()

    private fun send(message: RemoteMessage) = sending.withLock { channel.send(encode(message)) }

    /** [cut] closes the connection, which is what ends waiting for the phone */
    fun serve(cut: () -> Unit) {
        val teller = thread(name = "PhoneRemote", isDaemon = true) {
            try {
                tell()
            } catch (_: Exception) {
                // The phone is gone, or the player could not be read. The phone asks again if it is still there.
            } finally {
                over.set(true)
                runCatching(cut)
            }
        }
        try {
            while (!over.get()) {
                val request = decode<RemoteRequest>(channel.receive(RemoteProtocol.MAX_REQUEST))
                if (!remote.isOpen) return
                request.play?.let { play ->
                    val answer = if (play.isValid()) runCatching { remote.play(play) }.getOrDefault(RemoteAnswer.Failed) else RemoteAnswer.Failed
                    send(RemoteMessage(remote = true, answer = answer.name))
                }
                val action = RemoteAction.entries.firstOrNull { it.name == request.action } ?: continue
                remote.act(action, request.value, request.track?.take(100))
            }
        } finally {
            over.set(true)
            teller.interrupt()
        }
    }

    private fun tell() {
        var last: RemoteState? = null
        var lastAt = 0L
        while (!over.get() && remote.isOpen) {
            val state = remote.state().checked()
            val at = now()
            val known = last
            if (known == null || !state.follows(known, at - lastAt) || at - lastAt >= RemoteProtocol.BEAT_MS) {
                send(RemoteMessage(remote = true, state = state))
                last = state
                lastAt = at
            }
            TimeUnit.MILLISECONDS.sleep(RemoteProtocol.LOOK_MS)
        }
    }
}

/** The phone's side. [receive] waits on one thread, anything can be sent from another. */
class PhoneRemote internal constructor(private val channel: SecureChannel) : Closeable {
    private val sending = ReentrantLock()

    @Volatile
    private var closed = false

    /** What was said, null for only a sign of life. Both can be there. */
    data class Told(val state: RemoteState?, val answer: RemoteAnswer?)

    fun receive(): Told {
        val message = decode<RemoteMessage>(channel.receive(RemoteProtocol.MAX_STATE))
        message.refused?.let { name -> throw RemoteRefused(RemoteRefusal.entries.firstOrNull { it.name == name } ?: RemoteRefusal.Off) }
        return Told(message.state?.checked(), message.answer?.let { name -> RemoteAnswer.entries.firstOrNull { it.name == name } ?: RemoteAnswer.Failed })
    }

    private fun send(request: RemoteRequest) = sending.withLock { if (!closed) channel.send(encode(request)) }

    fun act(action: RemoteAction, value: Long? = null, track: String? = null) = send(RemoteRequest(action = action.name, value = value, track = track))
    fun play(request: RemotePlay) = send(RemoteRequest(play = request))

    /** Has to be said every [RemoteProtocol.BEAT_MS] */
    fun stillThere() = send(RemoteRequest())

    /** Nothing is sent anymore, the connection itself is for whoever made it to close */
    override fun close() {
        closed = true
    }
}
