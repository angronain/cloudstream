package com.lagradost.cloudstream4.desktop.cast

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress

/** The few parts of multicast DNS needed to find Cast devices: writing a question and reading the answers */
object Mdns {
    const val PTR = 12
    const val TXT = 16
    const val SRV = 33
    const val A = 1
    private const val INTERNET = 1

    /** Asks for the answer to be sent to us directly, our socket is not on the mDNS port */
    private const val UNICAST_ANSWER = 0x8000

    sealed interface Record {
        val name: String
        /** Seconds the answer stays true, 0 when the device says goodbye */
        val ttl: Long
    }

    data class Pointer(override val name: String, override val ttl: Long, val target: String) : Record
    data class Service(override val name: String, override val ttl: Long, val port: Int, val host: String) : Record
    data class Text(override val name: String, override val ttl: Long, val values: Map<String, String>) : Record
    data class Address(override val name: String, override val ttl: Long, val address: InetAddress) : Record

    fun query(name: String, type: Int = PTR): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(value: Int) {
            out.write(value ushr 8)
            out.write(value)
        }
        // Id and flags, then one question and no records
        listOf(0, 0, 1, 0, 0, 0).forEach(::short)
        name.split('.').filter { it.isNotEmpty() }.forEach { label ->
            val bytes = label.toByteArray()
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        short(type)
        short(INTERNET or UNICAST_ANSWER)
        return out.toByteArray()
    }

    private class Malformed : Exception()

    /** The records of an answer. Anything on the network can send these, a broken packet gives what was read before the break. */
    fun parse(packet: ByteArray, length: Int = packet.size): List<Record> {
        val records = mutableListOf<Record>()
        try {
            val reader = Reader(packet, length)
            reader.short() // id
            // Only answers, other computers' questions reach us too
            if (reader.short() and 0x8000 == 0) return records
            val questions = reader.short()
            val answers = reader.short() + reader.short() + reader.short()
            repeat(questions) {
                reader.name()
                reader.skip(4)
            }
            repeat(answers) { reader.record()?.let(records::add) }
        } catch (_: Malformed) {
        }
        return records
    }

    private class Reader(private val bytes: ByteArray, private val length: Int) {
        private var position = 0

        private fun at(index: Int): Int = if (index in 0 until length) bytes[index].toInt() and 0xFF else throw Malformed()
        private fun byte(): Int = at(position++)
        fun short(): Int = (byte() shl 8) or byte()
        private fun int(): Long = (short().toLong() shl 16) or short().toLong()

        fun skip(count: Int) {
            position += count
            if (position > length) throw Malformed()
        }

        private fun text(start: Int, size: Int): String {
            if (start + size > length) throw Malformed()
            return String(bytes, start, size)
        }

        /** Names end with a pointer to an earlier place in the packet when that part was already written there */
        fun name(): String {
            val labels = mutableListOf<String>()
            var cursor = position
            var end = -1
            while (true) {
                val size = at(cursor)
                when {
                    size == 0 -> {
                        cursor++
                        break
                    }
                    size and 0xC0 == 0xC0 -> {
                        val target = (size and 0x3F shl 8) or at(cursor + 1)
                        if (end == -1) end = cursor + 2
                        // Only ever backwards, so a packet pointing at itself cannot loop forever
                        if (target >= cursor) throw Malformed()
                        cursor = target
                    }
                    size and 0xC0 != 0 -> throw Malformed()
                    else -> {
                        labels += text(cursor + 1, size)
                        cursor += size + 1
                    }
                }
                // Also stops a pointer to a name that contains the pointer
                if (labels.size > 128) throw Malformed()
            }
            position = if (end == -1) cursor else end
            return labels.joinToString(".")
        }

        fun record(): Record? {
            val name = name()
            val type = short()
            val internet = short() and 0x7FFF == INTERNET
            val ttl = int()
            val size = short()
            val start = position
            val end = start + size
            if (end > length) throw Malformed()
            val record = if (!internet) null else when (type) {
                PTR -> Pointer(name, ttl, name())
                SRV -> {
                    skip(4) // priority and weight
                    Service(name, ttl, short(), name())
                }
                TXT -> {
                    val values = LinkedHashMap<String, String>()
                    while (position < end) {
                        val entry = byte()
                        if (position + entry > end) throw Malformed()
                        val text = text(position, entry)
                        position += entry
                        if ('=' in text) values.putIfAbsent(text.substringBefore('=').lowercase(), text.substringAfter('='))
                    }
                    Text(name, ttl, values)
                }
                A -> if (size == 4) Address(name, ttl, Inet4Address.getByAddress(bytes.copyOfRange(start, end))) else null
                else -> null
            }
            position = end
            return record
        }
    }
}
