package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.player.ActivePlayer
import com.lagradost.cloudstream4.desktop.player.PlayerMoment
import com.lagradost.cloudstream4.desktop.player.PlayerSteering
import com.lagradost.cloudstream4.desktop.player.SleepMode
import com.lagradost.cloudstream4.desktop.player.SleepTimer
import com.lagradost.cloudstream4.sync.DesktopRemote
import com.lagradost.cloudstream4.sync.RemoteAction
import com.lagradost.cloudstream4.sync.RemoteAnswer
import com.lagradost.cloudstream4.sync.RemoteEpisode
import com.lagradost.cloudstream4.sync.RemotePlay
import com.lagradost.cloudstream4.sync.RemoteState
import com.lagradost.cloudstream4.sync.RemoteTrack
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Someone pressed "Play on the computer" on [phone] */
data class PhoneRequest(val phone: PairedPhone, val media: MediaEntry, val play: RemotePlay)

/** The app's own player and window, for the phones that steer it. Off with the setting, whatever they were told before. */
object PhoneRemotes {
    private val _requests = MutableSharedFlow<PhoneRequest>(extraBufferCapacity = 4)

    /** What phones want opened, for the window. Nothing is kept for later: a film must not start by itself then. */
    val requests: SharedFlow<PhoneRequest> = _requests.asSharedFlow()

    fun of(id: String): DesktopRemote? = SteeredComputer(
        phone = { PhoneSync.pairings.run { phones.value.firstOrNull { it.id == id }?.takeIf { secret(id) != null } } },
        isOn = { AppData.settings.value.run { phoneSync && phoneRemote } },
        active = { Profiles.active.value.takeIf { Profiles.chosen.value } },
        profiles = { Profiles.list.value },
        player = { ActivePlayer.now }, steer = ActivePlayer::steer, sleep = SleepTimer.shared,
        allows = { media, profile -> ContentLimit.allows(media, profile) },
        hasExtension = { APIHolder.getApiFromNameNull(it) != null },
        open = { _requests.subscriptionCount.value > 0 && _requests.tryEmit(it) },
    ).takeIf { it.isOpen }
}

/** What one phone sees of this computer and may do with it, by the rules for the profile it is paired with */
internal class SteeredComputer(
    /** Null once it was removed */
    private val phone: () -> PairedPhone?,
    private val isOn: () -> Boolean,
    /** Null until someone said who is watching */
    private val active: () -> Profile?,
    private val profiles: () -> List<Profile>,
    private val player: () -> PlayerMoment?,
    private val steer: (PlayerSteering.() -> Unit) -> Unit,
    private val sleep: SleepTimer,
    private val allows: suspend (MediaEntry, String) -> Boolean,
    private val hasExtension: (String) -> Boolean,
    /** False if there is no window to open it in */
    private val open: (PhoneRequest) -> Boolean,
) : DesktopRemote {
    override val isOpen: Boolean get() = isOn() && phone() != null

    /**
     * If the phone's own profile could open the one in use here without a PIN. With one the phone neither learns what
     * plays nor stops it: whoever holds it can be in another room, or a child.
     */
    private fun mayReach(): Boolean {
        val own = phone()?.let { phone -> profiles().firstOrNull { it.id == phone.profileId } } ?: return false
        val used = active() ?: return false
        return own.id == used.id || ProfileRules.toOpen(own, used, profiles()).isEmpty()
    }

    override fun state(): RemoteState {
        if (!mayReach()) return RemoteState(locked = true)
        val now = player() ?: return RemoteState()
        // Not even their addresses leave this computer when the extension puts a password in them, as with the sync
        fun clean(text: String) = text.takeIf { SyncRecord.isClean(it) }
        val media = now.media
        val timer = sleep.mode.value
        return RemoteState(
            title = SyncTitle(clean(media.url).orEmpty(), media.apiName, media.name, media.type?.name, media.posterUrl?.let(::clean), media.year),
            episode = RemoteEpisode(now.episodeName, now.season, now.episode, SyncRecord.dataHash(now.data)),
            picture = now.pictureUrl?.let(::clean),
            playing = now.isPlaying, buffering = now.isLoading, positionMs = now.positionMs, lengthMs = now.lengthMs,
            volume = now.volume, maxVolume = now.maxVolume, hasNext = now.hasNext, skip = now.skip?.name,
            audio = now.audio.map { RemoteTrack(it.id, it.name) }, audioId = now.audioId,
            subtitles = now.subtitles.map { RemoteTrack(it.id, it.name) }, subtitleId = now.subtitleId, subtitleDelayMs = now.subtitleDelayMs,
            sleepMs = if (timer is SleepMode.At) sleep.remainingMs else null, sleepAtEnd = timer == SleepMode.EndOfEpisode,
            stillWatching = now.asksStillWatching,
        )
    }

    override fun act(action: RemoteAction, value: Long?, track: String?) {
        if (!isOpen || !mayReach()) return
        when (action) {
            RemoteAction.Play -> steer { setPaused(false) }
            RemoteAction.Pause -> steer { setPaused(true) }
            RemoteAction.SeekTo -> value?.let { steer { seekTo(it) } }
            RemoteAction.SeekBy -> value?.let { steer { skip(it) } }
            RemoteAction.Volume -> value?.let { steer { changeVolume(it.coerceIn(0, 1_000).toInt()) } }
            RemoteAction.Next -> steer { next() }
            RemoteAction.Skip -> steer { skipPart() }
            RemoteAction.Audio -> track?.let { steer { selectAudio(it) } }
            RemoteAction.Subtitle -> steer { selectSubtitle(track) }
            RemoteAction.SubtitleDelay -> value?.let { steer { changeSubtitleDelay(it) } }
            RemoteAction.Sleep -> value?.let { minutes -> steer { if (minutes in 1..MAX_SLEEP) sleep.start(minutes.toInt()) else sleep.cancel() } }
            RemoteAction.SleepAtEnd -> steer { sleep.startEndOfEpisode() }
            RemoteAction.KeepWatching -> steer { keepWatching() }
        }
    }

    override fun play(request: RemotePlay): RemoteAnswer {
        val phone = phone()?.takeIf { isOn() } ?: return RemoteAnswer.Failed
        if (!mayReach()) return RemoteAnswer.Locked
        val used = active() ?: return RemoteAnswer.Locked
        val title = request.title
        val media = MediaEntry(title.name, title.url, title.api, title.poster, title.type?.let { name -> TvType.entries.firstOrNull { it.name == name } }, year = title.year)
        // By what the phone says it is. The page says what it really is, it is asked again with that before it plays.
        val allowed = runBlocking { withTimeoutOrNull(LOOK_UP_MS) { allows(media, phone.profileId) && (used.id == phone.profileId || allows(media, used.id)) } }
        if (allowed != true) return RemoteAnswer.NotAllowed
        if (!open(PhoneRequest(phone, media, request))) return RemoteAnswer.Failed
        AppLog.log("Phone remote: a phone opens a title")
        return if (hasExtension(title.api)) RemoteAnswer.Opened else RemoteAnswer.Searches
    }

    private companion object {
        const val MAX_SLEEP = 24 * 60L
        const val LOOK_UP_MS = 12_000L
    }
}
