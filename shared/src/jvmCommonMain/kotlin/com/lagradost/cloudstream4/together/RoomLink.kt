package com.lagradost.cloudstream4.together

/** The way to the app at the other end of a link. What it carries is sealed already. */
interface RoomPeer {
    /** Gets lost without a word if the way is broken, everything that matters is said again */
    fun send(packet: ByteArray)

    /** For someone who does not belong here */
    fun close()

    /** Over the home network, which is quicker than the relay */
    val isDirect: Boolean
}

/** Why a link does not work right now. It keeps trying by itself unless that makes no sense. */
enum class LinkTrouble {
    /** No internet, or the relay is down */
    Unreachable,
    /** The relay has no such room, or the host is not there */
    NoRoom,
    /** The relay does not take the key of this app, so it opens no room */
    WrongKey,
    Full,
    /** The relay is of another version */
    OtherVersion,
    /** The relay was used so much today that Cloudflare stops it until tomorrow */
    OverQuota,
}

/** One of the ways between the apps of a room: [HomeHost] and [HomeGuest] at home, [RelayLink] everywhere else */
interface RoomLink {
    /** Null while it works */
    val trouble: LinkTrouble?
    fun close()

    /** The computer slept or changed its network, so do not wait with the next try */
    fun hurry() {}
}

/** Hears what happens on a link, from any thread */
interface LinkListener {
    fun opened(peer: RoomPeer)

    /** False for what nobody in the room sends, whoever does that for long is not listened to */
    fun received(peer: RoomPeer, packet: ByteArray): Boolean
    fun closed(peer: RoomPeer)
}

/** How many may come at once, and how many after that. Not safe for several threads. */
internal class Allowance(private val atOnce: Double, private val perSecond: Double, private val now: () -> Long) {
    private var left = atOnce
    private var at = now()

    fun take(): Boolean {
        val time = now()
        left = (left + (time - at) / 1000.0 * perSecond).coerceAtMost(atOnce)
        at = time
        if (left < 1) return false
        left -= 1
        return true
    }
}

/** Counts up from when the app started. Never the time of day, that jumps when it is set. */
internal fun ticksMs(): Long = System.nanoTime() / 1_000_000
