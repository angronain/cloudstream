package com.lagradost.cloudstream4.together

/** Why somebody is not in a room anymore */
enum class Ending { Left, Closed, Removed, Full, OtherVersion }

/**
 * A room as this app is in it, whether it is the host's or somebody else's. It only knows packets and the time, so it
 * is tried with links that lose and delay everything. Safe to call from any thread.
 */
abstract class Room internal constructor(name: String, protected val now: () -> Long) : LinkListener {
    protected val member = RoomMember(cleanNickname(name).ifEmpty { "?" }, now)

    abstract val isHost: Boolean
    abstract val ending: Ending?
    /** If what the room says is of now. The player is left alone while it is not. */
    abstract val isConnected: Boolean

    val state: RoomState? get() = synchronized(this) { member.state }
    val clockErrorMs: Long? get() = synchronized(this) { member.clockErrorMs }

    var shiftMs: Long
        get() = synchronized(this) { member.shiftMs }
        set(value) = synchronized(this) { member.shiftMs = value }

    /** Null while there is nothing to follow */
    fun goal(): Goal? = synchronized(this) { if (isConnected && ending == null) member.goal() else null }

    /** What the player does and the last jump it has done */
    fun show(look: PlayerLook, jumpDone: Long) = synchronized(this) {
        member.look = look
        member.jumpDone = jumpDone
    }

    /** Something this person did, for all. The position is the one of their own player. */
    fun move(kind: MoveKind, positionMs: Long = 0, title: RoomTitle? = null) {
        synchronized(this) { member.move(kind, positionMs, title) }
        tick()
    }

    fun react(index: Int) {
        synchronized(this) { member.react(index) }
        tick()
    }

    /** Asks for the times at which something is said in the host's video, see [RoomState.marks] */
    fun wantMarks() = synchronized(this) { member.wantsMarks = true }

    /** If this person asks the others where they have the title from. Only works if [RoomState.asking] is not null. */
    var asksSource: Boolean
        get() = synchronized(this) { member.asksSource }
        set(value) {
            synchronized(this) { member.asksSource = value }
            tick()
        }

    /** What this person agreed to tell those who ask, for this title only */
    var toldSource: TitleSource?
        get() = synchronized(this) { member.source }
        set(value) {
            synchronized(this) { member.source = value }
            tick()
        }

    /** Sends what is due. Call it about ten times a second. */
    abstract fun tick()

    /** Tells the others, call it before the links are closed */
    abstract fun leave()

    protected companion object {
        /** Everything is said again this often, sooner when something changed */
        const val DIRECT_EVERY_MS = 1_000L
        const val RELAY_EVERY_MS = 2_000L
        /** While the video stands and nobody does anything, the free use of a relay is not endless */
        const val RESTING_EVERY_MS = 5_000L
        /** What was asked for is said again after this long without an answer */
        const val AGAIN_MS = 400L
        const val SILENT_MS = 12_000L
    }
}

/** The room of this app's own. Everybody else talks to it, see [RoomHost] for what it decides. */
class HostRoom private constructor(name: String, secrets: RoomSecrets, private val key: RoomKeyPair, private val opening: Int, now: () -> Long) : Room(name, now) {
    constructor(name: String, secrets: RoomSecrets, now: () -> Long = ::ticksMs) : this(name, secrets, RoomKeyPair(), 0, now)

    /** With the key that is in the invites to this evening. [secrets] are those of its code. */
    constructor(name: String, secrets: RoomSecrets, evening: PlannedEvening, now: () -> Long = ::ticksMs) :
        this(name, secrets, evening.key?.let(RoomKeyPair::restore) ?: RoomKeyPair(), evening.openings, now)

    private class Guest(val channel: RoomChannel, val id: Int, var peer: RoomPeer) {
        var sentAt = Long.MIN_VALUE / 2
        var hasMarks = 0L
    }

    private val host = RoomHost(now, SILENT_MS)
    private val guests = LinkedHashMap<String, Guest>()
    /** Of everybody who was in, so that who comes back after a long silence goes on with the same numbers. From the start again their app would take all of it for old. */
    private val channels = LinkedHashMap<String, RoomChannel>()
    /** Who was sent away, they are told once more if they ask */
    private val removed = LinkedHashMap<String, Pair<RoomChannel, RoomEnd>>()
    /** Each one costs a little work, so nobody can keep this computer busy with them */
    private val newcomers = Allowance(20.0, 2.0, now)
    private var lastSent: Any? = null
    /** Times in tenths of a second at which something is said in the video that is open here */
    var marks: List<Int>? = null
        set(value) = synchronized(this) { field = value?.take(RoomWire.MAX_MARKS) }
    var secrets: RoomSecrets = secrets
        private set
    private var hasNewCode = false

    val print: List<Byte> = key.print.toList()
    internal val relayToken: String get() = key.relayToken()
    override val isHost get() = true
    override var ending: Ending? = null
        private set
    override val isConnected get() = true
    val position: Long get() = synchronized(this) { host.position }

    init {
        host.join(member.name)
        tick()
    }

    /** What to watch, before a player is open here */
    fun choose(title: RoomTitle) = synchronized(this) { host.choose(title) }

    /** Sends someone away. The room has another code from then on, the old one lets nobody in anymore. */
    fun remove(id: Int, next: RoomSecrets) = synchronized(this) {
        if (id == PersonState.HOST_ID) return@synchronized
        val entry = guests.entries.firstOrNull { it.value.id == id } ?: return@synchronized
        guests.remove(entry.key)
        channels.keys.retainAll(guests.keys)
        dismiss(entry.key, entry.value.channel, entry.value.peer, RoomEnd.Removed)
        host.leave(id, removed = true)
        secrets = next
        hasNewCode = true
        send()
    }

    private fun dismiss(name: String, channel: RoomChannel, peer: RoomPeer, end: RoomEnd) {
        removed[name] = channel to end
        while (removed.size > 32) removed.remove(removed.keys.first())
        peer.send(channel.seal(RoomWire.write(RoomState(now(), end = end))))
    }

    override fun opened(peer: RoomPeer) = Unit
    override fun closed(peer: RoomPeer) = Unit

    override fun received(peer: RoomPeer, packet: ByteArray): Boolean = synchronized(this) {
        val public = RoomPacket.memberOf(packet) ?: return false
        if (ending != null) return true
        if (RoomPacket.kindOf(packet) == RoomPacket.HELLO) {
            if (!RoomPacket.isHello(secrets, packet)) return false
            peer.send(RoomPacket.welcome(secrets, key.public, public))
            return true
        }
        val name = RoomCrypto.hex(public)
        removed[name]?.let { (channel, end) ->
            if (channel.open(packet) != null) dismiss(name, channel, peer, end)
            return true
        }
        val known = guests[name]
        val channel = known?.channel ?: channels[name] ?: run {
            if (!newcomers.take()) return true
            RoomChannel.ofHost(secrets, key, public, opening) ?: return false
        }
        // One that came twice is no harm, both ways are used while it is not clear which one works
        val bytes = channel.open(packet) ?: return known != null
        val status = RoomWire.readStatus(bytes) ?: return false
        if (status.isLeaving) {
            if (known != null) {
                guests.remove(name)
                host.leave(known.id)
                send()
            }
            return true
        }
        val guest = known?.takeIf { host.isHere(it.id) } ?: run {
            val id = host.join(status.name)
            if (id == null) {
                dismiss(name, channel, peer, RoomEnd.Full)
                return true
            }
            channels[name] = channel
            while (channels.size > MAX_CHANNELS) channels.remove(channels.keys.first { it !in guests && it != name })
            Guest(channel, id, peer).also { guests[name] = it }
        }
        guest.peer = peer
        host.received(guest.id, status)
        if (status.wantsMarks && guest.hasMarks != host.opened) {
            marks?.let {
                guest.hasMarks = host.opened
                sendTo(guest, it)
            }
        }
        // They wait for an answer to these
        if (status.moves.isNotEmpty()) guest.sentAt = Long.MIN_VALUE / 2
        send()
        true
    }

    private fun sendTo(guest: Guest, marks: List<Int>? = null) {
        guest.sentAt = now()
        guest.peer.send(guest.channel.seal(RoomWire.write(host.stateFor(guest.id).copy(code = if (hasNewCode) secrets.code else null, marks = marks))))
    }

    private fun send() {
        host.received(PersonState.HOST_ID, member.status())
        host.update()
        val own = host.stateFor(PersonState.HOST_ID)
        member.received(own)
        guests.values.removeAll { !host.isHere(it.id) }
        // All that others should know at once
        val shown = listOf(own.title, own.opened, own.isPlaying, own.timeline, own.jump, own.people, own.news, own.allFinished, secrets.code, host.words)
        val isNew = shown != lastSent
        lastSent = shown
        guests.values.forEach { guest ->
            val every = if (guest.peer.isDirect) DIRECT_EVERY_MS else if (own.timeline.isRunning) RELAY_EVERY_MS else RESTING_EVERY_MS
            if (isNew || now() - guest.sentAt >= every) sendTo(guest)
        }
    }

    override fun tick() = synchronized(this) { if (ending == null) send() }

    override fun leave() = synchronized(this) {
        if (ending != null) return@synchronized
        host.close()
        guests.values.forEach { sendTo(it) }
        ending = Ending.Closed
    }

    private companion object {
        /** More than ever come and go in an evening */
        const val MAX_CHANNELS = 64
    }
}

/** The room of somebody else */
class GuestRoom(name: String, secrets: RoomSecrets, private val hostPrint: List<Byte>?, now: () -> Long = ::ticksMs) : Room(name, now) {
    private val key = RoomKeyPair()
    private var channel: RoomChannel? = null
    private var hostKey: ByteArray? = null
    private val peers = LinkedHashSet<RoomPeer>()
    /** The one the host was heard over last, rather at home than over the relay */
    private var best: RoomPeer? = null
    private var directHeardAt = Long.MIN_VALUE / 2
    private var heardAt = Long.MIN_VALUE / 2
    private var sentAt = Long.MIN_VALUE / 2
    private var lastSent: Any? = null
    private var isLeaving = false
    var secrets: RoomSecrets = secrets
        private set
    /** The room has this code now, see [RoomState.code]. To be made into [follow]. */
    val nextCode: String? get() = synchronized(this) { member.state?.code?.takeIf { it != secrets.code } }

    override val isHost get() = false
    override var ending: Ending? = null
        private set
    override val isConnected: Boolean get() = synchronized(this) { now() - heardAt < SILENT_MS }
    /** If it was in at least once */
    val hasJoined: Boolean get() = synchronized(this) { member.state != null }
    val isDirect: Boolean get() = synchronized(this) { best?.isDirect == true }

    fun follow(next: RoomSecrets) = synchronized(this) { secrets = next }

    override fun opened(peer: RoomPeer) = synchronized(this) {
        peers += peer
        sentAt = Long.MIN_VALUE / 2
        sendDue()
    }

    override fun closed(peer: RoomPeer) = synchronized(this) {
        peers -= peer
        if (best === peer) best = null
    }

    override fun received(peer: RoomPeer, packet: ByteArray): Boolean = synchronized(this) {
        if (ending != null) return true
        when (RoomPacket.kindOf(packet)) {
            RoomPacket.WELCOME -> {
                val host = RoomPacket.hostOf(secrets, packet, key.public) ?: return false
                if (RoomPacket.versionOf(packet) != RoomPacket.VERSION) {
                    ending = Ending.OtherVersion
                    return true
                }
                if (hostPrint != null && hostPrint != RoomKeyPair.printOf(host).toList()) return false
                // Only the first one, whoever says to be the host later is none
                if (channel == null) {
                    channel = RoomChannel.ofGuest(secrets, key, host) ?: return false
                    hostKey = host
                    sentAt = Long.MIN_VALUE / 2
                    sendDue()
                }
                return hostKey.contentEquals(host)
            }
            RoomPacket.SEALED -> {
                val channel = channel ?: return true
                if (RoomPacket.memberOf(packet)?.contentEquals(key.public) != true) return false
                val state = RoomWire.readState(channel.open(packet) ?: return true) ?: return false
                heardAt = now()
                if (peer.isDirect) directHeardAt = now()
                if (peer.isDirect || best == null || now() - directHeardAt > SWITCH_MS) best = peer
                state.end?.let {
                    ending = when (it) {
                        RoomEnd.Closed -> Ending.Closed
                        RoomEnd.Removed -> Ending.Removed
                        RoomEnd.Full -> Ending.Full
                    }
                    return true
                }
                member.received(state)
                return true
            }
            else -> return false
        }
    }

    private fun sendDue() {
        val now = now()
        val channel = channel
        if (channel == null) {
            if (now - sentAt < HELLO_EVERY_MS) return
            sentAt = now
            val hello = RoomPacket.hello(secrets, key.public)
            peers.toList().forEach { it.send(hello) }
            return
        }
        member.isLeaving = isLeaving
        val status = member.status()
        val shown = listOf(status.doing, status.jump, status.moves, status.reaction, status.wantsMarks, status.isLeaving, status.name, status.word)
        val every = when {
            status.moves.isNotEmpty() -> AGAIN_MS
            best?.isDirect == true -> DIRECT_EVERY_MS
            member.state?.timeline?.isRunning == true -> RELAY_EVERY_MS
            else -> RESTING_EVERY_MS
        }
        if (shown == lastSent && now - sentAt < every) return
        lastSent = shown
        sentAt = now
        val packet = channel.seal(RoomWire.write(status))
        val best = best?.takeIf { now - heardAt < SWITCH_MS + every }
        // All ways while it is not clear which one works
        if (best != null) best.send(packet) else peers.toList().forEach { it.send(packet) }
    }

    override fun tick() = synchronized(this) { if (ending == null) sendDue() }

    override fun leave() = synchronized(this) {
        if (ending != null) return@synchronized
        isLeaving = true
        sentAt = Long.MIN_VALUE / 2
        sendDue()
        ending = Ending.Left
    }

    private companion object {
        const val HELLO_EVERY_MS = 1_000L
        const val SWITCH_MS = 4_000L
    }
}
