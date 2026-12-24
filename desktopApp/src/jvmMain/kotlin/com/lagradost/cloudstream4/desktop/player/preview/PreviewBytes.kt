package com.lagradost.cloudstream4.desktop.player.preview

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** The video cannot have preview pictures, no matter how often it is tried */
class PreviewUnsupported(reason: String) : IOException(reason)

/** There is none where it was looked for, which another place in the video may not have */
class NoKeyFrame : IOException("no key frame")

/** The host said no, asking again could cost the user the stream that is playing */
class PreviewRefused(val code: Int) : IOException("HTTP $code")

/** A video read from anywhere in it. Reading blocks, and throws when it fails. */
internal interface PreviewBytes : Closeable {
    /**
     * [length] bytes from [position], fewer only at the end. Of a video on the network at least [ahead] bytes are asked for
     * at once and kept, for the reads that are likely to follow.
     */
    fun read(position: Long, length: Int, ahead: Int = 0): ByteArray

    override fun close() = Unit
}

internal class FileBytes(file: File) : PreviewBytes {
    private val input = RandomAccessFile(file, "r")
    val size: Long = input.length()

    override fun read(position: Long, length: Int, ahead: Int): ByteArray {
        // A damaged file can claim any length
        if (length > MAX_READ) throw PreviewUnsupported("damaged index")
        val bytes = ByteArray(length.toLong().coerceAtMost(size - position).coerceAtLeast(0).toInt())
        input.seek(position)
        input.readFully(bytes)
        return bytes
    }

    override fun close() = input.close()

    private companion object {
        const val MAX_READ = 64 * 1024 * 1024
    }
}

/** Something that only comes from start to end, as a segment does. Nothing past what is read is waited for. */
internal class StreamBytes(private val input: InputStream) : PreviewBytes {
    private var buffer = ByteArray(64 * 1024)
    private var size = 0

    override fun read(position: Long, length: Int, ahead: Int): ByteArray {
        val end = position + length
        if (end > MAX_BYTES) throw NoKeyFrame()
        if (end > buffer.size) buffer = buffer.copyOf(maxOf(end.toInt(), buffer.size * 2))
        while (size < end) {
            val read = input.read(buffer, size, end.toInt() - size)
            if (read < 0) break
            size += read
        }
        val from = position.coerceAtMost(size.toLong()).toInt()
        return buffer.copyOfRange(from, end.toInt().coerceIn(from, maxOf(from, size)))
    }

    private companion object {
        const val MAX_BYTES = 24 * 1024 * 1024
    }
}

/** A video file on the network, asked for piece by piece. What was read last is kept, indexes are read more than once. */
internal class RangeBytes(private val fetch: (from: Long, length: Int) -> ByteArray) : PreviewBytes {
    private val kept = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, ByteArray>) = size > MAX_KEPT / BLOCK
    }

    override fun read(position: Long, length: Int, ahead: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        if (length > MAX_READ) throw PreviewUnsupported("needs $length bytes at once")
        val blocks = position / BLOCK..(position + length - 1) / BLOCK
        val found = HashMap<Long, ByteArray>()
        blocks.forEach { block -> kept[block]?.let { found[block] = it } }
        val missing = blocks.filter { it !in found }
        if (missing.isNotEmpty()) {
            val from = missing.first() * BLOCK
            val to = maxOf((missing.last() + 1) * BLOCK, (position + ahead + BLOCK - 1) / BLOCK * BLOCK)
            val bytes = fetch(from, (to - from).toInt())
            for (start in bytes.indices step BLOCK) {
                val block = bytes.copyOfRange(start, minOf(start + BLOCK, bytes.size))
                val number = from / BLOCK + start / BLOCK
                found[number] = block
                kept[number] = block
            }
        }
        val out = ByteArray(length)
        var filled = 0
        for (block in blocks) {
            val bytes = found[block] ?: break
            val skip = if (block == blocks.first) (position % BLOCK).toInt() else 0
            val count = minOf(bytes.size - skip, length - filled)
            if (count <= 0) break
            bytes.copyInto(out, filled, skip, skip + count)
            filled += count
            // The end of the file
            if (bytes.size < BLOCK) break
        }
        return if (filled == length) out else out.copyOf(filled)
    }

    private companion object {
        const val BLOCK = 16 * 1024
        const val MAX_KEPT = 4 * 1024 * 1024
        const val MAX_READ = 24 * 1024 * 1024
    }
}

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff
internal fun ByteArray.u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
internal fun ByteArray.u32(at: Int): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
internal fun ByteArray.u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)

/** A big endian number of [length] bytes */
internal fun ByteArray.number(at: Int, length: Int): Long = (at until at + length).fold(0L) { value, i -> (value shl 8) or u8(i).toLong() }
