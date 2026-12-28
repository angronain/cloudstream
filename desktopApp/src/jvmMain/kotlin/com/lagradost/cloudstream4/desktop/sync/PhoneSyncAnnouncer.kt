package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.cast.Mdns
import com.lagradost.cloudstream4.sync.SyncProtocol
import com.lagradost.cloudstream4.sync.isHome
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.security.SecureRandom
import kotlin.concurrent.thread

/** The answers that let phones find this computer with multicast DNS */
class PhoneSyncService(private val deviceName: String, private val port: Int, private val id: String) {
    val instance = "cloudstream-$id.$SERVICE"
    private val host = "cloudstream-$id.local"

    /** Every record at once, phones ask for them one by one otherwise. A [ttl] of 0 says goodbye. */
    fun answer(address: Inet4Address, ttl: Int = TTL): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(value: Int) {
            out.write(value ushr 8)
            out.write(value)
        }
        fun name(name: String) {
            name.split('.').forEach { label ->
                val bytes = label.toByteArray()
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
        }
        fun record(name: String, type: Int, unique: Boolean, data: ByteArray) {
            name(name)
            short(type)
            short(if (unique) 0x8001 else 1)
            short(0)
            short(ttl)
            short(data.size)
            out.write(data)
        }
        fun bytes(block: () -> Unit): ByteArray {
            val before = out.toByteArray()
            out.reset()
            block()
            return out.toByteArray().also {
                out.reset()
                out.write(before)
            }
        }
        // An answer, with four records
        listOf(0, 0x8400, 0, 4, 0, 0).forEach(::short)
        val target = bytes { name(instance) }
        record(SERVICE, Mdns.PTR, false, target)
        val service = bytes {
            short(0)
            short(0)
            short(port)
            name(host)
        }
        record(instance, Mdns.SRV, true, service)
        val text = bytes {
            val entry = "name=".toByteArray() + clipped(deviceName)
            out.write(entry.size)
            out.write(entry)
        }
        record(instance, Mdns.TXT, true, text)
        record(host, Mdns.A, true, address.address)
        return out.toByteArray()
    }

    private fun clipped(name: String): ByteArray {
        var text = name.take(60)
        while (text.toByteArray().size > 200) text = text.dropLast(1)
        return text.toByteArray()
    }

    /** If this is a question about this computer or its kind of service. Anything can arrive here, a broken packet is not. */
    fun isAsked(packet: ByteArray, length: Int): Boolean {
        fun at(index: Int) = if (index in 0 until length) packet[index].toInt() and 0xFF else throw IndexOutOfBoundsException()
        return try {
            if (at(2) and 0x80 != 0) return false
            var position = 12
            repeat((at(4) shl 8) or at(5)) {
                val labels = StringBuilder()
                var cursor = position
                var end = -1
                while (true) {
                    val size = at(cursor)
                    if (size == 0) break
                    if (size and 0xC0 == 0xC0) {
                        val target = (size and 0x3F shl 8) or at(cursor + 1)
                        if (end == -1) end = cursor + 2
                        // Only backwards, so it always ends
                        if (target >= cursor) return false
                        cursor = target
                        continue
                    }
                    at(cursor + size)
                    if (labels.length > 255) return false
                    if (labels.isNotEmpty()) labels.append('.')
                    labels.append(String(packet, cursor + 1, size))
                    cursor += size + 1
                }
                position = (if (end == -1) cursor + 1 else end) + 4
                val name = labels.toString().lowercase()
                if (name == SERVICE || name == instance || name == host) return true
            }
            false
        } catch (_: IndexOutOfBoundsException) {
            false
        }
    }

    companion object {
        const val SERVICE = SyncProtocol.SERVICE + ".local"
        const val TTL = 120
    }
}

/** Answers phones that look for this computer, on every home network it is on, until it is closed */
class PhoneSyncAnnouncer(deviceName: String, port: Int) {
    // New each time, it is not a way to recognize this computer elsewhere
    private val service = PhoneSyncService(deviceName, port, "%08x".format(SecureRandom().nextInt()))
    private val group: InetAddress = InetAddress.getByName("224.0.0.251")

    private class Network(val socket: MulticastSocket, val address: Inet4Address)

    private val networks = networks().mapNotNull { (network, address) ->
        runCatching {
            val socket = MulticastSocket(null as SocketAddress?)
            try {
                // The system's own service has this port too
                socket.reuseAddress = true
                runCatching { socket.setOption(java.net.StandardSocketOptions.SO_REUSEPORT, true) }
                socket.bind(InetSocketAddress(PORT))
                socket.networkInterface = network
                socket.timeToLive = 255
                socket.joinGroup(InetSocketAddress(group, PORT), network)
                Network(socket, address)
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }.getOrNull()
    }

    init {
        networks.forEach { network ->
            thread(name = "PhoneSyncAnnouncer", isDaemon = true) {
                val packet = DatagramPacket(ByteArray(9000), 9000)
                send(network, group, PORT)
                while (!network.socket.isClosed) {
                    try {
                        packet.length = packet.data.size
                        network.socket.receive(packet)
                    } catch (_: Exception) {
                        break
                    }
                    if (!packet.address.isHome || !service.isAsked(packet.data, packet.length)) continue
                    send(network, group, PORT)
                    // Some ask from a port of their own and only listen there
                    if (packet.port != PORT) send(network, packet.address, packet.port)
                }
            }
        }
    }

    private fun send(network: Network, address: InetAddress, port: Int, ttl: Int = PhoneSyncService.TTL) {
        val bytes = service.answer(network.address, ttl)
        // Fails while macOS does not allow the app on the local network
        runCatching { network.socket.send(DatagramPacket(bytes, bytes.size, address, port)) }
    }

    fun close() = networks.forEach { network ->
        send(network, group, PORT, ttl = 0)
        network.socket.close()
    }

    companion object {
        private const val PORT = 5353

        fun networks(): List<Pair<NetworkInterface, Inet4Address>> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }.getOrDefault(false) }
                .mapNotNull { network ->
                    network.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { it.isHome }?.let { network to it }
                }
        }.getOrDefault(emptyList())
    }
}
