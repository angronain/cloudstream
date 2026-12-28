package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.data.MediaEntry

/** A track as the player's menus have it */
data class SteeredTrack(val id: String, val name: String)

/** What the player shows at one moment */
data class PlayerMoment(
    val media: MediaEntry,
    /** What the extension calls the episode or movie */
    val data: String,
    /** The name of the episode, null for a movie */
    val episodeName: String?,
    val season: Int?,
    val episode: Int?,
    val pictureUrl: String?,
    val isPlaying: Boolean,
    /** It is not here yet, or waits for more */
    val isLoading: Boolean,
    val positionMs: Long,
    /** 0 until it is known */
    val lengthMs: Long,
    val volume: Int,
    val maxVolume: Int,
    val hasNext: Boolean,
    /** The button to skip a part of it that is on screen right now */
    val skip: SkipKind?,
    val audio: List<SteeredTrack>,
    val audioId: String?,
    val subtitles: List<SteeredTrack>,
    /** Null when they are off */
    val subtitleId: String?,
    val subtitleDelayMs: Long,
    /** The next episode waits for an answer to "Still watching?" */
    val asksStillWatching: Boolean,
)

enum class SkipKind { Intro, Recap, Preview, Credits }

/**
 * The open player for who is not in front of it, like a phone. All of it does the same as the player's own buttons, also
 * for "Still watching?", the place it is saved at and a TV it plays on. [now] can be read from any thread, the rest
 * is for the window's thread, see [ActivePlayer.steer].
 */
interface PlayerSteering {
    val now: PlayerMoment
    fun setPaused(paused: Boolean)
    fun seekTo(ms: Long)
    fun skip(ms: Long)
    fun changeVolume(volume: Int)
    fun next()
    /** What [PlayerMoment.skip] offers */
    fun skipPart()
    fun selectAudio(id: String)
    /** Null turns them off */
    fun selectSubtitle(id: String?)
    fun changeSubtitleDelay(ms: Long)
    /** The answer to "Still watching?" */
    fun keepWatching()
}
