package com.lagradost.cloudstream4.together

/**
 * What decides in a room. It runs on the host's computer, everybody else only asks: one place puts the moves of all in
 * an order, so nobody can end up with something else than the others. Nothing in here waits or knows about networks.
 */
class RoomHost(private val now: () -> Long, /** Nobody is waited for after this long without a word from them */ private val silentMs: Long = 8_000) {
    private class Person(val id: Int, var name: String, val joinedAt: Long) {
        var status: MemberStatus? = null
        var heardAt = 0L
        var acknowledged = 0L
        /** Not waited for: they only just came, or the others went on without them. Until they are where the others are. */
        var isCatchingUp = true
        /** Since when they are not ready, for how long is what counts */
        var notReadySince: Long? = null
        /** How many moves they may make now, a few at once and then one after another */
        var allowance = MOVES_AT_ONCE
        var allowanceAt = joinedAt
    }

    private val people = LinkedHashMap<Int, Person>()
    private var lastId = PersonState.HOST_ID - 1
    private val news = ArrayDeque<News>()
    private var lastNews = 0L

    private var title: RoomTitle? = null
    /** Goes up with each title */
    var opened = 0L
        private set
    private var isPlaying = false
    private var timeline = Timeline()
    private var jump = 0L
    /** Someone is waited for, so the timeline stands although everybody wants to watch */
    private var isHeld = false
    private var lastSeekAt = Long.MIN_VALUE / 2
    var isClosed = false
        private set

    val size: Int get() = people.size
    /** What people say of where the title is, as far as it is about this one */
    val words: Map<Int, SourceWord> get() = people.values.mapNotNull { person -> person.status?.word?.takeIf { it.opened == opened }?.let { person.id to it } }.toMap()
    val position: Long get() = timeline.positionAt(now())

    private fun tell(kind: NewsKind, person: Person, positionMs: Long = 0) {
        news += News(++lastNews, kind, person.name, positionMs)
        while (news.size > KEPT_NEWS) news.removeFirst()
    }

    /** Null when the room is full */
    fun join(name: String): Int? {
        if (people.size >= MAX_PEOPLE) return null
        val person = Person(++lastId, unique(cleanNickname(name)), now())
        // The room is theirs
        if (person.id == PersonState.HOST_ID) person.isCatchingUp = false
        person.heardAt = now()
        people[person.id] = person
        if (person.id != PersonState.HOST_ID) tell(NewsKind.Joined, person)
        return person.id
    }

    /** Nobody can pass for someone who is here already */
    private fun unique(name: String): String {
        val plain = name.ifEmpty { "?" }
        return generateSequence(1) { it + 1 }.map { if (it == 1) plain else "$plain ($it)" }.first { wanted -> people.values.none { it.name.equals(wanted, ignoreCase = true) } }
    }

    fun leave(id: Int, removed: Boolean = false) {
        val person = people.remove(id) ?: return
        tell(if (removed) NewsKind.Removed else NewsKind.Left, person)
        update()
    }

    fun isHere(id: Int) = id in people

    /** The room is over for everyone */
    fun close() {
        isClosed = true
    }

    fun received(id: Int, status: MemberStatus) {
        val person = people[id] ?: return
        person.status = status
        person.heardAt = now()
        for (move in status.moves.sortedBy { it.number }) {
            if (move.number <= person.acknowledged) continue
            // It is sent again until it is acknowledged, so it only comes later
            if (!mayMove(person)) break
            person.acknowledged = move.number
            apply(person, move)
        }
        update()
    }

    private fun mayMove(person: Person): Boolean {
        val now = now()
        person.allowance = (person.allowance + (now - person.allowanceAt) / MOVE_EVERY_MS.toDouble()).coerceAtMost(MOVES_AT_ONCE)
        person.allowanceAt = now
        if (person.allowance < 1) return false
        person.allowance -= 1
        return true
    }

    private fun apply(person: Person, move: Move) {
        when (move.kind) {
            MoveKind.Pause -> {
                if (!isPlaying) return
                isPlaying = false
                // Where they saw it stop. Not somewhere else, a pause is no jump.
                stopAt(move.positionMs.takeIf { kotlin.math.abs(it - position) < NEARBY_MS } ?: position)
                tell(NewsKind.Paused, person, timeline.positionMs)
            }
            MoveKind.Play -> {
                if (isPlaying || title == null) return
                isPlaying = true
                run()
                tell(NewsKind.Played, person, timeline.positionMs)
            }
            MoveKind.Seek -> {
                if (title == null) return
                // Two who skip the same intro at the same time
                if (now() - lastSeekAt < SAME_SEEK_MS && kotlin.math.abs(move.positionMs - position) < SAME_SEEK_MS) return
                lastSeekAt = now()
                jumpTo(move.positionMs)
                tell(NewsKind.Sought, person, move.positionMs)
            }
            MoveKind.Open -> {
                val next = move.title ?: return
                if (title?.isSameEpisode(next) == true) return
                title = next
                opened++
                isPlaying = true
                jumpTo(move.positionMs)
                tell(NewsKind.Opened, person)
            }
            MoveKind.GoOn -> {
                val late = people.values.filter(::isWaitedFor)
                if (late.isEmpty()) return
                late.forEach { it.isCatchingUp = true }
                tell(NewsKind.WentOn, person)
            }
        }
    }

    /** What the room will watch, before anybody opened it */
    fun choose(title: RoomTitle) {
        if (this.title == null) this.title = title
    }

    private fun stopAt(positionMs: Long) {
        timeline = Timeline(positionMs, now(), isRunning = false)
        isHeld = false
    }

    private fun jumpTo(positionMs: Long) {
        jump++
        isHeld = isPlaying
        timeline = Timeline(positionMs, now(), isRunning = false)
    }

    /** From where it stands, a moment from now so that everybody knows in time */
    private fun run() {
        isHeld = false
        timeline = Timeline(position, now() + leadMs(), isRunning = true)
    }

    private fun leadMs(): Long = people.values.filter { !isSilent(it) }.maxOfOrNull { it.status?.delayMs ?: 0 }.let { slowest ->
        ((slowest ?: 0) * 3 / 2 + 100).coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
    }

    private fun isSilent(person: Person) = now() - person.heardAt > silentMs

    private fun isReady(person: Person): Boolean {
        val status = person.status ?: return false
        return status.jump >= jump && status.doing != Doing.Loading && status.doing != Doing.Buffering
    }

    private fun isWaitedFor(person: Person): Boolean {
        val doing = person.status?.doing ?: return false
        if (person.isCatchingUp || isSilent(person) || doing == Doing.Away || doing == Doing.Finished || isReady(person)) return false
        // They jumped ahead to catch up, the room only has to come there
        if (timeline.isRunning && (person.status?.positionMs ?: 0) > position + 100) return false
        // A hiccup that is over before the others would have stopped is not worth stopping for
        return !timeline.isRunning || now() - (person.notReadySince ?: now()) >= HICCUP_MS
    }

    /** Looks who is ready. Call it about ten times a second. True when something changed that the others should know at once. */
    fun update(): Boolean {
        val now = now()
        val before = timeline to people.values.map(::isWaitedFor)
        people.values.toList().forEach { person ->
            if (person.id != PersonState.HOST_ID && now - person.heardAt > silentMs * GONE_AFTER) {
                people.remove(person.id)
                tell(NewsKind.Left, person)
                return@forEach
            }
            val ready = isReady(person)
            person.notReadySince = if (ready) null else person.notReadySince ?: now
            val status = person.status ?: return@forEach
            if (person.isCatchingUp && ready && status.doing != Doing.Away && kotlin.math.abs(status.positionMs - position) < CAUGHT_UP_MS) person.isCatchingUp = false
        }
        val late = people.values.filter(::isWaitedFor)
        if (isPlaying && late.isNotEmpty() && !isHeld) {
            // Back to where they are stuck. The others are a little ahead and wait there until it comes to them.
            val stuckAt = late.mapNotNull { it.status?.positionMs }.filter { position - it in 0..NEARBY_MS }.minOrNull() ?: position
            stopAt(stuckAt)
            isHeld = true
        } else if (isPlaying && late.isEmpty() && isHeld) run()
        return before != (timeline to people.values.map(::isWaitedFor))
    }

    /** Everybody who still has a video to end has reached it */
    private val allFinished: Boolean
        get() = people.values.filter { !isSilent(it) && it.status != null && it.status?.doing != Doing.Away && !it.isCatchingUp }
            .let { all -> all.isNotEmpty() && all.all { it.status?.doing == Doing.Finished } }

    fun stateFor(id: Int): RoomState {
        val person = people[id]
        val words = words
        return RoomState(
            now(), person?.status?.sentAt ?: 0, person?.heardAt ?: 0, id, person?.acknowledged ?: 0, title, opened, isPlaying, timeline, jump,
            people.values.map {
                PersonState(it.id, it.name, it.status?.doing ?: Doing.Away, it.status?.lengthMs ?: 0, isPlaying && isWaitedFor(it), isSilent(it), it.status?.reaction)
            },
            news.toList(), allFinished, if (isClosed) RoomEnd.Closed else null,
            asking = words.filterValues { it.asks }.keys.toList(),
            sources = if (words[id]?.asks == true) words.mapNotNull { (other, word) -> word.source?.takeIf { other != id }?.let { ToldSource(other, it) } } else emptyList(),
        )
    }

    companion object {
        const val MAX_PEOPLE = 8
        private const val KEPT_NEWS = 5
        private const val MOVES_AT_ONCE = 10.0
        private const val MOVE_EVERY_MS = 500L
        private const val HICCUP_MS = 500L
        private const val NEARBY_MS = 10_000L
        private const val SAME_SEEK_MS = 2_000L
        private const val CAUGHT_UP_MS = 2_000L
        private const val MIN_LEAD_MS = 300L
        private const val MAX_LEAD_MS = 5_000L
        /** Times as long without a word as until nobody waits */
        private const val GONE_AFTER = 8
    }
}
