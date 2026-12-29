package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.PlayerLook
import com.lagradost.cloudstream4.together.SteeredPlayer
import kotlin.math.abs

/**
 * What a room needs of the player of this app, which is ExoPlayer in the app and something simple in a test. Nothing
 * that is done here counts as done by a person. Only to be used on the thread of the player.
 */
interface PlayerEngine {
    /** Goes up with every video that is loaded */
    val load: Int
    val stage: EngineStage
    /** Set to play, even if it still waits for data */
    val wantsToPlay: Boolean
    /** Set to play but kept from it by Android, like by a call */
    val isSuppressed: Boolean
    val positionMs: Long
    /** 0 as long as it is not known */
    val lengthMs: Long
    /** A channel has no place that others could be at too */
    val canSeek: Boolean
    /** The speed that is heard, which is not the one asked for when the sound goes to a receiver as it is */
    val speed: Float

    fun play()
    fun pause()
    fun seekTo(ms: Long)
    /** Null for the one this person has chosen */
    fun playAt(speed: Float?)
}

enum class EngineStage {
    /** No video yet, or it was stopped */
    None,
    Buffering,
    Ready,
    Ended,
}

/** The app's player for [com.lagradost.cloudstream4.together.Steering] */
internal class EnginePlayer(private val engine: PlayerEngine, private val now: () -> Long) : SteeredPlayer {
    /** The app is not on the screen anymore, so nobody waits for this person */
    var isAway = false
    /**
     * Paused by Android and not by the person, like when a headset is pulled out. Nobody else can solve that and going on
     * by itself would be heard by everybody around, so for the others it is a video that loads: they wait, and can go on
     * without this person.
     */
    var isHeld = false

    private var asked = 1f
    private var askedAt = 0L
    private var load = 0
    private var ignoresSpeed = false

    override fun look(): PlayerLook {
        val stage = engine.stage
        val length = engine.lengthMs
        val doing = when {
            isAway -> Doing.Away
            // One with no length is an empty one that is there while a torrent starts
            stage == EngineStage.None || stage == EngineStage.Ended && length <= 0 -> Doing.Loading
            stage == EngineStage.Ended -> return PlayerLook(Doing.Finished, length, length)
            stage == EngineStage.Buffering || isHeld || engine.isSuppressed -> Doing.Buffering
            engine.wantsToPlay -> Doing.Playing
            else -> Doing.Paused
        }
        return PlayerLook(doing, engine.positionMs.coerceAtLeast(0), length.coerceAtLeast(0))
    }

    /** Sound that goes to a receiver as it is, and some TVs, only know the normal speed. ExoPlayer tells by staying at it. */
    override val canChangeSpeed: Boolean
        get() {
            if (engine.load != load) {
                load = engine.load
                ignoresSpeed = false
                askedAt = now()
            }
            if (!ignoresSpeed && asked != 1f && engine.stage == EngineStage.Ready && now() - askedAt > SPEED_TAKES_MS && abs(engine.speed - asked) > 0.005f) {
                ignoresSpeed = true
            }
            return !ignoresSpeed
        }

    /** Its pauses are known one by one here, so what is left must not be guessed to be a person's */
    override val hasOtherRemote: Boolean get() = false

    override fun pause() = engine.pause()
    override fun resume() = engine.play()
    override fun seekTo(ms: Long) = engine.seekTo(ms)

    override fun playAt(speed: Float) {
        asked = speed
        askedAt = now()
        engine.playAt(speed)
    }

    private companion object {
        const val SPEED_TAKES_MS = 1_000L
    }
}
