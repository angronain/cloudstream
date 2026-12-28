package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.PlayerLook
import com.lagradost.cloudstream4.together.SteeredPlayer

/** The app's player for [Follower]. Only to be used on the UI thread, like the engine. */
internal class EnginePlayer(
    private val engine: VlcEngine,
    /** If the video that is open is the one of the room, and not a short clip or the one before */
    private val isOpen: () -> Boolean,
    /** If no source of it plays, so nobody should wait */
    private val isStuck: () -> Boolean,
    /** If it is kept from playing by something that nobody but this person can solve, like a VPN that is off */
    private val isHeld: () -> Boolean = { false },
) : SteeredPlayer {
    private var speed = 1f
    private var stoppedAt: Long? = null
    private var lastTimeMs = -1L
    private var movedAt = 0L

    /** True while the room steers, so that it does not hear itself */
    var isSteering = false
        private set

    private fun steer(block: VlcEngine.() -> Unit) {
        isSteering = true
        try {
            engine.block()
        } finally {
            isSteering = false
        }
    }

    override fun look(): PlayerLook {
        val now = System.nanoTime()
        if (isStuck()) return PlayerLook(Doing.Away)
        if (!isOpen()) return PlayerLook(Doing.Loading)
        // First of all, so that the room never makes it load something meanwhile
        if (isHeld()) return PlayerLook(Doing.Buffering, engine.timeMs, engine.lengthMs)
        if (engine.timeMs != lastTimeMs) {
            lastTimeMs = engine.timeMs
            movedAt = now
            stoppedAt = null
        }
        if (engine.hasFinished) return PlayerLook(Doing.Finished, engine.lengthMs, engine.lengthMs)
        // It speaks a few times a second, in between it went on at its speed
        fun at(time: Long) = engine.timeMs + ((time - engine.timeSeenAt) / 1e6 * speed).toLong().coerceIn(0, MOST_GUESSED_MS)
        if (engine.isPlaying) stoppedAt = null else if (stoppedAt == null) stoppedAt = now
        val isStalled = engine.isPlaying && now - maxOf(movedAt, engine.timeSeenAt) > STALLED_MS * 1_000_000
        val doing = when {
            engine.isBuffering || isStalled -> Doing.Buffering
            engine.isPlaying -> Doing.Playing
            else -> Doing.Paused
        }
        // Where it stopped is a little after where it last said it was
        val position = at(stoppedAt ?: now)
        return PlayerLook(doing, position, engine.lengthMs)
    }

    override val canChangeSpeed: Boolean get() = engine.remote == null
    override fun pause() = steer { setPaused(true) }

    override fun resume() = steer { setPaused(false) }

    override fun seekTo(ms: Long) = steer {
        // At its end VLC has closed the video
        if (hasFinished) togglePause()
        seekTo(ms)
    }

    override fun playAt(speed: Float) {
        this.speed = speed
        engine.playAt(speed)
    }

    /** The room is left, the player is as it was */
    fun release() {
        speed = 1f
        engine.playAt(null)
    }

    private companion object {
        const val MOST_GUESSED_MS = 1_000L
        const val STALLED_MS = 1_500L
    }
}
