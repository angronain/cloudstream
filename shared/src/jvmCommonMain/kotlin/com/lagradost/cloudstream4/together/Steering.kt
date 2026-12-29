package com.lagradost.cloudstream4.together

import kotlin.math.abs

/**
 * Between a room and the player of this app, the same on a computer, a phone and a TV. The player is behind
 * [SteeredPlayer]. Whatever a person does with it, on the screen, with keys, a remote or a phone, goes through [asked].
 * Everything here is called on the thread of the player.
 */
class Steering(private val room: Room, private val player: SteeredPlayer, private val now: () -> Long = ::ticksMs) {
    private val follower = Follower(now)
    private val outside = OutsideHand(now)

    /** The title that is open in the player. Another one than the room's is left alone. */
    var title: RoomTitle? = null
        set(value) {
            if (value == field) return
            field = value
            start()
            outside.reset()
        }

    /** If the player follows the room now */
    val isFollowing: Boolean get() = isSame(room.state) && room.isConnected && room.ending == null
    val errorMs: Long? get() = follower.errorMs

    private fun isSame(state: RoomState?) = state?.title?.let { title?.isSameEpisode(it) } == true

    /** Moves the player to where the room is. Call it about ten times a second. */
    fun tick() {
        val state = room.state
        if (!isSame(state)) {
            room.show(PlayerLook(Doing.Away), follower.jumpDone)
            return
        }
        val look = player.look()
        // A TV has a remote of its own, which this app only sees the result of
        if (!player.hasOtherRemote) outside.reset()
        else if (isFollowing) outside.read(look)?.let { (play, seek) ->
            if (play != null) room.move(if (play) MoveKind.Play else MoveKind.Pause, look.positionMs)
            if (seek != null) room.move(MoveKind.Seek, seek)
        }
        room.show(look, follower.jumpDone)
        // Not put right before it is clear if someone did it
        if (outside.isUnsure) return
        val goal = room.goal() ?: return
        follower.next(goal, look, player.canChangeSpeed).forEach { step ->
            when (step) {
                Step.Pause -> {
                    outside.told(play = false)
                    player.pause()
                }
                Step.Resume -> {
                    outside.told(play = true)
                    player.resume()
                }
                is Step.SeekTo -> {
                    outside.told(seekMs = step.ms)
                    player.seekTo(step.ms)
                }
                is Step.Speed -> player.playAt(step.speed)
            }
        }
        room.show(player.look(), follower.jumpDone)
    }

    /**
     * What a person wants: to play or not, or another place. False when the room has no say in it, the player then does
     * as always. A pause and a jump happen here at once, going on waits a moment for the word of the room, so that all do.
     */
    fun asked(play: Boolean?, seekMs: Long?): Boolean {
        if (!isFollowing) return false
        if (seekMs != null) {
            outside.told(play = false, seekMs = seekMs)
            player.pause()
            player.seekTo(seekMs)
            start()
            room.move(MoveKind.Seek, seekMs)
        }
        if (play == false) {
            outside.told(play = false)
            player.pause()
            start()
            room.move(MoveKind.Pause, player.look().positionMs)
        }
        if (play == true) room.move(MoveKind.Play, player.look().positionMs)
        return true
    }

    private fun start() {
        if (follower.speed != 1f) player.playAt(1f)
        follower.reset()
    }

    /** The room is left, or the player closes */
    fun release() {
        start()
        room.show(PlayerLook(Doing.Away), follower.jumpDone)
    }
}

/**
 * Tells what someone did with the remote of a TV from what the player did on its own account. The TV answers late and
 * says where it is now and then, so what was told to it a moment ago does not count, and only what lasts does.
 */
internal class OutsideHand(private val now: () -> Long) {
    data class Done(val play: Boolean?, val seekMs: Long?)

    private var expected: Boolean? = null
    private var toldAt = Long.MIN_VALUE / 2
    private var last: PlayerLook? = null
    private var lastAt = 0L
    private var otherSince: Long? = null

    val isUnsure: Boolean get() = otherSince != null

    fun reset() {
        expected = null
        last = null
        otherSince = null
    }

    fun told(play: Boolean? = null, seekMs: Long? = null) {
        if (play != null) expected = play
        toldAt = now()
        otherSince = null
        if (seekMs != null) last = null
    }

    fun read(look: PlayerLook): Done? {
        val now = now()
        val isPlaying = when (look.doing) {
            Doing.Playing -> true
            Doing.Paused -> false
            // It loads, ends or was taken away, which is nobody's wish
            else -> {
                last = null
                otherSince = null
                return null
            }
        }
        val before = last
        val passed = now - lastAt
        last = look
        lastAt = now
        if (now - toldAt < ANSWERS_WITHIN_MS) return null
        val wanted = expected ?: isPlaying.also { expected = it }
        if (isPlaying != wanted) {
            val since = otherSince ?: now.also { otherSince = it }
            if (now - since < LASTS_MS) return null
            otherSince = null
            expected = isPlaying
            toldAt = now
            return Done(isPlaying, null)
        }
        otherSince = null
        if (before == null) return null
        val moved = look.positionMs - before.positionMs - if (isPlaying) passed else 0
        if (abs(moved) < A_JUMP_MS) return null
        toldAt = now
        return Done(null, look.positionMs)
    }

    private companion object {
        const val ANSWERS_WITHIN_MS = 4_000L
        const val LASTS_MS = 300L
        /** The remotes of TVs jump by ten seconds, and what they say of their place is off by up to one or two */
        const val A_JUMP_MS = 4_000L
    }
}
