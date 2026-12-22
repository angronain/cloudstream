package com.lagradost.cloudstream4.desktop.cast

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * One message of the Cast v2 protocol. It is a small protobuf (cast_channel.proto) that only ever carries JSON text
 * here, so it is encoded by hand instead of adding a protobuf library.
 */
data class CastMessage(val source: String, val destination: String, val namespace: String, val payload: String) {
    /** The message as sent on the socket: its length in 4 bytes, then the protobuf */
    fun frame(): ByteArray {
        val body = ByteArrayOutputStream()
        fun varint(value: Int) {
            var rest = value
            while (rest and 0x7F.inv() != 0) {
                body.write(rest and 0x7F or 0x80)
                rest = rest ushr 7
            }
            body.write(rest)
        }
        fun enum(field: Int, value: Int) {
            varint(field shl 3)
            varint(value)
        }
        fun string(field: Int, value: String) {
            val bytes = value.toByteArray()
            varint(field shl 3 or LENGTH_DELIMITED)
            varint(bytes.size)
            body.write(bytes)
        }
        enum(1, 0) // protocol_version CASTV2_1_0
        string(2, source)
        string(3, destination)
        string(4, namespace)
        enum(5, 0) // payload_type STRING
        string(6, payload)
        val size = body.size()
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) + body.toByteArray()
    }

    companion object {
        private const val VARINT = 0
        private const val FIXED_64 = 1
        private const val LENGTH_DELIMITED = 2
        private const val FIXED_32 = 5

        /** Messages are at most 64 KB by the protocol, a larger length means the stream is not what we think */
        private const val MAX_SIZE = 1024 * 1024

        /** The next message of [input], null when the other side closed it between two messages */
        fun read(input: InputStream): CastMessage? {
            val first = input.read()
            if (first == -1) return null
            val data = DataInputStream(input)
            val size = (first shl 24) or (data.readUnsignedByte() shl 16) or (data.readUnsignedByte() shl 8) or data.readUnsignedByte()
            if (size !in 0..MAX_SIZE) throw IOException("Cast message of $size bytes")
            return decode(ByteArray(size).also(data::readFully))
        }

        fun decode(bytes: ByteArray): CastMessage {
            var position = 0
            fun byte(): Int = if (position < bytes.size) bytes[position++].toInt() and 0xFF else throw EOFException("Cut cast message")
            fun varint(): Long {
                var value = 0L
                for (shift in 0..63 step 7) {
                    val next = byte()
                    value = value or ((next and 0x7F).toLong() shl shift)
                    if (next and 0x80 == 0) return value
                }
                throw IOException("Cast message with a number that never ends")
            }
            fun take(count: Long): ByteArray {
                if (count < 0 || count > bytes.size - position) throw EOFException("Cut cast message")
                return bytes.copyOfRange(position, position + count.toInt()).also { position += count.toInt() }
            }
            val strings = arrayOf("", "", "", "")
            while (position < bytes.size) {
                val key = varint()
                val value = when ((key and 7).toInt()) {
                    VARINT -> { varint(); null }
                    FIXED_64 -> { take(8); null }
                    LENGTH_DELIMITED -> take(varint())
                    FIXED_32 -> { take(4); null }
                    else -> throw IOException("Cast message with an unknown field type")
                } ?: continue
                when ((key ushr 3).toInt()) {
                    2 -> strings[0] = String(value)
                    3 -> strings[1] = String(value)
                    4 -> strings[2] = String(value)
                    6 -> strings[3] = String(value)
                }
            }
            return CastMessage(strings[0], strings[1], strings[2], strings[3])
        }
    }
}
