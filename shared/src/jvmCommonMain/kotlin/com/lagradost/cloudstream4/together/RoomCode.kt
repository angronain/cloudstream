package com.lagradost.cloudstream4.together

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** The short code of a room, ten letters and digits. Enough to join, given the same relay or the same home network. */
object RoomCode {
    /** Without I, L, O and U, which look like others or make words */
    private const val LETTERS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val LENGTH = 10

    fun create(): String = RoomCrypto.randomBytes(LENGTH).joinToString("") { LETTERS[it.toInt() and 31].toString() }

    /** As someone typed it: in small letters, with spaces, or an O for a 0. Null if it cannot be one. */
    fun typed(text: String): String? = text.uppercase().filterNot { it.isWhitespace() || it == '-' }
        .map { if (it == 'O') '0' else if (it == 'I' || it == 'L') '1' else it }.joinToString("")
        .takeIf { code -> code.length == LENGTH && code.all { it in LETTERS } }

    /** In two halves, easier to read out */
    fun shown(code: String) = code.chunked(LENGTH / 2).joinToString("-")
}

/** Where the host's computer is on their own network */
data class HomePlace(val host: String, val port: Int)

/**
 * The address of a relay, a small program on Cloudflare, see the folder relay. Its [key] lets a room be opened there and is
 * only for those who host, it is never part of an invite. The one that is [BUILT_IN] is for everybody and needs none.
 */
data class RelayAddress(val url: String, val key: String = "") {
    // Neither ends up in a log by accident
    override fun toString() = "RelayAddress"

    val name: String get() = URI(url).host.orEmpty()

    /** As it is typed into the settings, with the key at the end */
    fun text() = if (key.isEmpty()) url else "$url/#$key"

    companion object {
        /** For who has none of their own. It lets everybody open rooms, but only so many a day. */
        val BUILT_IN = RelayAddress("https://together.angronaingames.workers.dev")
        /** Written in place of an address by somebody who only wants the home network */
        const val OFF = "off"

        fun isOff(setting: String) = setting.trim().equals(OFF, ignoreCase = true)

        /** What the [setting] of a person means, null for only the home network */
        fun chosen(setting: String): RelayAddress? = if (isOff(setting)) null else if (setting.isBlank()) BUILT_IN else read(setting)

        /** "https://name.workers.dev/#key", null if it is none. [allowPlain] is for a relay on this computer, in tests. */
        fun read(text: String, allowPlain: Boolean = false): RelayAddress? {
            val trimmed = text.trim().let { if ("://" in it) it else "https://$it" }
            if (trimmed.length > 300) return null
            val uri = try {
                URI(trimmed)
            } catch (_: URISyntaxException) {
                return null
            }
            val isLocal = allowPlain && uri.scheme == "http" && uri.host == "127.0.0.1"
            if (uri.scheme != "https" && !isLocal || uri.host.isNullOrEmpty() || uri.userInfo != null || uri.query != null) return null
            if (!uri.path.isNullOrEmpty() && uri.path != "/") return null
            val port = if (uri.port in 1..65535) ":${uri.port}" else ""
            return RelayAddress("${uri.scheme}://${uri.host.lowercase()}$port", uri.fragment.orEmpty().trim())
        }
    }
}

/** What the host sends to the others, by whatever they write to each other with. Whoever has it can join. */
@OptIn(ExperimentalEncodingApi::class)
data class Invite(
    val code: String,
    /** Of the host's key, null when only the code was typed */
    val hostPrint: List<Byte>? = null,
    val relay: String? = null,
    val places: List<HomePlace> = emptyList(),
    /** When the room will be open. Null for one that is open already. */
    val evening: Evening? = null,
) {
    override fun toString() = "Invite"

    private fun payload(): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            writeByte(FORMAT)
            write(code.toByteArray())
            write(checkNotNull(hostPrint) { "Only the host makes one" }.toByteArray())
            writeUTF(relay.orEmpty())
            writeByte(places.size)
            places.forEach {
                writeUTF(it.host)
                writeShort(it.port)
            }
            // Behind everything else, where versions before 4.16 do not look: for them it is an invite to a room that is not open yet
            evening?.let {
                writeInt((it.at / 60_000).toInt())
                val name = it.title?.let { title -> cleanText(title.name, Evening.MAX_NAME) }.orEmpty()
                writeUTF(name)
                writeShort(it.title?.year ?: 0)
                writeByte(when (it.title?.movie) { null -> 0; true -> 1; false -> 2 })
            }
        }
        val content = bytes.toByteArray()
        return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(content + check(content))
    }

    /**
     * With a relay it is a page of that, since only a web address can be clicked in every messenger. The page opens the
     * app, and never sees what is behind the #.
     */
    fun link(): String = if (relay != null) "$relay/j#${payload()}" else "$SCHEME://join#${payload()}"

    companion object {
        /** Links of this kind open the app */
        const val SCHEME = "cloudstreamtogether"
        private const val FORMAT = 1
        private const val CHECK = 4
        const val MAX_PLACES = 3
        private val format = Regex("""(?:/j|$SCHEME://join/?)#([A-Za-z0-9_-]{40,1200})""")

        private fun check(content: ByteArray) = RoomCrypto.sha256("CloudStream together invite".toByteArray(), content).copyOf(CHECK)

        /**
         * The invite in [text]: a link, which can have other words around it, or only the code. [relay] is this app's own,
         * a code alone does not say which one to ask. Null if there is none, or a part of it is missing.
         */
        fun read(text: String, relay: String? = null, allowPlain: Boolean = false): Invite? {
            RoomCode.typed(text)?.let { return Invite(it, relay = relay) }
            if (text.length > 10_000) return null
            // Some messengers break long lines
            val match = format.find(text) ?: format.find(text.filterNot(Char::isWhitespace)) ?: return null
            return try {
                val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(match.groupValues[1])
                val content = bytes.copyOf((bytes.size - CHECK).coerceAtLeast(0))
                if (!check(content).contentEquals(bytes.copyOfRange(content.size, bytes.size))) return null
                DataInputStream(ByteArrayInputStream(content)).run {
                    if (readUnsignedByte() != FORMAT) return null
                    val code = RoomCode.typed(String(ByteArray(RoomCode.LENGTH).also(::readFully))) ?: return null
                    val print = ByteArray(RoomKeyPair.PRINT).also(::readFully)
                    val address = readUTF().takeIf { it.isNotEmpty() }?.let { RelayAddress.read(it, allowPlain) ?: return null }
                    val places = List(readUnsignedByte().also { if (it > MAX_PLACES) return null }) { HomePlace(readUTF(), readUnsignedShort()) }
                    Invite(code, print.toList(), address?.url, places.filter { isUsable(it, allowPlain) }, if (available() > 0) evening().takeIf { it.at > 0 } else null)
                }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun DataInputStream.evening(): Evening {
            val at = readInt() * 60_000L
            val name = cleanText(readUTF(), Evening.MAX_NAME)
            val year = readUnsignedShort()
            val movie = when (readUnsignedByte()) { 1 -> true; 2 -> false; else -> null }
            return Evening(at, if (name.isEmpty()) null else RoomTitle(name, year, movie).cleaned())
        }

        private val address = Regex("""[0-9A-Fa-f.:]{3,45}""")

        /** An invite can be from anybody, so it only leads into the home network, and not to the services of a computer */
        internal fun isUsable(place: HomePlace, allowOwn: Boolean = false): Boolean {
            // Written as numbers, so nothing is looked up
            if (!address.matches(place.host) || place.port !in 1024..65535) return false
            return try {
                isHome(InetAddress.getByName(place.host), allowOwn)
            } catch (_: IOException) {
                false
            }
        }
    }
}

/** If [address] is of a home network. This computer itself is only one in tests. */
internal fun isHome(address: InetAddress, allowOwn: Boolean = false): Boolean = when {
    address.isLoopbackAddress -> allowOwn
    address.isAnyLocalAddress || address.isMulticastAddress -> false
    // fc00::/7 is the same for IPv6
    else -> address.isSiteLocalAddress || address.isLinkLocalAddress || address is Inet6Address && address.address[0].toInt() and 0xFE == 0xFC
}
