package com.lagradost.cloudstream4.together

import kotlin.math.abs

/** What the player of this computer does right now */
data class PlayerLook(
    val doing: Doing,
    val positionMs: Long = 0,
    val lengthMs: Long = 0,
)

/** Where the player of this computer should be: at [positionMs] now, and going on if [isRunning]. Before the start it stands [startsInMs] ahead of it. */
data class Goal(val positionMs: Long, val isRunning: Boolean, val startsInMs: Long = 0, val jump: Long = 0)

/**
 * One person's side of a room, the host has one too. It turns what they do into moves for all, keeps sending those until
 * the host has them, and knows where the video should be at any moment.
 */
class RoomMember(var name: String, private val now: () -> Long) {
    val clock = RoomClock(now)
    var state: RoomState? = null
        private set
    /** This person's own version of the film is this much later than the one of the room */
    var shiftMs = 0L
        set(value) {
            field = value.coerceIn(-MAX_SHIFT, MAX_SHIFT)
        }
    var look = PlayerLook(Doing.Away)
    var isLeaving = false
    var wantsMarks = false
    /** Nobody here has the title, so the others are asked where they have it from */
    var asksSource = false
    /** What this person agreed to tell of it. Forgotten with the title, like the question. */
    var source: TitleSource? = null
    /** The last jump the player has done, see [MemberStatus.jump] */
    var jumpDone = 0L

    private val moves = ArrayDeque<Move>()
    private var lastMove = 0L
    private var movedAt = 0L
    private var delayMs = 0L
    private var reaction: Reaction? = null

    private val roomTime: Long? get() = clock.limits?.let { now() + it.middle }

    fun received(next: RoomState) {
        val arrival = now()
        if (next.echoSentAt != 0L) clock.learnFromAnswer(next.echoSentAt, next.echoArrivedAt, next.sentAt, arrival)
        roomTime?.let { delayMs = (it - next.sentAt).coerceIn(0, MAX_DELAY) }
        while (moves.isNotEmpty() && moves.first().number <= next.acknowledged) moves.removeFirst()
        if (next.opened != state?.opened) {
            asksSource = false
            source = null
        }
        // The marks only come once
        state = if (next.marks == null) next.copy(marks = state?.marks?.takeIf { state?.opened == next.opened }) else next
    }

    fun move(kind: MoveKind, positionMs: Long = 0, title: RoomTitle? = null) {
        // Only the last place somebody jumps to matters
        if (kind == MoveKind.Seek && moves.lastOrNull()?.kind == MoveKind.Seek) moves.removeLast()
        moves += Move(++lastMove, kind, (positionMs - shiftMs).coerceIn(0, MAX_POSITION), title)
        while (moves.size > MAX_WAITING) moves.removeFirst()
        movedAt = now()
    }

    val hasMoves: Boolean get() = moves.isNotEmpty()

    fun react(index: Int) {
        reaction = Reaction((reaction?.number ?: 0) + 1, index)
    }

    fun status() = MemberStatus(
        name, now(), look.doing, (look.positionMs - shiftMs).coerceAtLeast(0), look.lengthMs, jumpDone, delayMs, moves.toList(), reaction, wantsMarks && state?.marks == null, isLeaving,
        if (asksSource || source != null) SourceWord(state?.opened ?: 0, asksSource, source) else null,
    )

    /** Null as long as there is nothing to follow, or this person just did something the host has not answered yet */
    fun goal(): Goal? {
        val state = state ?: return null
        val time = roomTime ?: return null
        if (state.title == null || state.end != null) return null
        if (moves.isNotEmpty() && now() - movedAt < ANSWER_MS) return null
        val line = state.timeline
        return Goal((line.positionAt(time) + shiftMs).coerceAtLeast(0), line.isRunning, if (line.isRunning) (line.at - time).coerceAtLeast(0) else 0, state.jump)
    }

    /** The most this computer can be wrong about the time of the room */
    val clockErrorMs: Long? get() = clock.limits?.error

    companion object {
        const val MAX_SHIFT = 30 * 60_000L
        private const val MAX_WAITING = 8
        private const val MAX_DELAY = 30_000L
        /** Then the host's word counts again, whatever became of the move */
        private const val ANSWER_MS = 8_000L

        /** If the lengths of two versions tell that they are not the same cut. Credits can be a little longer or shorter. */
        fun isOtherCut(ownMs: Long, theirsMs: Long): Boolean = ownMs > 0 && theirsMs > 0 && abs(ownMs - theirsMs) > OTHER_CUT_MS

        /** Films run at 24 pictures a second, and at 25 on European television and DVDs, where they are 4% shorter */
        fun isOtherSpeed(ownMs: Long, theirsMs: Long): Boolean {
            if (minOf(ownMs, theirsMs) < 20 * 60_000L) return false
            val ratio = maxOf(ownMs, theirsMs).toDouble() / minOf(ownMs, theirsMs)
            return ratio in 1.038..1.047
        }

        private const val OTHER_CUT_MS = 4_000L
    }
}
