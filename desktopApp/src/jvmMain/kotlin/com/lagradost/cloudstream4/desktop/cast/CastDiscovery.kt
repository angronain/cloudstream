package com.lagradost.cloudstream4.desktop.cast

import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlin.concurrent.thread

/** A Chromecast, or a TV with Google Cast built in */
data class CastDevice(val id: String, val name: String, val model: String?, val address: InetAddress, val port: Int)

/** Addresses of home networks. Nothing outside of them is ever cast to or served. */
val InetAddress.isPrivate: Boolean get() = isSiteLocalAddress || isLinkLocalAddress || isLoopbackAddress

/** Puts the devices together from their records, which can come in any order and in several packets */
class CastDeviceList {
    private val instances = LinkedHashSet<String>()
    private val services = HashMap<String, Mdns.Service>()
    private val texts = HashMap<String, Map<String, String>>()
    private val addresses = HashMap<String, InetAddress>()

    fun add(records: List<Mdns.Record>, sender: InetAddress?) {
        for (record in records) {
            val name = record.name.lowercase()
            val gone = record.ttl == 0L
            when (record) {
                is Mdns.Pointer -> if (name == CastDiscovery.SERVICE) record.target.lowercase().let { if (gone) instances.remove(it) else instances.add(it) }
                is Mdns.Service -> if (!name.endsWith(CastDiscovery.SERVICE)) Unit else if (gone) services.remove(name) else {
                    services[name] = record
                    // Some leave their address out, it is where the packet came from
                    if (sender is Inet4Address) addresses.putIfAbsent(record.host.lowercase(), sender)
                }
                is Mdns.Text -> if (name.endsWith(CastDiscovery.SERVICE)) texts[name] = record.values
                is Mdns.Address -> if (!gone) addresses[name] = record.address
            }
        }
    }

    val devices: List<CastDevice>
        get() = instances.mapNotNull { instance ->
            val service = services[instance] ?: return@mapNotNull null
            val address = addresses[service.host.lowercase()]?.takeIf { it.isPrivate } ?: return@mapNotNull null
            val text = texts[instance].orEmpty()
            // The first bit of its capabilities is a screen, speakers cannot show a video
            if (text["ca"]?.toLongOrNull()?.let { it and 1L == 0L } == true) return@mapNotNull null
            CastDevice(
                id = text["id"] ?: instance,
                name = text["fn"]?.ifBlank { null } ?: instance.substringBefore('.'),
                model = text["md"]?.ifBlank { null },
                address = address,
                port = service.port,
            )
        }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
}

/** Finds Cast devices on the local network with multicast DNS, only while its flow is collected (the cast menu is open) */
object CastDiscovery {
    const val SERVICE = "_googlecast._tcp.local"
    private val group: InetAddress = InetAddress.getByName("224.0.0.251")
    private const val PORT = 5353

    private fun interfaces(): List<Pair<NetworkInterface, Inet4Address>> =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }.getOrDefault(false) }
            .mapNotNull { network -> network.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()?.let { network to it } }

    fun devices(): Flow<List<CastDevice>> = callbackFlow {
        val list = CastDeviceList()
        fun listen(socket: DatagramSocket) = thread(name = "CastDiscovery", isDaemon = true) {
            val packet = DatagramPacket(ByteArray(9000), 9000)
            while (!socket.isClosed) {
                try {
                    packet.length = packet.data.size
                    socket.receive(packet)
                } catch (_: Exception) {
                    // Closed when the menu closes
                    break
                }
                val found = synchronized(list) {
                    list.add(Mdns.parse(packet.data, packet.length), packet.address)
                    list.devices
                }
                trySend(found)
            }
        }

        val networks = interfaces()
        // Asks from every network this computer is on, the system would only pick one
        val sockets = networks.mapNotNull { (network, address) ->
            runCatching {
                MulticastSocket(InetSocketAddress(address, 0)).apply {
                    networkInterface = network
                    timeToLive = 255
                }
            }.onFailure { AppLog.log("Cast: cannot search on ${network.name}, ${it.message}") }.getOrNull()
        }
        // Devices may also answer to everyone. The system's own mDNS service has this port too, so it can be refused.
        val shared = runCatching {
            MulticastSocket(PORT).apply {
                networks.forEach { (network, _) -> runCatching { joinGroup(InetSocketAddress(group, PORT), network) } }
            }
        }.getOrNull()
        (sockets + listOfNotNull(shared)).forEach(::listen)

        launch {
            val question = Mdns.query(SERVICE)
            var asked = 0
            var refused = false
            while (true) {
                sockets.forEach { socket ->
                    try {
                        socket.send(DatagramPacket(question, question.size, group, PORT))
                    } catch (e: Exception) {
                        // "No route to host" when macOS does not allow the app on the local network
                        if (!refused) AppLog.log("Cast: search failed, ${e.message}")
                        refused = true
                    }
                }
                // Packets get lost on Wi-Fi and sleeping TVs answer late, a few quick tries and then now and then
                delay(if (asked++ < 3) 1_500 else 10_000)
            }
        }
        awaitClose { (sockets + listOfNotNull(shared)).forEach { it.close() } }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
