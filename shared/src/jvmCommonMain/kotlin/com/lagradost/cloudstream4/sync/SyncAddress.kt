package com.lagradost.cloudstream4.sync

import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Where a desktop app listens, as found on the network or typed by the user */
data class SyncAddress(val host: String, val port: Int = SyncProtocol.PORT) {
    override fun toString() = if (port == SyncProtocol.PORT) host else if (':' in host) "[$host]:$port" else "$host:$port"

    /** Connects and hands over the streams, or fails with [SyncFailure.Unreachable] */
    fun <T> connect(timeoutMs: Int = 4_000, use: (Socket) -> T): T {
        val socket = Socket()
        try {
            val address = InetAddress.getByName(host)
            // A name can lead anywhere, this is only for the home network
            if (!address.isHome) throw SyncException(SyncFailure.Unreachable)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            socket.soTimeout = READ_TIMEOUT_MS
        } catch (e: SyncException) {
            socket.close()
            throw e
        } catch (e: Exception) {
            socket.close()
            throw SyncException(SyncFailure.Unreachable, e)
        }
        return socket.use(use)
    }

    companion object {
        const val READ_TIMEOUT_MS = 20_000

        /** An address, a computer's name, either with a port. Null if it is neither. */
        fun parse(text: String): SyncAddress? {
            val trimmed = text.trim().removePrefix("http://").trimEnd('/')
            Regex("""\[([0-9a-fA-F:.%\w]+)](?::(\d{1,5}))?""").matchEntire(trimmed)?.let { match ->
                return of(match.groupValues[1], match.groupValues[2])
            }
            if (trimmed.count { it == ':' } > 1) return if (trimmed.all { it.isLetterOrDigit() || it in ":.%" }) SyncAddress(trimmed) else null
            val match = Regex("""([A-Za-z0-9._-]{1,253})(?::(\d{1,5}))?""").matchEntire(trimmed) ?: return null
            return of(match.groupValues[1], match.groupValues[2])
        }

        private fun of(host: String, port: String): SyncAddress? {
            val number = if (port.isEmpty()) SyncProtocol.PORT else port.toInt()
            return if (number in 1..65535) SyncAddress(host, number) else null
        }
    }
}

/** Addresses of home networks, nothing outside of them is ever synced with */
val InetAddress.isHome: Boolean
    get() = isSiteLocalAddress || isLinkLocalAddress || isLoopbackAddress ||
        // fc00::/7, home addresses of IPv6
        (this is Inet6Address && address[0].toInt() and 0xFE == 0xFC)
