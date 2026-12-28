package com.lagradost.cloudstream4.desktop.net

import com.lagradost.cloudstream4.desktop.data.OperatingSystem

/** What is known of the network interface something would leave through */
data class NetworkPath(
    val name: String,
    /** The name of its driver on Windows, the same as [name] elsewhere */
    val description: String,
    /** A line between two computers. On Windows also what its own VPN connections are. */
    val isPointToPoint: Boolean,
    /** The type number Linux gives it, null elsewhere */
    val linuxType: Int? = null,
    /** If another interface has an address in a home or office network */
    val isOverAnother: Boolean = true,
)

/** Tells interfaces of VPNs from those of the network itself */
object VpnRules {
    // Only that the default route goes through one of them counts: every Mac has a few utun interfaces for other things
    private val names = Regex("""^(utun|tun|tap|wg|ipsec|gpd|tailscale|zt|proton|nordlynx|nordtun|mullvad|cloudflarewarp|warp|cscotun|vpn|xfrm|vti)""", RegexOption.IGNORE_CASE)
    private val descriptions = Regex(
        """vpn|wireguard|wintun|\btap-|\btun\b|\btunnel\b|nordlynx|tailscale|zscaler|anyconnect|cisco secure client|fortinet|fortissl|juniper networks|pangp|check ?point|cloudflare warp|wan miniport|openvpn|sonicwall|softether""",
        RegexOption.IGNORE_CASE,
    )

    /** Windows puts IPv6 into these by itself, nothing in them is hidden */
    private val notVpn = Regex("""teredo|isatap|6to4""", RegexOption.IGNORE_CASE)

    fun isVpn(os: OperatingSystem, path: NetworkPath): Boolean = when {
        // A VPN of the system (L2TP), or how a modem connects. Only the first runs over another network.
        path.name.startsWith("ppp", ignoreCase = true) -> path.isOverAnother
        os == OperatingSystem.Windows -> !notVpn.containsMatchIn(path.description) && (path.isPointToPoint || descriptions.containsMatchIn(path.description))
        // Without a link layer, which is what tun and WireGuard interfaces are whatever they are called
        os == OperatingSystem.Linux && path.linuxType == LINUX_NO_HEADER -> true
        else -> names.containsMatchIn(path.name)
    }

    private const val LINUX_NO_HEADER = 65534
}
