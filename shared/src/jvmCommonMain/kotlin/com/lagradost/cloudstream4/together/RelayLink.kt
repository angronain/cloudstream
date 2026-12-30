package com.lagradost.cloudstream4.together

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule
import kotlin.random.Random

/**
 * The way over a relay, see relay/src/worker.js for its side. It connects again by itself: after a moment when the
 * connection broke, and much later when the relay says that it had enough for today.
 */
class RelayLink private constructor(
    client: OkHttpClient,
    private val relay: RelayAddress,
    private val room: String,
    /** Null for a guest. Only the same one can take the room up again after the connection broke. */
    private val hostToken: String?,
    private val listener: LinkListener,
) : RoomLink {
    // A connection that is only quiet is not a broken one, the pings tell
    private val client = client.newBuilder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var isClosed = false
    private var tries = 0
    private var next: java.util.TimerTask? = null
    private var peers = LinkedHashMap<Int, RoomPeer>()

    @Volatile
    override var trouble: LinkTrouble? = LinkTrouble.Unreachable
        private set

    /** False until the first try is over, as there is no trouble yet */
    @Volatile
    var hasTried = false
        private set

    @Synchronized
    private fun connect() {
        if (isClosed || socket != null) return
        next = null
        val request = Request.Builder().url("${relay.url}/v$VERSION/room/$room")
        if (hostToken != null) {
            if (relay.key.isEmpty()) request.header("X-Room-Open", "1")
            // Proves to know the key without telling it
            else request.header("X-Room-Proof", RoomCrypto.hex(RoomCrypto.hmac(relay.key.toByteArray(), "open $room".toByteArray())))
            request.header("X-Room-Token", hostToken)
        }
        peers = LinkedHashMap()
        socket = client.newWebSocket(request.build(), Listener())
    }

    private inner class Peer(private val socket: WebSocket, private val number: Int?) : RoomPeer {
        override val isDirect get() = false

        override fun send(packet: ByteArray) {
            // Old news is worth nothing, so it does not pile up behind a slow connection
            if (socket.queueSize() > MAX_QUEUE) return
            socket.send(if (number == null) packet.toByteString() else (head(number) + packet).toByteString())
        }

        override fun close() {
            if (number != null) socket.send(head(number).toByteString())
        }

        private fun head(number: Int) = byteArrayOf((number shr 8).toByte(), number.toByte())
    }

    private inner class Listener : WebSocketListener() {
        private var toHost: Peer? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@RelayLink) {
                if (isClosed) return webSocket.cancel()
                tries = 0
                trouble = null
                hasTried = true
            }
            if (hostToken == null) toHost = Peer(webSocket, null).also(listener::opened)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (hostToken == null) {
                toHost?.let { listener.received(it, bytes.toByteArray()) }
                return
            }
            if (bytes.size < 3) return
            val number = (bytes[0].toInt() and 255 shl 8) or (bytes[1].toInt() and 255)
            val peer = synchronized(this@RelayLink) {
                // The relay counts up for each connection, so the oldest are gone
                while (peers.size > 100) peers.remove(peers.keys.first())
                peers.getOrPut(number) { Peer(webSocket, number) }
            }
            if (!listener.received(peer, bytes.substring(2).toByteArray())) peer.close()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            ended(webSocket, if (code == ROOM_OVER) LinkTrouble.NoRoom else LinkTrouble.Unreachable)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = ended(
            webSocket, when (response?.code) {
                401, 403 -> LinkTrouble.WrongKey
                404 -> LinkTrouble.NoRoom
                409 -> LinkTrouble.Full
                426 -> LinkTrouble.OtherVersion
                // Cloudflare itself, or the relay as there were enough rooms today
                429 -> LinkTrouble.OverQuota
                else -> LinkTrouble.Unreachable
            },
        )

        private fun ended(webSocket: WebSocket, why: LinkTrouble) {
            toHost?.let(listener::closed)
            toHost = null
            synchronized(this@RelayLink) {
                hasTried = true
                if (socket !== webSocket) return
                socket = null
                trouble = why
                tries++
                val wait = when (why) {
                    LinkTrouble.WrongKey, LinkTrouble.OtherVersion -> return
                    LinkTrouble.OverQuota -> QUOTA_WAIT_MS
                    LinkTrouble.NoRoom, LinkTrouble.Full -> 5_000L * minOf(tries, 6)
                    LinkTrouble.Unreachable -> 500L shl minOf(tries, 6)
                }
                // Not all at the same moment
                plan(wait + Random.nextLong(wait / 4 + 1))
            }
        }
    }

    private fun plan(waitMs: Long) {
        if (isClosed) return
        next?.cancel()
        next = timer.schedule(waitMs) { connect() }
    }

    @Synchronized
    override fun hurry() {
        if (isClosed || trouble == LinkTrouble.OverQuota) return
        tries = 0
        val current = socket
        if (current != null && trouble == null) {
            // Slept through it, waiting for a ping would take longer
            socket = null
            trouble = LinkTrouble.Unreachable
            current.cancel()
        }
        if (socket == null) plan(0)
    }

    /** [endRoom] when the host is done with it */
    @Synchronized
    fun close(endRoom: Boolean) {
        isClosed = true
        next?.cancel()
        socket?.let {
            if (endRoom && hostToken != null) it.send("end")
            it.close(1000, null)
        }
        socket = null
    }

    override fun close() = close(endRoom = false)

    companion object {
        /** Of what the relay and this say to each other, see relay/src/worker.js */
        const val VERSION = 1
        private const val ROOM_OVER = 4004
        private const val MAX_QUEUE = 64 * 1024L
        private const val QUOTA_WAIT_MS = 10 * 60_000L
        private val timer = Timer("Relay of a room", true)

        /** [token] is the same each time for an evening that was planned, so its host can take it up again after the app was closed */
        fun host(client: OkHttpClient, relay: RelayAddress, secrets: RoomSecrets, listener: LinkListener, token: String = RoomCrypto.hex(RoomCrypto.randomBytes(16))) =
            RelayLink(client, relay, secrets.room, token, listener).apply { connect() }

        fun guest(client: OkHttpClient, relay: String, secrets: RoomSecrets, listener: LinkListener) =
            RelayLink(client, RelayAddress(relay), secrets.room, null, listener).apply { connect() }
    }
}
