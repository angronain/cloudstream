package com.lagradost.cloudstream4.together

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One connection between two apps on the same network: two bytes that say how long a packet is, then the packet */
private class HomePeer(private val socket: Socket, private val listener: LinkListener, private val onEnd: () -> Unit) : RoomPeer {
    override val isDirect get() = true
    private val waiting = LinkedBlockingQueue<ByteArray>(100)
    @Volatile
    private var isClosed = false

    override fun send(packet: ByteArray) {
        // Never waits for a slow network, what does not fit is said again later
        waiting.offer(packet)
    }

    override fun close() {
        isClosed = true
        runCatching { socket.close() }
    }

    /** Reads until it ends, on the thread that calls it */
    fun run() {
        val writer = thread(name = "Room at home, writing", isDaemon = true) {
            try {
                val out = socket.getOutputStream()
                while (!isClosed) {
                    val packet = waiting.poll(5, TimeUnit.SECONDS) ?: continue
                    out.write(byteArrayOf((packet.size shr 8).toByte(), packet.size.toByte()) + packet)
                    out.flush()
                }
            } catch (_: IOException) {
                close()
            } catch (_: InterruptedException) {
                // It ended
            }
        }
        try {
            socket.tcpNoDelay = true
            // Someone who only connects and says nothing is not kept
            socket.soTimeout = FIRST_WORD_MS
            val input = DataInputStream(socket.getInputStream().buffered())
            listener.opened(this)
            var strange = 0
            while (!isClosed) {
                val size = input.readUnsignedShort()
                if (size > RoomPacket.MAX) break
                val packet = ByteArray(size).also(input::readFully)
                if (listener.received(this, packet)) socket.soTimeout = SILENCE_MS else if (++strange >= MAX_STRANGE) break
            }
        } catch (_: IOException) {
            // The other side is gone
        } finally {
            close()
            writer.interrupt()
            listener.closed(this)
            onEnd()
        }
    }

    private companion object {
        const val FIRST_WORD_MS = 10_000
        const val SILENCE_MS = 45_000
        const val MAX_STRANGE = 3
    }
}

/** How a guest who only typed a code finds the host on the same network: asks everybody, only the one with the room answers. */
private object HomeSearch {
    const val PORT = 45_873
    private val MARK = "CSroom1?".toByteArray()
    private const val NONCE = 16
    const val QUESTION = 8 + NONCE + 32

    fun question(secrets: RoomSecrets, nonce: ByteArray) = MARK + nonce + RoomCrypto.hmac(secrets.home, "who".toByteArray(), nonce)

    fun nonceOf(secrets: RoomSecrets, packet: ByteArray): ByteArray? {
        if (packet.size != QUESTION || !packet.copyOf(MARK.size).contentEquals(MARK)) return null
        val nonce = packet.copyOfRange(MARK.size, MARK.size + NONCE)
        return nonce.takeIf { MessageDigest.isEqual(question(secrets, nonce), packet) }
    }

    /** Smaller than the question, so nobody can use this to flood somebody else */
    fun answer(secrets: RoomSecrets, nonce: ByteArray, port: Int): ByteArray = ByteBuffer.allocate(2).putShort(port.toShort()).array().let {
        it + RoomCrypto.hmac(secrets.home, "me".toByteArray(), nonce, it)
    }

    fun portOf(secrets: RoomSecrets, nonce: ByteArray, packet: ByteArray): Int? {
        if (packet.size != 34) return null
        val port = ByteBuffer.wrap(packet).getShort().toInt() and 0xFFFF
        return port.takeIf { MessageDigest.isEqual(answer(secrets, nonce, port), packet) }
    }
}

private fun addressesHere(): List<InetAddress> = try {
    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }.flatMap { it.inetAddresses.toList() }
} catch (_: IOException) {
    emptyList()
}

/** Lets the others on the home network in. It only listens while a room is open, and only to addresses of that network. */
class HomeHost(secrets: RoomSecrets, private val listener: LinkListener, /** Only this computer, for tests */ private val onlyHere: Boolean = false, searchPort: Int = HomeSearch.PORT) : RoomLink {
    /** Changes when someone is removed */
    @Volatile
    var secrets: RoomSecrets = secrets
    private val address: InetAddress? = if (onlyHere) InetAddress.getLoopbackAddress() else null
    private val peers = CopyOnWriteArrayList<HomePeer>()
    private var server: ServerSocket? = null
    private var search: DatagramSocket? = null
    override var trouble: LinkTrouble? = null
        private set

    init {
        try {
            server = ServerSocket(0, 20, address).also { server -> thread(name = "Room at home", isDaemon = true) { accept(server) } }
            // Without it the code alone does not find the room, a link has the address. Another app can have the port.
            search = runCatching { DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(address, searchPort)) } }.getOrNull()
                ?.also { socket -> thread(name = "Room at home, found", isDaemon = true) { answer(socket) } }
        } catch (_: IOException) {
            trouble = LinkTrouble.Unreachable
        }
    }

    val port: Int get() = server?.localPort ?: 0

    /** For an invite */
    val places: List<HomePlace>
        get() = (address?.let(::listOf) ?: addressesHere().filter { isHome(it) && !it.isLinkLocalAddress && it is java.net.Inet4Address })
            .map { HomePlace(it.hostAddress.orEmpty(), port) }.filter { it.port != 0 }.take(Invite.MAX_PLACES)

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            if (!isHome(socket.inetAddress, onlyHere) || peers.size >= MAX_CONNECTIONS) {
                runCatching { socket.close() }
                continue
            }
            lateinit var peer: HomePeer
            peer = HomePeer(socket, listener) { peers -= peer }
            peers += peer
            thread(name = "Room at home, reading", isDaemon = true) { peer.run() }
        }
    }

    private fun answer(socket: DatagramSocket) {
        val packet = DatagramPacket(ByteArray(HomeSearch.QUESTION + 1), HomeSearch.QUESTION + 1)
        val allowance = Allowance(20.0, 5.0, ::ticksMs)
        while (!socket.isClosed) {
            try {
                packet.length = packet.data.size
                socket.receive(packet)
                if (!allowance.take() || !isHome(packet.address, onlyHere)) continue
                val secrets = secrets
                val nonce = HomeSearch.nonceOf(secrets, packet.data.copyOf(packet.length)) ?: continue
                val answer = HomeSearch.answer(secrets, nonce, port)
                socket.send(DatagramPacket(answer, answer.size, packet.socketAddress))
            } catch (_: IOException) {
                if (!socket.isClosed) Thread.sleep(200)
            }
        }
    }

    override fun close() {
        runCatching { server?.close() }
        search?.close()
        peers.forEach { it.close() }
    }

    private companion object {
        const val MAX_CONNECTIONS = 16
    }
}

/** Looks for the host on the home network, at the places of the invite and by asking around, and comes back when it breaks */
class HomeGuest(
    secrets: RoomSecrets,
    private val places: List<HomePlace>,
    private val listener: LinkListener,
    private val onlyHere: Boolean = false,
    private val searchPort: Int = HomeSearch.PORT,
) : RoomLink {
    @Volatile
    var secrets: RoomSecrets = secrets
    @Volatile
    private var peer: HomePeer? = null
    @Volatile
    private var isClosed = false
    override val trouble: LinkTrouble? get() = if (peer == null) LinkTrouble.Unreachable else null
    private val worker = thread(name = "Room at home", isDaemon = true) { run() }

    private fun run() {
        var tries = 0
        while (!isClosed) {
            val socket = (find() + places).distinct().firstNotNullOfOrNull(::connect)
            if (socket != null) {
                tries = 0
                val own = HomePeer(socket, listener) {}
                peer = own
                if (isClosed) own.close() else own.run()
                peer = null
            }
            try {
                if (!isClosed) Thread.sleep(minOf(1_000L shl minOf(tries++, 5), 20_000L))
            } catch (_: InterruptedException) {
                tries = 0
            }
        }
    }

    private fun connect(place: HomePlace): Socket? {
        if (isClosed || !Invite.isUsable(place, onlyHere)) return null
        val socket = Socket()
        return try {
            socket.apply { connect(InetSocketAddress(place.host, place.port), 1_500) }
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private fun find(): List<HomePlace> = try {
        DatagramSocket().use { socket ->
            val secrets = secrets
            val nonce = RoomCrypto.randomBytes(16)
            val question = HomeSearch.question(secrets, nonce)
            socket.broadcast = !onlyHere
            targets().forEach { target -> runCatching { socket.send(DatagramPacket(question, question.size, target, searchPort)) } }
            socket.soTimeout = if (onlyHere) 300 else 1_200
            val packet = DatagramPacket(ByteArray(64), 64)
            val found = mutableListOf<HomePlace>()
            while (found.isEmpty()) {
                packet.length = 64
                socket.receive(packet)
                val port = HomeSearch.portOf(secrets, nonce, packet.data.copyOf(packet.length))
                if (port != null) found += HomePlace(packet.address.hostAddress.orEmpty().substringBefore('%'), port)
            }
            found
        }
    } catch (_: IOException) {
        // Nobody answered in time
        emptyList()
    }

    private fun targets(): List<InetAddress> {
        if (onlyHere) return listOf(InetAddress.getLoopbackAddress())
        val own = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .flatMap { it.interfaceAddresses }.filter { isHome(it.address) }.mapNotNull { it.broadcast }
        } catch (_: IOException) {
            emptyList()
        }
        return own.distinct().ifEmpty { listOf(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))) }
    }

    override fun hurry() {
        peer?.close()
        worker.interrupt()
    }

    override fun close() {
        isClosed = true
        peer?.close()
        worker.interrupt()
    }
}
