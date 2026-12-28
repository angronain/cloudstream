package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.net.NetworkPath
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.VpnRules
import com.lagradost.cloudstream4.desktop.net.Routes
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VpnGuardTest {
    init {
        TestHome.use()
    }

    @AfterTest
    fun reset() {
        VpnGuard.isOn = { AppData.settings.value.vpnOnly }
        VpnGuard.isVpnRoute = Routes::isThroughVpn
        VpnGuard.forget()
    }

    private fun isVpn(os: OperatingSystem, name: String, description: String = name, p2p: Boolean = false, type: Int? = null, over: Boolean = true) =
        VpnRules.isVpn(os, NetworkPath(name, description, p2p, type, over))

    @Test
    fun interfacesOfVpnsAreTold() {
        val mac = OperatingSystem.MacOS
        assertTrue(listOf("utun4", "ipsec0", "tun0", "ppp0").all { isVpn(mac, it) })
        assertFalse(listOf("en0", "en7", "bridge100", "awdl0", "pdp_ip0").any { isVpn(mac, it) })
        // How a modem connects
        assertFalse(isVpn(mac, "ppp0", over = false))

        val linux = OperatingSystem.Linux
        assertTrue(listOf("tun0", "wg0", "wg-mullvad", "tailscale0", "nordlynx", "proton0").all { isVpn(linux, it, type = 1) })
        assertTrue(isVpn(linux, "office", type = 65534))
        assertFalse(listOf("eth0", "wlp3s0", "enp5s0", "docker0", "br0", "wwan0").any { isVpn(linux, it, type = 1) })

        val windows = OperatingSystem.Windows
        fun adapter(description: String, p2p: Boolean = false) = isVpn(windows, "eth5", description, p2p)
        assertTrue(listOf("WireGuard Tunnel", "TAP-Windows Adapter V9", "Wintun Userspace Tunnel", "NordLynx Tunnel", "Cisco AnyConnect Virtual Miniport").all { adapter(it) })
        assertTrue(adapter("Work", p2p = true))
        assertFalse(listOf("Intel(R) Wi-Fi 6 AX200 160MHz", "Realtek PCIe GbE Family Controller", "Hyper-V Virtual Ethernet Adapter").any { adapter(it) })
        assertFalse(adapter("Microsoft Teredo Tunneling Adapter", p2p = true))
        assertFalse(isVpn(windows, "ppp0", "WAN Miniport (PPPOE)", p2p = true, over = false))
    }

    @Test
    fun offItNeverHoldsAnything() {
        VpnGuard.isOn = { false }
        VpnGuard.isVpnRoute = { false }
        assertFalse(VpnGuard.blocks(Use.Playback))
    }

    @Test
    fun theUserCanGoOnUntilTheVpnIsBack() {
        var vpn = false
        VpnGuard.isOn = { true }
        VpnGuard.isVpnRoute = { vpn }
        fun blocks(use: Use): Boolean {
            // It is not asked for more often than twice a second
            Thread.sleep(510)
            return VpnGuard.blocks(use)
        }
        assertTrue(blocks(Use.Playback))
        assertFailsWith<VpnOffException> { VpnGuard.require(Use.Playback) }
        VpnGuard.goOnWithout(Use.Playback)
        assertFalse(VpnGuard.blocks(Use.Playback))
        assertTrue(VpnGuard.blocks(Use.Download))
        VpnGuard.holdAgain(Use.Playback)
        assertTrue(VpnGuard.blocks(Use.Playback))
        VpnGuard.goOnWithout(Use.Playback)
        vpn = true
        assertFalse(blocks(Use.Download))
        vpn = false
        assertTrue(blocks(Use.Playback))
    }

    @Test
    fun aConnectionPastTheVpnIsNotMade() {
        VpnGuard.isOn = { true }
        // One that leaves IPv6 out
        VpnGuard.isVpnRoute = { it !is Inet6Address }
        val socket = VpnGuard.sockets(Use.Playback).createSocket()
        assertFailsWith<VpnOffException> { socket.connect(InetSocketAddress(InetAddress.getByName("2001:db8::1"), 443), 50) }
        // This computer itself is no way out
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            VpnGuard.isVpnRoute = { false }
            VpnGuard.sockets(Use.Playback).createSocket().use {
                it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 1_000)
                assertEquals(server.localPort, it.port)
            }
        }
    }
}
