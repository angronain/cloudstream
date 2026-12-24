package com.lagradost.cloudstream4.desktop.player.preview

import java.io.ByteArrayOutputStream

private const val EBML = 0x1A45DFA3L
private const val DOC_TYPE = 0x4282L
private const val DOC_TYPE_VERSION = 0x4287L
private const val DOC_TYPE_READ_VERSION = 0x4285L
private const val SEGMENT = 0x18538067L
private const val SEEK_HEAD = 0x114D9B74L
private const val SEEK = 0x4DBBL
private const val SEEK_ID = 0x53ABL
private const val SEEK_POSITION = 0x53ACL
private const val INFO = 0x1549A966L
private const val TIME_SCALE = 0x2AD7B1L
private const val TRACKS = 0x1654AE6BL
private const val TRACK_ENTRY = 0xAEL
private const val TRACK_NUMBER = 0xD7L
private const val TRACK_TYPE = 0x83L
private const val CUES = 0x1C53BB6BL
private const val CUE_POINT = 0xBBL
private const val CUE_TIME = 0xB3L
private const val CUE_POSITIONS = 0xB7L
private const val CUE_TRACK = 0xF7L
private const val CUE_CLUSTER = 0xF1L
private const val CUE_OFFSET = 0xF0L
private const val CLUSTER = 0x1F43B675L
private const val CLUSTER_TIME = 0xE7L
private const val SIMPLE_BLOCK = 0xA3L
private const val BLOCK_GROUP = 0xA0L
private const val BLOCK = 0xA1L
private const val REFERENCE = 0xFBL
private const val TRACK_UID = 0x73C5L
private const val CODEC_ID = 0x86L
private const val CODEC_PRIVATE = 0x63A2L
private const val VIDEO = 0xE0L
private const val PIXEL_WIDTH = 0xB0L
private const val PIXEL_HEIGHT = 0xBAL

private fun element(id: Long, vararg contents: ByteArray) = ByteArrayOutputStream().apply {
    for (i in (63 - id.countLeadingZeroBits()) / 8 downTo 0) write((id shr (8 * i)).toInt())
    // Always the longest way to write the size
    write(1)
    val size = contents.sumOf { it.size.toLong() }
    for (i in 6 downTo 0) write((size shr (8 * i)).toInt())
    contents.forEach { write(it) }
}.toByteArray()

/** A Matroska file of nothing but the frame [data] of [track], the content of its entry in the original file */
internal fun matroskaFile(track: ByteArray, trackNumber: Long, data: ByteArray): ByteArray {
    val number = byteArrayOf((0x40 or (trackNumber shr 8).toInt()).toByte(), trackNumber.toByte())
    // The time in the cluster, then the flag for a key frame
    val block = element(SIMPLE_BLOCK, number, byteArrayOf(0, 0, 0x80.toByte()), data)
    return element(EBML, element(DOC_TYPE, "matroska".toByteArray()), element(DOC_TYPE_VERSION, byteArrayOf(4)), element(DOC_TYPE_READ_VERSION, byteArrayOf(2))) +
        element(
            SEGMENT,
            element(INFO, element(TIME_SCALE, byteArrayOf(0x0F, 0x42, 0x40))),
            element(TRACKS, element(TRACK_ENTRY, track)),
            element(CLUSTER, element(CLUSTER_TIME, byteArrayOf(0)), block),
        )
}

/** The same for a frame from another kind of file, [settings] are what the decoder has to know first */
internal fun matroskaFile(codec: String, settings: ByteArray?, width: Int, height: Int, data: ByteArray): ByteArray {
    fun number(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
    val track = listOfNotNull(
        element(TRACK_NUMBER, number(1)), element(TRACK_UID, number(1)), element(TRACK_TYPE, byteArrayOf(1)), element(CODEC_ID, codec.toByteArray()),
        settings?.let { element(CODEC_PRIVATE, it) },
        element(VIDEO, element(PIXEL_WIDTH, number(width)), element(PIXEL_HEIGHT, number(height))),
    ).reduce(ByteArray::plus)
    return matroskaFile(track, 1, data)
}

/** Pictures of a Matroska or WebM file, from the key frames its index (the cues) lists */
internal class MkvFrames(private val bytes: PreviewBytes) : PreviewSource {
    /** The content is from [body] to [end], which is [Long.MAX_VALUE] when a stream did not say it */
    private class Element(val id: Long, val start: Long, val body: Long, val end: Long)

    private val segmentStart: Long
    private var timeScale = 1_000_000L
    /** The track as it is in the file, all VLC needs to decode a frame of it */
    private val track: ByteArray
    private val trackNumber: Long
    private val times: LongArray
    /** Where the cluster of each key frame is, and where in it when the file says so */
    private val clusters: LongArray
    private val offsets: LongArray
    /** What the last frame took, the next one is asked for in one go */
    private var expected = 128 * 1024

    init {
        val segment = elements(0, Long.MAX_VALUE, HEAD).take(4).firstOrNull { it.id == SEGMENT } ?: throw PreviewUnsupported("no segment")
        segmentStart = segment.body
        val places = HashMap<Long, Long>()
        val found = HashMap<Long, Element>()
        for (element in elements(segment.body, segment.end, HEAD)) {
            if (element.id == CLUSTER) break
            found[element.id] = element
            if (element.id == SEEK_HEAD) children(element).filter { it.id == SEEK }.forEach { seek ->
                val parts = children(seek).associate { it.id to number(it) }
                parts[SEEK_ID]?.let { places[it] = segmentStart + (parts[SEEK_POSITION] ?: return@let) }
            }
            if (found.keys.containsAll(listOf(INFO, TRACKS)) && (CUES in found || CUES in places)) break
        }
        fun section(id: Long): Element? = found[id] ?: places[id]?.let { at -> elements(at, segment.end, HEAD).firstOrNull()?.takeIf { it.id == id } }

        section(INFO)?.let { info -> children(info).firstOrNull { it.id == TIME_SCALE }?.let { timeScale = number(it).coerceAtLeast(1) } }
        val video = section(TRACKS)?.let { tracks ->
            children(tracks).firstOrNull { entry -> entry.id == TRACK_ENTRY && children(entry).any { it.id == TRACK_TYPE && number(it) == 1L } }
        } ?: throw PreviewUnsupported("no video track")
        track = content(video)
        trackNumber = children(video).firstOrNull { it.id == TRACK_NUMBER }?.let(::number) ?: 1

        val cues = section(CUES)?.let(::content) ?: throw PreviewUnsupported("no index")
        val index = keyFrames(cues)
        if (index.isEmpty()) throw PreviewUnsupported("an empty index")
        times = LongArray(index.size) { index[it][0] }
        clusters = LongArray(index.size) { index[it][1] }
        offsets = LongArray(index.size) { index[it][2] }
    }

    /** Time, cluster and place in the cluster of the video frames in the index */
    private fun keyFrames(cues: ByteArray): List<LongArray> {
        val list = RangeOf(cues)
        return list.elements(0, cues.size.toLong()).filter { it.id == CUE_POINT }.flatMap { point ->
            val parts = list.elements(point.body, point.end).toList()
            val time = parts.firstOrNull { it.id == CUE_TIME }?.let(list::number) ?: return@flatMap emptyList()
            parts.filter { it.id == CUE_POSITIONS }.mapNotNull { positions ->
                val values = list.elements(positions.body, positions.end).associate { it.id to list.number(it) }
                if (values[CUE_TRACK] != trackNumber) return@mapNotNull null
                longArrayOf(time * timeScale / 1_000_000, segmentStart + (values[CUE_CLUSTER] ?: return@mapNotNull null), values[CUE_OFFSET] ?: 0)
            }
        }.sortedBy { it[0] }.toList()
    }

    /** The same reading, over bytes that are already here: an index has thousands of elements */
    private class RangeOf(private val data: ByteArray) {
        fun elements(from: Long, to: Long): Sequence<Element> = elementsOf(from, to) { at, length ->
            data.copyOfRange(at.toInt().coerceAtMost(data.size), (at.toInt() + length).coerceAtMost(data.size))
        }

        fun number(element: Element) = data.number(element.body.toInt(), (element.end - element.body).toInt().coerceIn(0, 8))
    }

    private fun elements(from: Long, to: Long, ahead: Int = 0) = elementsOf(from, to) { at, length -> bytes.read(at, length, ahead) }
    private fun children(element: Element) = elements(element.body, element.end)

    private fun content(element: Element): ByteArray {
        val length = element.end - element.body
        if (length !in 0..MAX_CONTENT) throw PreviewUnsupported("an element of $length bytes")
        return bytes.read(element.body, length.toInt()).also { if (it.size < length) throw PreviewUnsupported("the file is cut") }
    }

    private fun number(element: Element): Long = content(element).let { it.number(0, it.size.coerceAtMost(8)) }

    override fun spotAt(timeMs: Long): PreviewSpot {
        val i = closest(times, timeMs)
        return PreviewSpot(clusters[i] + offsets[i]) { PreviewClip.Video(matroskaFile(track, trackNumber, frameIn(i))) }
    }

    /** The first key frame at or after what the index points at */
    private fun frameIn(index: Int): ByteArray {
        // The frame usually is so close to the start of its cluster that one request gets both
        val ahead = if (offsets[index] < 256 * 1024) offsets[index].toInt() + expected else 0
        val cluster = elements(clusters[index], Long.MAX_VALUE, ahead).firstOrNull()?.takeIf { it.id == CLUSTER }
            ?: throw PreviewUnsupported("the index is wrong")
        for (element in elements(cluster.body + offsets[index], cluster.end, expected).take(2000)) {
            val block = when (element.id) {
                SIMPLE_BLOCK -> element
                // Frames in a group are key frames when they refer to no other
                BLOCK_GROUP -> children(element).toList().let { parts -> parts.firstOrNull { it.id == BLOCK }?.takeIf { parts.none { it.id == REFERENCE } } }
                CLUSTER -> break
                else -> null
            } ?: continue
            val header = bytes.read(block.body, 12)
            val (number, length) = vint(header, 0) ?: break
            if (number != trackNumber || element.id == SIMPLE_BLOCK && header.u8(length + 2) and 0x80 == 0) continue
            val frame = content(Element(block.id, block.start, block.body + length + 3, block.end))
            expected = (frame.size + frame.size / 4).coerceIn(64 * 1024, 2 * 1024 * 1024)
            return frame
        }
        throw NoKeyFrame()
    }

    override fun close() = bytes.close()

    private companion object {
        const val HEAD = 64 * 1024
        const val MAX_CONTENT = 24L * 1024 * 1024

        /** A number whose length is in its first bits, and that length. [keepMarker] for ids, which are written with it. */
        fun vint(data: ByteArray, at: Int, keepMarker: Boolean = false): Pair<Long, Int>? {
            if (at >= data.size || data.u8(at) == 0) return null
            val length = data.u8(at).countLeadingZeroBits() - 23
            if (at + length > data.size) return null
            val value = data.number(at, length)
            val bits = 7 * length
            return when {
                keepMarker -> value
                // All ones is a size that is not known
                value and ((1L shl bits) - 1) == (1L shl bits) - 1 -> -1L
                else -> value and ((1L shl bits) - 1)
            } to length
        }

        fun elementsOf(from: Long, to: Long, read: (Long, Int) -> ByteArray): Sequence<Element> = sequence {
            var position = from
            while (position < to) {
                val header = read(position, 12)
                val (id, idLength) = vint(header, 0, keepMarker = true) ?: break
                val (size, sizeLength) = vint(header, idLength) ?: break
                val body = position + idLength + sizeLength
                val end = if (size < 0) to else body + size
                yield(Element(id, position, body, end))
                position = end
            }
        }
    }
}
