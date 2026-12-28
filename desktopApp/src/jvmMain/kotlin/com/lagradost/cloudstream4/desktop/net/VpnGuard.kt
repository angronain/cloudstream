package com.lagradost.cloudstream4.desktop.net

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Not a failure of the host: the user only wants to stream with a VPN on, and none is */
class VpnOffException : IOException(tr("No VPN is on"))

/**
 * "Only stream with a VPN on": videos and downloads are held back while what goes to the internet does not leave through
 * a VPN. The system is asked which way it would send something, so it does not matter what interfaces there are. Every
 * new connection is checked too, for the very address it goes to, as a VPN may leave out IPv6.
 */
object VpnGuard {
    /** Until the VPN is on again, the user said to go on without it for these */
    @Volatile
    private var lifted = emptySet<Use>()

    /** Replaced in tests */
    internal var isVpnRoute: (InetAddress) -> Boolean = Routes::isThroughVpn
    internal var isOn: () -> Boolean = { AppData.settings.value.vpnOnly }

    @Volatile
    private var checkedAt = 0L

    @Volatile
    private var wasVpn = false

    /** VPNs often take the internet in two halves, so an address of each is asked for. Nothing is sent to them. */
    private val halves = listOf("1.1.1.1", "198.51.100.1").map(InetAddress::getByName)

    private fun hasVpn(): Boolean {
        val now = System.nanoTime() / 1_000_000
        if (checkedAt != 0L && now - checkedAt < CHECK_MS) return wasVpn
        val isVpn = halves.all { runCatching { isVpnRoute(it) }.getOrDefault(false) }
        wasVpn = isVpn
        checkedAt = now
        if (isVpn) lifted = emptySet()
        return isVpn
    }

    /** If [use] has to wait. Cheap enough to ask between two pieces of a video. */
    fun blocks(use: Use): Boolean = isOn() && !hasVpn() && use !in lifted

    fun require(use: Use) {
        if (blocks(use)) throw VpnOffException()
    }

    /** The user goes on without a VPN, until one is on again or [holdAgain] */
    fun goOnWithout(use: Use) {
        lifted = lifted + use
        AppLog.log("VPN: going on without one")
    }

    fun holdAgain(use: Use) {
        lifted = lifted - use
    }

    /** [blocks] as it changes, looked at while someone collects it */
    fun blocked(use: Use): Flow<Boolean> = flow {
        while (true) {
            emit(blocks(use))
            delay(WATCH_MS)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun awaitAllowed(use: Use) {
        if (isOn()) blocked(use).first { !it }
    }

    /** The same for a thread that may wait, false once [isOver] */
    fun waitUntilAllowed(use: Use, isOver: () -> Boolean = { false }): Boolean {
        while (blocks(use)) {
            if (isOver()) return false
            Thread.sleep(300)
        }
        return !isOver()
    }

    internal fun forget() {
        checkedAt = 0
        lifted = emptySet()
    }

    private val factories = Use.entries.associateWith(::GuardedSockets)
    fun sockets(use: Use): SocketFactory = factories.getValue(use)

    private class GuardedSockets(private val use: Use) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val address = (endpoint as? InetSocketAddress)?.address
                // Nothing leaves the house on the way to these
                val isHome = address == null || address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress
                if (!isHome && isOn() && use !in lifted && !isVpnRoute(address)) throw VpnOffException()
                super.connect(endpoint, timeout)
            }
        }

        override fun createSocket(host: String?, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket(host, port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket(address, port)
    }

    private const val CHECK_MS = 500L
    private const val WATCH_MS = 1_500L
}

/** Which way the system sends something */
internal object Routes {
    /**
     * The interface packets to [address] would leave through, null without a route. Connecting a datagram socket sends
     * nothing, it only makes the system pick the route.
     */
    fun to(address: InetAddress): NetworkPath? {
        val local = try {
            DatagramSocket().use {
                it.connect(InetSocketAddress(address, 443))
                it.localAddress
            }
        } catch (_: IOException) {
            return null
        } catch (_: java.io.UncheckedIOException) {
            return null
        }
        if (local == null || local.isAnyLocalAddress) return null
        val network = NetworkInterface.getByInetAddress(local) ?: return null
        return describe(network)
    }

    fun isThroughVpn(address: InetAddress): Boolean = to(address)?.let { VpnRules.isVpn(AppDirs.os, it) } == true

    private fun describe(network: NetworkInterface): NetworkPath {
        val others = NetworkInterface.networkInterfaces().filter {
            it.name != network.name && runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false)
        }
        return NetworkPath(
            network.name, network.displayName ?: network.name, runCatching { network.isPointToPoint }.getOrDefault(false),
            if (AppDirs.os != OperatingSystem.Linux) null
            else runCatching { File("/sys/class/net/${network.name}/type").readText().trim().toInt() }.getOrNull(),
            isOverAnother = others.anyMatch { other -> other.inetAddresses().anyMatch { it is Inet4Address && !it.isLinkLocalAddress } },
        )
    }
}
