package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.ActivePlayer
import com.lagradost.cloudstream4.desktop.player.PlayerMoment
import com.lagradost.cloudstream4.desktop.player.PlayerSteering
import com.lagradost.cloudstream4.desktop.player.SkipKind
import com.lagradost.cloudstream4.desktop.player.SteeredTrack
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.sync.SyncRecord

/** Which part [SkipStamp.label] names */
internal val SkipStamp.kind: SkipKind
    get() = when (type) {
        SkipType.Recap -> SkipKind.Recap
        SkipType.Preview -> SkipKind.Preview
        SkipType.Opening, SkipType.MixedOpening, SkipType.Intro -> SkipKind.Intro
        SkipType.Ending, SkipType.MixedEnding, SkipType.Credits -> SkipKind.Credits
    }

/** The subtitles that can be picked from afar: those inside the video and the files, both as in the player's menu */
internal class SteeredSubtitles(
    private val files: List<SubtitleFile>,
    private val first: FirstSubtitle,
    private val pickNative: (Int) -> Unit,
    private val pickFile: (SubtitleFile) -> Unit,
) {
    val tracks: List<SteeredTrack>
        get() {
            val names = HashMap<String, Int>()
            val translated = first.translation?.let { SteeredTrack(TRANSLATED, it.label()) }
            return listOfNotNull(translated) + files.map { file ->
                val name = file.lang.ifBlank { file.langTag.orEmpty() }
                val number = names.merge(name, 1, Int::plus)!!
                SteeredTrack(idOf(file), if (number > 1) tr("{0} {1}", name, number) else name)
            }
        }
    val shown: String? get() = if (first.translation != null) TRANSLATED else first.active?.let(::idOf)

    fun pick(id: String?) {
        if (id == TRANSLATED) return
        val native = id?.removePrefix(NATIVE)?.toIntOrNull()
        when {
            id == null -> pickNative(-1)
            id.startsWith(NATIVE) -> if (native != null) pickNative(native)
            else -> files.firstOrNull { idOf(it) == id }?.let(pickFile)
        }
    }

    companion object {
        const val NATIVE = "video:"
        private const val TRANSLATED = "translated"

        /** Not its url, which is nothing for others to know */
        private fun idOf(file: SubtitleFile) = SyncRecord.hash(file.url, 8)
    }
}

/** What the player lets others do with it, see [PlayerSteering]. The screen says what it shows with every change. */
internal class SteeredPlayer(private val engine: VlcEngine) : PlayerSteering {
    /** All of one moment together, it is read from other threads */
    class Shown(
        val route: Route.Player,
        val playable: Playable,
        /** The engine has the video of [playable] open */
        val isOpen: Boolean,
        val stamps: List<SkipStamp>,
        val autoSkip: AutoSkip,
        val asksStillWatching: Boolean,
        val playNext: (() -> Unit)?,
        val goOn: () -> Unit,
    )

    @Volatile
    var shown: Shown? = null

    /** Null in picture-in-picture, where only those inside the video can be picked */
    @Volatile
    var subtitles: SteeredSubtitles? = null

    private fun stamp() = shown?.takeIf { it.isOpen }?.stamps?.firstOrNull { it.contains(engine.timeMs) }

    override val now: PlayerMoment
        get() {
            val shown = checkNotNull(shown) { "Not on screen yet" }
            val media = shown.route.media
            val playable = shown.playable
            val native = engine.subtitleTracks.filter { it.id >= 0 }.map { SteeredTrack(SteeredSubtitles.NATIVE + it.id, it.name) }
            val files = subtitles
            return PlayerMoment(
                media = media, data = playable.data,
                episodeName = if (shown.route.playlist.size > 1 || playable.episode != null) nameOf(media.name, playable) else null,
                season = playable.season, episode = playable.episode, pictureUrl = playable.posterUrl ?: media.posterUrl,
                isPlaying = engine.isPlaying, isLoading = !shown.isOpen || engine.isBuffering,
                positionMs = if (shown.isOpen) engine.timeMs else 0, lengthMs = if (shown.isOpen) engine.lengthMs else 0,
                volume = engine.volume, maxVolume = engine.maxVolume,
                hasNext = shown.playNext != null, skip = stamp()?.kind,
                audio = engine.audioTracks.filter { it.id >= 0 }.map { SteeredTrack(it.id.toString(), it.name) },
                audioId = engine.audioTrack.takeIf { it >= 0 }?.toString(),
                subtitles = native + files?.tracks.orEmpty(),
                subtitleId = files?.shown ?: engine.subtitleTrack.takeIf { id -> engine.subtitleTracks.any { it.id == id && id >= 0 } }?.let { SteeredSubtitles.NATIVE + it },
                subtitleDelayMs = engine.subtitleDelayMs, asksStillWatching = shown.asksStillWatching,
            )
        }

    override fun setPaused(paused: Boolean) {
        // At the end there is nothing left to go on with, it starts again like with the player's own button
        if (!paused && engine.hasFinished) engine.togglePause() else engine.setPaused(paused)
    }

    override fun seekTo(ms: Long) = engine.seekTo(ms)
    override fun skip(ms: Long) = engine.skip(ms)
    override fun changeVolume(volume: Int) = engine.changeVolume(volume)

    override fun next() {
        val shown = shown ?: return
        if (shown.asksStillWatching) shown.goOn() else shown.playNext?.invoke()
    }

    override fun skipPart() {
        val stamp = stamp() ?: return
        shown?.autoSkip?.skippedByHand(stamp)
        // The last second is left to play, as with the button on screen
        engine.seekTo(minOf(stamp.endMs, engine.lengthMs - 1_000))
    }

    override fun selectAudio(id: String) {
        val track = engine.audioTracks.firstOrNull { it.id >= 0 && it.id.toString() == id } ?: return
        engine.selectAudio(track.id)
        shown?.route?.media?.url?.let { AppData.library.setAudioPreference(it, track.name) }
    }

    override fun selectSubtitle(id: String?) {
        subtitles?.let { return it.pick(id) }
        if (id == null) return engine.selectSubtitle(-1)
        val track = id.removePrefix(SteeredSubtitles.NATIVE).toIntOrNull() ?: return
        if (engine.subtitleTracks.any { it.id == track }) engine.selectSubtitle(track)
    }

    override fun changeSubtitleDelay(ms: Long) = engine.changeSubtitleDelay(ms.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS))

    override fun keepWatching() {
        shown?.takeIf { it.asksStillWatching }?.goOn?.invoke()
    }

    /** Without the title and the numbers in front, which are said on their own. Null for an episode that has only those. */
    private fun nameOf(show: String, playable: Playable): String? = playable.title.removePrefix("$show · ").let {
        if (playable.episode == null) it else it.substringAfter(" · ", "").ifEmpty { null }
    }

    private companion object {
        const val MAX_DELAY_MS = 10 * 60_000L
    }
}

/** Others can steer the player for as long as it is open */
@Composable
internal fun rememberSteeredPlayer(engine: VlcEngine): SteeredPlayer {
    val player = remember(engine) { SteeredPlayer(engine) }
    DisposableEffect(player) {
        ActivePlayer.steering = player
        onDispose { if (ActivePlayer.steering === player) ActivePlayer.steering = null }
    }
    return player
}
