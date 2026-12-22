package com.lagradost.cloudstream4.desktop.player

import java.io.File

/** A player on another device, like a TV. The engine passes the user's controls on to it while it is in charge. */
interface RemotePlayer {
    fun setPaused(paused: Boolean)
    fun seekTo(ms: Long)
    /** 0 to 100 */
    fun changeVolume(value: Int)
    fun toggleMute()
    /** Ends the video there, the next one follows */
    fun stopMedia()
}

/** What the remote player is doing, shown by the engine as if it played the video itself */
data class RemoteState(
    val playing: Boolean,
    val buffering: Boolean,
    val timeMs: Long,
    /** 0 when not known */
    val lengthMs: Long,
    /** 0 to 100 */
    val volume: Int,
    val finished: Boolean,
)

/**
 * The side of the engine a remote player works with. Everything around the player (progress, shortcuts, next episode,
 * media keys) only knows the engine, so it goes on working while a TV plays.
 */
interface RemoteHost {
    /** The subtitle file shown now, null without one or with one from inside the video */
    val subtitleFile: File?
    val subtitleDelayMs: Long

    /** Pauses the video here and hands the controls to [player] */
    fun startRemote(player: RemotePlayer)
    /** Another video is about to play on the remote player, from [startMs] */
    fun openRemote(startMs: Long)
    fun showRemote(state: RemoteState)
    /** Takes the controls back, the video here is still paused where it was */
    fun stopRemote()
}
