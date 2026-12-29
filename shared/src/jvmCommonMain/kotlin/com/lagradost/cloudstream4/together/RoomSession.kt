package com.lagradost.cloudstream4.together

import okhttp3.OkHttpClient
import kotlin.concurrent.thread

/**
 * A room with all its links and the thread that keeps it going, everything an app needs besides a [Steering] for its
 * player and something to look at. Used the same by the desktop app and by phones and TVs.
 */
class RoomSession private constructor(
    val room: Room,
    private val client: OkHttpClient,
    /** Null without one, the room is only for the home network then */
    private val relay: RelayAddress?,
    private val onlyHere: Boolean,
) {
    private var relayLink: RelayLink? = null
    /** Of the code before, until everybody has changed to the new one */
    private var oldRelayLink: RelayLink? = null
    private var oldUntil = 0L
    private var homeHost: HomeHost? = null
    private var homeGuest: HomeGuest? = null
    @Volatile
    private var isClosed = false

    val hasRelay: Boolean get() = relay != null
    /** What to say about the relay. The home network is quiet about itself, it is only quicker if it works. */
    val relayTrouble: LinkTrouble? get() = synchronized(this) { relayLink?.takeIf { it.hasTried }?.trouble }

    /** To send to the others, null for a guest */
    val invite: Invite?
        get() = (room as? HostRoom)?.let { Invite(it.secrets.code, it.print, relay?.url, synchronized(this) { homeHost?.places }.orEmpty()) }

    private fun start() {
        thread(name = "Room", isDaemon = true) { run() }
    }

    private fun run() {
        var ticks = ticksMs()
        var time = System.currentTimeMillis()
        while (!isClosed && room.ending == null) {
            room.tick()
            (room as? GuestRoom)?.nextCode?.let { follow(room, it) }
            synchronized(this) {
                if (oldRelayLink != null && ticksMs() > oldUntil) {
                    oldRelayLink?.close(endRoom = room.isHost)
                    oldRelayLink = null
                }
            }
            try {
                Thread.sleep(TICK_MS)
            } catch (_: InterruptedException) {
                break
            }
            // Slept, or was set aside for long: the connections look alive but are not
            val nextTicks = ticksMs()
            val nextTime = System.currentTimeMillis()
            if (nextTicks - ticks > ASLEEP_MS || nextTime - time > ASLEEP_MS) links().forEach { it.hurry() }
            ticks = nextTicks
            time = nextTime
        }
        // What was said last gets a moment to leave
        if (!isClosed) close()
    }

    private fun links(): List<RoomLink> = synchronized(this) { listOfNotNull(relayLink, homeHost, homeGuest) }

    /** Someone was removed and the room has another code. This app is told by the host, on the channel only it can read. */
    private fun follow(room: GuestRoom, code: String) {
        val next = RoomSecrets(code)
        room.follow(next)
        synchronized(this) {
            if (isClosed) return
            homeGuest?.secrets = next
            if (relay == null) return
            replaceRelay(RelayLink.guest(client, relay.url, next, room))
        }
    }

    private fun replaceRelay(next: RelayLink) {
        oldRelayLink?.close(endRoom = room.isHost)
        oldRelayLink = relayLink
        relayLink = next
        oldUntil = ticksMs() + CHANGE_MS
    }

    /** Takes a moment, not for the thread of the screen */
    fun remove(id: Int) {
        val host = room as? HostRoom ?: return
        val next = RoomSecrets(RoomCode.create())
        host.remove(id, next)
        synchronized(this) {
            if (isClosed) return
            homeHost?.secrets = next
            if (relay != null) replaceRelay(RelayLink.host(client, relay, next, host))
        }
    }

    /** The network changed, or the app is in front again */
    fun hurry() = links().forEach { it.hurry() }

    /** Leaves the room, the host's is over for everybody */
    fun close() {
        synchronized(this) {
            if (isClosed) return
            isClosed = true
        }
        room.leave()
        // On its way over the home network
        thread(name = "Room, leaving", isDaemon = true) {
            Thread.sleep(300)
            synchronized(this) {
                relayLink?.close(endRoom = room.isHost)
                oldRelayLink?.close(endRoom = room.isHost)
                homeHost?.close()
                homeGuest?.close()
            }
        }
    }

    companion object {
        private const val TICK_MS = 100L
        private const val ASLEEP_MS = 5_000L
        private const val CHANGE_MS = 30_000L

        /** Opens a room, the one of [evening] if it was planned. Takes a moment, not for the thread of the screen. [searchPort] and [onlyHere] are for tests on one computer. */
        fun host(name: String, client: OkHttpClient, relay: RelayAddress?, onlyHere: Boolean = false, searchPort: Int? = null, evening: PlannedEvening? = null): RoomSession {
            val secrets = RoomSecrets(evening?.invite?.code ?: RoomCode.create())
            val room = if (evening == null) HostRoom(name, secrets) else HostRoom(name, secrets, evening)
            return RoomSession(room, client, relay, onlyHere).apply {
                homeHost = if (searchPort == null) HomeHost(secrets, room, onlyHere) else HomeHost(secrets, room, onlyHere, searchPort)
                relayLink = relay?.let { if (evening == null) RelayLink.host(client, it, secrets, room) else RelayLink.host(client, it, secrets, room, room.relayToken) }
                start()
            }
        }

        fun join(name: String, client: OkHttpClient, invite: Invite, onlyHere: Boolean = false, searchPort: Int? = null): RoomSession {
            val secrets = RoomSecrets(invite.code)
            val room = GuestRoom(name, secrets, invite.hostPrint)
            return RoomSession(room, client, invite.relay?.let { RelayAddress(it) }, onlyHere).apply {
                homeGuest = if (searchPort == null) HomeGuest(secrets, invite.places, room, onlyHere) else HomeGuest(secrets, invite.places, room, onlyHere, searchPort)
                relayLink = invite.relay?.let { RelayLink.guest(client, it, secrets, room) }
                start()
            }
        }
    }
}
