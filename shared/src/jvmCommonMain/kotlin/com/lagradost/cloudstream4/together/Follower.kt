package com.lagradost.cloudstream4.together

import kotlin.math.abs

/**
 * All the room can do with a player, and all it knows of it. Each app has its own behind it, a test has one too. What a
 * person does with the player, by keys, a remote or a phone, is for the app to hear and to give to [Room.move].
 */
interface SteeredPlayer {
    /** With the position right now, not the one the player last spoke of */
    fun look(): PlayerLook
    /** A TV cannot play a little faster */
    val canChangeSpeed: Boolean
    /** Someone can pause it without this app hearing of it, with the remote of a TV that only shows the video */
    val hasOtherRemote: Boolean get() = !canChangeSpeed
    fun pause()
    fun resume()
    fun seekTo(ms: Long)
    /** 1 is normal */
    fun playAt(speed: Float)
}

/** What to do to the player next */
sealed interface Step {
    data object Pause : Step
    data object Resume : Step
    data class SeekTo(val ms: Long) : Step
    data class Speed(val speed: Float) : Step
}

/**
 * Keeps one player where the room is. Small differences are made up for by playing up to 5% faster or slower, which
 * nobody hears since VLC keeps the pitch. Whoever is a few seconds ahead waits until the others are there, as jumping
 * back would load the video again. Only what is left is a jump.
 */
class Follower(private val now: () -> Long) {
    /** The last jump of the room this player has done and is ready after */
    var jumpDone = 0L
        private set
    var speed = 1f
        private set

    /** Nothing is decided until then: a player needs a moment until it says what it was told to do */
    private var quietUntil = Long.MIN_VALUE
    private var soughtAt: Long? = null
    private var soughtFor = 0L
    /** How long this player takes from being told until it plays at another place, learned from each jump */
    private var seekLagMs = FIRST_SEEK_LAG_MS
    /** The same for going on after a pause */
    private var resumeLagMs = FIRST_RESUME_LAG_MS
    private var resumedAt: Long? = null
    private val errors = ArrayDeque<Long>()

    /** How far the player is ahead of the room, null while that says nothing */
    var errorMs: Long? = null
        private set

    /** Another video is open, or nothing is followed for now */
    fun reset() {
        quietUntil = Long.MIN_VALUE
        soughtAt = null
        resumedAt = null
        errors.clear()
        errorMs = null
        speed = 1f
    }

    /** The video was opened at the place of the room, so there is nothing to jump to */
    private fun rest(ms: Long) {
        quietUntil = now() + ms
        errors.clear()
    }

    private fun seek(goal: Goal, to: Long): List<Step> {
        soughtAt = now()
        soughtFor = goal.jump
        resumedAt = null
        rest(SEEK_QUIET_MS)
        // Waits there for its moment, so it is right however long the jump takes
        return normal() + Step.Pause + Step.SeekTo(to.coerceAtLeast(0))
    }

    private fun normal(): List<Step> = if (speed == 1f) emptyList() else {
        speed = 1f
        listOf(Step.Speed(1f))
    }

    /** What to do now, in this order. Call it about ten times a second. */
    fun next(goal: Goal, look: PlayerLook, canChangeSpeed: Boolean = true): List<Step> {
        val now = now()
        val isOpen = look.doing == Doing.Playing || look.doing == Doing.Paused
        // As if it went on before the start as well, so that who is behind can start earlier
        val target = if (goal.isRunning) goal.positionMs - goal.startsInMs else goal.positionMs
        val error = look.positionMs - target
        if (!isOpen) {
            errorMs = null
            // Seeking brings a video back that is at its end
            if (look.doing == Doing.Finished && goal.jump > jumpDone && goal.positionMs < look.lengthMs - END_MS) return seek(goal, goal.positionMs)
            if (look.doing == Doing.Finished) jumpDone = maxOf(jumpDone, goal.jump)
            return emptyList()
        }
        if (now < quietUntil) return emptyList()
        // Past the end of a shorter version there is nothing to follow
        if (look.lengthMs > 0 && goal.positionMs > look.lengthMs - END_MS) {
            jumpDone = maxOf(jumpDone, goal.jump)
            return if (goal.isRunning && look.doing == Doing.Paused) listOf(Step.Resume) else emptyList()
        }
        errorMs = error

        soughtAt?.let { at ->
            // It is there and ready again
            soughtAt = null
            seekLagMs = (now - at).coerceIn(FIRST_SEEK_LAG_MS / 4, MAX_SEEK_LAG_MS)
            jumpDone = maxOf(jumpDone, soughtFor)
        }
        if (goal.jump > jumpDone) {
            if (abs(look.positionMs - goal.positionMs) > JUMP_TOLERANCE_MS) return seek(goal, goal.positionMs)
            jumpDone = goal.jump
        }

        if (!goal.isRunning) {
            if (look.doing == Doing.Playing) {
                rest(PAUSE_QUIET_MS)
                resumedAt = null
                return normal() + Step.Pause
            }
            return if (error in -BEHIND_MS..WAITED_OUT_MS) normal() else seek(goal, goal.positionMs)
        }

        if (look.doing == Doing.Paused) {
            if (error > WAITED_OUT_MS || error < -BEHIND_MS && goal.startsInMs == 0L) return seek(goal, target + aheadMs())
            if (error > resumeLagMs) return emptyList()
            resumedAt = now
            rest(RESUME_QUIET_MS)
            return listOf(Step.Resume)
        }

        // It plays
        errors += error
        val kept = if (canChangeSpeed) KEPT_ERRORS else KEPT_ERRORS_OF_TV
        while (errors.size > kept) errors.removeFirst()
        if (errors.size < kept) return emptyList()
        val steady = errors.sorted()[errors.size / 2]
        errorMs = steady
        resumedAt?.let {
            // Started late or early by this much, the next time it is told earlier or later
            if (abs(steady) < 1_000) resumeLagMs = (resumeLagMs - steady / 2).coerceIn(0, MAX_RESUME_LAG_MS)
            resumedAt = null
        }
        return when {
            steady < -BEHIND_MS -> seek(goal, target + aheadMs())
            steady > WAITED_OUT_MS -> seek(goal, target + aheadMs())
            steady > AHEAD_MS || !canChangeSpeed && steady > COARSE_MS -> {
                // Stands until the others are there
                rest(PAUSE_QUIET_MS)
                normal() + Step.Pause
            }
            !canChangeSpeed -> if (steady < -COARSE_MS) seek(goal, target + aheadMs()) else emptyList()
            else -> {
                val wanted = speedFor(steady, speed)
                if (wanted == speed) emptyList() else {
                    speed = wanted
                    errors.clear()
                    listOf(Step.Speed(wanted))
                }
            }
        }
    }

    private fun aheadMs() = seekLagMs * 5 / 4 + 250

    companion object {
        /** Closer than this is left alone, it cannot be heard over a call or seen */
        const val CLOSE_MS = 60L
        private const val DONE_MS = 20L
        /** More than this ahead is waited out, not slowed down for */
        const val AHEAD_MS = 1_500L
        /** More than this behind is a jump */
        const val BEHIND_MS = 1_500L
        /** Up to this far ahead someone waits */
        const val WAITED_OUT_MS = 8_000L
        /** Without other speeds, as every correction is seen then */
        private const val COARSE_MS = 1_200L
        private const val JUMP_TOLERANCE_MS = 400L
        private const val MAX_CHANGE = 0.05f
        /** Made up for within about this time */
        private const val CORRECTED_IN_MS = 6_000f
        private const val KEPT_ERRORS = 7
        /** Some seconds, a TV says its place about once in one and not exactly */
        private const val KEPT_ERRORS_OF_TV = 40
        private const val END_MS = 1_000L
        private const val FIRST_SEEK_LAG_MS = 600L
        private const val MAX_SEEK_LAG_MS = 10_000L
        private const val FIRST_RESUME_LAG_MS = 60L
        private const val MAX_RESUME_LAG_MS = 700L
        private const val SEEK_QUIET_MS = 400L
        private const val PAUSE_QUIET_MS = 300L
        private const val RESUME_QUIET_MS = 500L

        /** The speed for someone [errorMs] ahead who plays at [current]. Not changed for every little thing, each change can be heard as a tiny click. */
        fun speedFor(errorMs: Long, current: Float): Float {
            val size = abs(errorMs)
            if (size <= DONE_MS || current == 1f && size < CLOSE_MS) return 1f
            val isWrongWay = current != 1f && (current > 1f) == (errorMs > 0)
            if (isWrongWay && size < CLOSE_MS) return 1f
            val change = (size / CORRECTED_IN_MS).coerceIn(0.01f, MAX_CHANGE)
            val wanted = 1f + if (errorMs > 0) -change else change
            // On its way already
            return if (current != 1f && !isWrongWay && abs(current - 1f) <= change + 0.02f && abs(current - 1f) >= change / 3) current else Math.round(wanted * 100) / 100f
        }
    }
}
