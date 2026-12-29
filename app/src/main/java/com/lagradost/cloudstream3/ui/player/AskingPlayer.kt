package com.lagradost.cloudstream3.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/** What has a say in a player besides the person in front of it: a room of people who watch the same, see [CS3IPlayer.company] */
interface PlayerCompany {
    /** The others are where this player is, and it stays with them */
    val isFollowing: Boolean

    /**
     * Something a person wants: to play or not, or another place. True when it was done for everybody, there is nothing
     * left to do then. What the player or the company does by itself must never come here.
     */
    fun asked(play: Boolean?, seekMs: Long?): Boolean

    /** A video is about to load. True if it has to wait for the word of the others instead of playing right away. */
    fun waitsAtStart(): Boolean

    /** The video ended by itself. True if the next one has to wait for the others, it is opened from there then. */
    fun waitsAtEnd(): Boolean

    /** Android paused it, not a person */
    fun held()

    /** The app went away from the screen, just before the video pauses for that */
    fun left()
    fun returned()
}

/**
 * [exo] for everything of Android that controls a player directly: headsets and watches by the media session, the
 * notification, and the time bar. What they do is done by a person, so [company] is asked first. Without one it is
 * [exo] as it is.
 */
@OptIn(UnstableApi::class)
class AskingPlayer(val exo: ExoPlayer, private val company: () -> PlayerCompany?) : ForwardingPlayer(exo) {
    private fun asked(play: Boolean? = null, seekMs: Long? = null): Boolean = company()?.asked(play, seekMs) == true
    private val isFollowing get() = company()?.isFollowing == true

    override fun play() {
        if (!asked(play = true)) super.play()
    }

    override fun pause() {
        if (!asked(play = false)) super.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (!asked(play = playWhenReady)) super.setPlayWhenReady(playWhenReady)
    }

    /** It would have to load again after, and the others wait for that */
    override fun stop() {
        if (!asked(play = false)) super.stop()
    }

    override fun seekTo(positionMs: Long) {
        if (!asked(seekMs = positionMs)) super.seekTo(positionMs)
    }

    // There is only ever one video in it
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (!asked(seekMs = positionMs)) super.seekTo(mediaItemIndex, positionMs)
    }

    override fun seekToDefaultPosition() {
        if (!asked(seekMs = 0)) super.seekToDefaultPosition()
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (!asked(seekMs = 0)) super.seekToDefaultPosition(mediaItemIndex)
    }

    override fun seekBack() {
        if (!asked(seekMs = currentPosition - seekBackIncrement)) super.seekBack()
    }

    override fun seekForward() {
        if (!asked(seekMs = currentPosition + seekForwardIncrement)) super.seekForward()
    }

    override fun seekToPrevious() {
        if (!asked(seekMs = 0)) super.seekToPrevious()
    }

    // Everybody watches at the same speed
    override fun setPlaybackSpeed(speed: Float) {
        if (!isFollowing) super.setPlaybackSpeed(speed)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (!isFollowing) super.setPlaybackParameters(playbackParameters)
    }
}

/** The ExoPlayer in an [AskingPlayer], for what only that one has */
@get:OptIn(UnstableApi::class)
val Player.exo: ExoPlayer? get() = this as? ExoPlayer ?: (this as? AskingPlayer)?.exo
