package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream3.ui.player.PlayerCompany
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.Room
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.Steering

/** What a [PlayerTie] has to know of the screen that a player is in */
interface PlayerScreen {
    /** The episodes that can be opened here, just this one for a movie. Empty for what others cannot have, like a channel. */
    val playlist: List<RoomTitle>
    /** Which of [playlist] is open */
    val index: Int
    /** Where this person was in it */
    val resumeMs: Long
    fun open(index: Int)
    fun openNext()
}

/** Which episode of a playlist the room watches, null for none of them */
internal fun placeOf(title: RoomTitle, playlist: List<RoomTitle>): Int? = playlist.indexOfFirst { it.isSameEpisode(title) }.takeIf { it >= 0 }

/**
 * Ties one player to a room for as long as both are there: the room moves the [engine], and what a person does with it
 * is for all. An episode that is opened here is opened by everybody, and one that they open is opened here. All of it on
 * the thread of the player.
 */
class PlayerTie(
    private val room: Room,
    private val engine: PlayerEngine,
    private val screen: PlayerScreen,
    /** The room's title once it is clear that this profile may see it, null before */
    private val allowedTitle: () -> RoomTitle?,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
) : PlayerCompany {
    private val player = EnginePlayer(engine, now)
    private val steering = Steering(room, player, now)
    private var title: RoomTitle? = null
    /** Something was opened here in this room already, so what comes next is somebody's choice */
    private var hasOpened = false
    private var theirs: RoomTitle? = null
    private var isWaitingAtEnd = false
    /** The video in which there are no jumps, so this player cannot follow */
    private var fixedLoad: Int? = null
    private var isReleased = false

    override var isFollowing = false
        private set

    /** Call it about ten times a second */
    fun tick() {
        if (isReleased) return
        update()
        steering.tick()
        if (!isWaitingAtEnd) return
        if (engine.stage != EngineStage.Ended) isWaitingAtEnd = false
        else if (!isFollowing || room.state?.allFinished == true) {
            isWaitingAtEnd = false
            screen.openNext()
        }
    }

    /** [canOpen] is false while a video is being loaded, which is no time to open another one */
    private fun update(canOpen: Boolean = true) {
        val playlist = screen.playlist
        val index = screen.index
        // Some videos tell only once they are loaded that nobody can go to another place in them
        if (engine.stage == EngineStage.Ready && !engine.canSeek) fixedLoad = engine.load
        val own = playlist.getOrNull(index)?.takeIf { engine.load != fixedLoad }
        steering.title = own

        // What the room watches has changed, or this player just opened. It goes there if it has it.
        val next = allowedTitle()
        if (next != theirs) {
            val place = if (next != null && (hasOpened || !room.isHost)) placeOf(next, playlist)?.takeIf { it != index } else null
            if (place == null || canOpen) theirs = next
            if (place != null) {
                if (canOpen) screen.open(place)
                // What is open until then was not chosen by this person
                return follow()
            }
        }

        // Something else was opened here: the host always chooses for all, the others with the next episode of what they
        // watch together. Not before the room has said what that is.
        if (own != title && (own == null || room.state != null)) {
            title = own
            isWaitingAtEnd = false
            // Another video is not the one that was paused
            player.isHeld = false
            if (own != null) opened(own)
        }
        follow()
    }

    private fun follow() {
        val follows = steering.isFollowing
        // Everybody watches at the same speed, the person's own comes back after it
        if (follows && !isFollowing) engine.playAt(1f) else if (!follows && isFollowing) engine.playAt(null)
        isFollowing = follows
    }

    private fun opened(own: RoomTitle) {
        val current = room.state?.title
        val isNext = hasOpened && current?.isSameTitle(own) == true
        if (current?.isSameEpisode(own) != true && (room.isHost || current == null || isNext)) {
            // One that is there already goes on from where it is
            val at = if (engine.stage == EngineStage.None) screen.resumeMs else engine.positionMs.coerceAtLeast(0)
            // Opening means playing, but a room that is opened from a video that stands does not start it
            val stands = !hasOpened && player.look().doing == Doing.Paused
            room.move(MoveKind.Open, at, own)
            if (stands) room.move(MoveKind.Pause, at)
        }
        hasOpened = true
    }

    /** Makes the video that is open here the one of the room */
    fun offer() {
        title?.let { room.move(MoveKind.Open, engine.positionMs.coerceAtLeast(0), it) }
    }

    /** Where a video opens, null for where this person was */
    fun startMs(): Long? {
        if (isReleased) return null
        update(canOpen = false)
        return if (isFollowing) room.goal()?.let { it.positionMs - it.startsInMs }?.coerceAtLeast(0) else null
    }

    override fun asked(play: Boolean?, seekMs: Long?): Boolean {
        if (isReleased || !steering.isFollowing) return false
        if (play == true) {
            // From the notification, while the app is not on the screen: they want to hear it
            player.isAway = false
            // The player was stopped, playing makes it load again
            if (engine.stage == EngineStage.None) engine.play()
            if (player.isHeld) {
                player.isHeld = false
                // The others wait for this, or are ahead, and nobody had paused
                if (room.state?.isPlaying == true) return true
            }
        } else if (play == false) player.isHeld = false
        // Past the end would be somewhere in a longer version of somebody else
        val length = engine.lengthMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        return steering.asked(play, seekMs?.coerceIn(0, length))
    }

    override fun waitsAtStart(): Boolean {
        if (isReleased) return false
        update(canOpen = false)
        return isFollowing
    }

    override fun waitsAtEnd(): Boolean {
        if (isReleased || !isFollowing || room.state?.allFinished == true) return false
        isWaitingAtEnd = true
        return true
    }

    override fun held() {
        if (!isReleased && isFollowing) player.isHeld = true
    }

    override fun left() {
        if (isReleased || player.isAway) return
        // The others go on. With nobody there the room would run on alone to the end of the video.
        val state = room.state
        val isAlone = state?.people.orEmpty().none { it.id != state?.ownId && !it.isSilent && it.doing != Doing.Away }
        if (isAlone && state?.isPlaying == true) asked(play = false, seekMs = null)
        player.isAway = true
        steering.tick()
    }

    override fun returned() {
        player.isAway = false
    }

    /**
     * The times at which something is said here and in the host's video, for [com.lagradost.cloudstream4.together.ShiftFinder].
     * [startsMs] are of the subtitles that are shown. Null for the host, whose times are given to the room.
     */
    fun marks(startsMs: List<Long>): Pair<List<Int>, List<Int>>? {
        if (!isFollowing || startsMs.isEmpty()) return null
        val marks = startsMs.map { (it / 100).toInt().coerceAtLeast(0) }.sorted()
        if (room is HostRoom) {
            if (room.marks != marks) room.marks = marks
            return null
        }
        room.wantMarks()
        return marks to (room.state?.marks ?: return null)
    }

    /** The room is left or the player closes. The player is as if there had never been one. */
    fun release() {
        if (isReleased) return
        isReleased = true
        steering.release()
        engine.playAt(null)
        isFollowing = false
    }
}
