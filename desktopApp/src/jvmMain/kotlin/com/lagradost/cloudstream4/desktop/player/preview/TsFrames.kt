package com.lagradost.cloudstream4.desktop.player.preview

import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** Takes key frames out of an MPEG transport stream, as in HLS segments and the downloads made of them */
internal class TsFrames(private val bytes: PreviewBytes) {
    /** What the stream says it carries */
    class Program(val videoPid: Int, val streamType: Int)

    class Frame(val position: Long, val pts: Long?, private val data: ByteArray, private val streamType: Int) {
        val size: Int get() = data.size
        val isKey: Boolean get() = isKeyFrame(data, CODECS.getValue(streamType))
        fun clip(): PreviewClip.Video = clipOf(data, CODECS.getValue(streamType))
    }

    var program: Program? = null
    private var programPid = -1

    /** The packets from [from] on with where they are, until the end or [to]. Damaged parts are jumped over. */
    private fun packets(from: Long, to: Long): Sequence<Pair<Long, ByteArray>> = sequence {
        var position = from
        while (position < to) {
            val data = bytes.read(position, CHUNK)
            var at = 0
            while (at + PACKET <= data.size) {
                if (data[at] != SYNC) {
                    // Some hosts hide segments behind the first bytes of an image
                    at = syncIn(data, at) ?: break
                    continue
                }
                yield(position + at to data.copyOfRange(at, at + PACKET))
                at += PACKET
            }
            if (data.size < CHUNK) break
            position += if (at + PACKET <= data.size) maxOf(at, CHUNK - 3 * PACKET) else at
        }
    }

    /** The video frames from [from] on, whole ones only unless the stream ends */
    private fun frames(from: Long, to: Long): Sequence<Frame> = sequence {
        var start = -1L
        var pts: Long? = null
        val data = ByteArrayOutputStream()
        fun frame() = Frame(start, pts, data.toByteArray(), program!!.streamType)
        for ((position, packet) in packets(from, to)) {
            val pid = packet.u16(1) and 0x1fff
            val begins = packet.u8(1) and 0x40 != 0
            val control = packet.u8(3) shr 4 and 3
            if (control and 1 == 0) continue
            var at = if (control and 2 != 0) 5 + packet.u8(4) else 4
            if (at >= PACKET) continue
            if (program == null) {
                if (begins && (pid == 0 || pid == programPid)) readTable(packet, at + 1 + packet.u8(at), pid)
                continue
            }
            if (pid != program!!.videoPid) continue
            if (begins) {
                if (start >= 0) yield(frame())
                data.reset()
                start = -1
                // The header of the packet of the video itself
                if (at + 9 > PACKET || packet.u16(at) != 0 || packet.u8(at + 2) != 1) continue
                pts = if (packet.u8(at + 7) and 0x80 != 0 && at + 14 <= PACKET) timestamp(packet, at + 9) else null
                start = position
                at += 9 + packet.u8(at + 8)
            }
            if (start >= 0 && at < PACKET) data.write(packet, at, PACKET - at)
        }
        if (start >= 0) yield(frame())
    }

    private fun readTable(packet: ByteArray, section: Int, pid: Int) {
        if (section + 12 > PACKET) return
        val end = minOf(section + 3 + (packet.u16(section + 1) and 0xfff) - 4, PACKET)
        if (pid == 0 && packet.u8(section) == 0) {
            for (at in section + 8..end - 4 step 4) if (packet.u16(at) != 0) {
                programPid = packet.u16(at + 2) and 0x1fff
                return
            }
        } else if (packet.u8(section) == 2) {
            var at = section + 12 + (packet.u16(section + 10) and 0xfff)
            while (at + 5 <= end) {
                val type = packet.u8(at)
                if (type in CODECS) {
                    program = Program(packet.u16(at + 1) and 0x1fff, type)
                    return
                }
                at += 5 + (packet.u16(at + 3) and 0xfff)
            }
            throw PreviewUnsupported("no video that can be read in the stream")
        }
    }

    fun keyFrames(from: Long, to: Long = Long.MAX_VALUE): Sequence<Frame> = frames(from, to).filter { it.isKey }

    /** The time of the first frame from [from] on */
    fun timeAt(from: Long): Long? = frames(from, from + SEARCH).firstNotNullOfOrNull { it.pts }

    fun lastTime(from: Long): Long? = frames(from, Long.MAX_VALUE).mapNotNull { it.pts }.lastOrNull()

    companion object {
        const val PACKET = 188
        private const val SYNC = 0x47.toByte()
        private const val CHUNK = 64 * PACKET
        private const val SEARCH = 4L * 1024 * 1024

        /** The kind of video by its type in the stream */
        private val CODECS = mapOf(0x01 to Codec.Mpeg2, 0x02 to Codec.Mpeg2, 0x1B to Codec.H264, 0x24 to Codec.Hevc)

        /** Where packets start in [data], null if it is not a transport stream */
        fun syncIn(data: ByteArray, from: Int = 0): Int? =
            (from until data.size - 2 * PACKET).firstOrNull { data[it] == SYNC && data[it + PACKET] == SYNC && data[it + 2 * PACKET] == SYNC }

        /** The 33 bits of a time in 90 kHz, spread over 5 bytes */
        private fun timestamp(data: ByteArray, at: Int): Long =
            (data.u8(at).toLong() shr 1 and 7 shl 30) or (data.u16(at + 1).toLong() shr 1 shl 15) or (data.u16(at + 3).toLong() shr 1)
    }
}

internal enum class Codec { Mpeg2, H264, Hevc }

/** The parts of a frame of H.264 or HEVC, which are divided by start codes: where each starts and ends */
private fun units(data: ByteArray): Sequence<IntRange> = sequence {
    var start = -1
    var at = 0
    while (at + 2 < data.size) {
        when {
            data.u8(at + 2) > 1 -> at += 3
            data[at].toInt() == 0 && data[at + 1].toInt() == 0 && data[at + 2].toInt() == 1 -> {
                if (start >= 0) yield(start until at)
                at += 3
                start = at
            }
            else -> at++
        }
    }
    if (start in 0 until data.size) yield(start until data.size)
}

private fun Codec.typeOf(unit: Int) = if (this == Codec.H264) unit and 0x1f else unit shr 1 and 0x3f

/** If the frame can be decoded alone, with the headers it comes with */
internal fun isKeyFrame(data: ByteArray, codec: Codec): Boolean {
    if (codec == Codec.Mpeg2) return units(data).firstOrNull()?.let { data.u8(it.first) == 0xB3 } == true
    var headers = false
    for (unit in units(data)) {
        val type = codec.typeOf(data.u8(unit.first))
        if (codec == Codec.H264) when (type) {
            7 -> headers = true
            // Streams with open groups start them with an ordinary frame after the headers
            1, 2, 5 -> return headers
        } else when (type) {
            33 -> headers = true
            in 16..21 -> return headers
            in 0..9 -> return false
        }
    }
    return false
}

/**
 * What VLC gets to decode a key frame of a transport stream. Matroska wants the headers of the video apart and the length
 * of each part in front of it. VLC does not show every frame that is alone in a plain stream.
 */
internal fun clipOf(data: ByteArray, codec: Codec): PreviewClip.Video {
    if (codec == Codec.Mpeg2) return PreviewClip.Video(matroskaFile("V_MPEG2", null, 0, 0, data))
    fun number(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
    val headerTypes = if (codec == Codec.H264) listOf(7, 8) else listOf(32, 33, 34)
    val headers = headerTypes.associateWith { ArrayList<ByteArray>() }
    val frame = ByteArrayOutputStream(data.size + 64)
    for (unit in units(data)) {
        // Zeros at the end are filling
        val end = (unit.last downTo unit.first).firstOrNull { data[it].toInt() != 0 }?.plus(1) ?: continue
        val header = headers[codec.typeOf(data.u8(unit.first))]
        if (header != null) header += data.copyOfRange(unit.first, end) else {
            frame.write(number(end - unit.first shr 16) + number(end - unit.first))
            frame.write(data, unit.first, end - unit.first)
        }
    }
    val settings = ByteArrayOutputStream()
    if (codec == Codec.H264) {
        val (sequence, picture) = headerTypes.map { headers.getValue(it) }
        val first = sequence.firstOrNull()?.takeIf { it.size > 3 } ?: throw NoKeyFrame()
        // The profile and level, then lengths of 4 bytes
        settings.write(byteArrayOf(1, first[1], first[2], first[3], 0xff.toByte(), (0xe0 or sequence.size).toByte()))
        sequence.forEach { settings.write(number(it.size) + it) }
        settings.write(picture.size)
        picture.forEach { settings.write(number(it.size) + it) }
    } else {
        val sequence = headers.getValue(33).firstOrNull()?.takeIf { it.size > 15 } ?: throw NoKeyFrame()
        settings.write(1)
        // The profile and level
        settings.write(sequence, 3, 12)
        // Nothing is said about the kind of picture, the headers do. Then lengths of 4 bytes.
        settings.write(byteArrayOf(0xf0.toByte(), 0, 0xfc.toByte(), 0xfd.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0, 0, 0x0f, 3))
        headerTypes.forEach { type ->
            settings.write(0x80 or type)
            settings.write(number(headers.getValue(type).size))
            headers.getValue(type).forEach { settings.write(number(it.size) + it) }
        }
    }
    val name = if (codec == Codec.H264) "V_MPEG4/ISO/AVC" else "V_MPEGH/ISO/HEVC"
    return PreviewClip.Video(matroskaFile(name, settings.toByteArray(), 0, 0, frame.toByteArray()))
}

/**
 * Pictures of a transport stream on this computer. It has no index, so the place is searched for by the times in the stream,
 * or guessed from the size when those do not run from start to end, as in a video joined from several.
 */
internal class TsFile(private val bytes: PreviewBytes, private val size: Long, private val lengthMs: Long) : PreviewSource {
    private val frames = TsFrames(bytes)
    private val firstTime: Long?

    init {
        // Finds the program too
        firstTime = frames.timeAt(0)
        if (frames.program == null) throw PreviewUnsupported("no video in the stream")
    }

    private val hasTimes: Boolean = firstTime != null &&
        frames.lastTime((size - TAIL).coerceAtLeast(0) / TsFrames.PACKET * TsFrames.PACKET)?.let { abs(msOf(it) - lengthMs) < maxOf(lengthMs / 20, 3_000) } == true

    private fun msOf(time: Long): Long = (time - firstTime!! and 0x1FFFFFFFFL) / 90

    private fun aligned(position: Long) = position.coerceIn(0, size) / TsFrames.PACKET * TsFrames.PACKET

    /** Just before the frame at [timeMs] */
    private fun positionOf(timeMs: Long): Long {
        if (!hasTimes) return aligned((size.toDouble() * timeMs / lengthMs).toLong())
        var low = 0L
        var high = size
        while (high - low > 256 * 1024) {
            val middle = aligned((low + high) / 2)
            // Frames shown before the first one that is sent have a time before it
            val time = frames.timeAt(middle)?.let(::msOf)
            if (time != null && (time <= timeMs || time > lengthMs * 2 + 60_000)) low = middle else high = middle
        }
        return low
    }

    override fun spotAt(timeMs: Long): PreviewSpot {
        // Further back near the end, where no other key frame may follow
        val frame = frameAt(timeMs, BEFORE_MS) ?: frameAt(timeMs, 6 * BEFORE_MS) ?: throw NoKeyFrame()
        return PreviewSpot(frame.position) { frame.clip() }
    }

    private fun frameAt(timeMs: Long, beforeMs: Long): TsFrames.Frame? {
        val from = positionOf((timeMs - beforeMs).coerceAtLeast(0))
        var best: TsFrames.Frame? = null
        for (frame in frames.keyFrames(from, from + MAX_SEARCH)) {
            val time = frame.pts?.takeIf { hasTimes }?.let(::msOf)
            val previous = best?.pts?.let(::msOf)
            if (time != null && previous != null && abs(time - timeMs) > abs(previous - timeMs)) break
            best = frame
            if (time == null || time >= timeMs) break
        }
        return best
    }

    override fun close() = bytes.close()

    private companion object {
        const val TAIL = 4L * 1024 * 1024
        const val BEFORE_MS = 5_000L
        const val MAX_SEARCH = 64L * 1024 * 1024
    }
}
