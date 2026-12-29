package com.lagradost.cloudstream4.desktop.subtitles.inside

import com.lagradost.cloudstream4.desktop.player.preview.PreviewBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.player.preview.number
import com.lagradost.cloudstream4.desktop.player.preview.u16
import com.lagradost.cloudstream4.desktop.player.preview.u8
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_LINE
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_LINES
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_POSITION
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_TIME_MS
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_TRACKS
import java.util.zip.Inflater

/**
 * The SubRip, ASS and WebVTT subtitles of a Matroska file. The index (the cues) of nearly all files lists every line of
 * them with its time and place, mkvmerge and FFmpeg both write that. Others are read from cluster to cluster.
 */
internal class MkvSubtitles(private val bytes: PreviewBytes) : InsideReader {
    /** The content is from [body] to [end], which is [MAX_POSITION] when the file does not say it */
    private class Element(val id: Long, val body: Long, val end: Long) {
        val size get() = end - body
    }

    /** What was done to the lines of a track to make them smaller */
    private class Packing(val isZlib: Boolean, val prefix: ByteArray)

    private var timeScale = 1_000_000L
    private val segmentStart: Long
    private val packings = HashMap<Long, Packing>()
    private val places = HashMap<Long, ArrayList<LinePlace>>()

    /** Tracks with lines whose place is not told exactly */
    private val vague = HashSet<Long>()

    /** Time and place of the clusters in the index, of any track */
    private val clusters: List<LongArray>
    override val all: List<InsideTrack>

    /** How long the size of a cluster is written, the same all over a file */
    private var sizeLength = 8

    init {
        val segment = elements(bytes, 0, MAX_POSITION, HEAD).take(4).firstOrNull { it.id == SEGMENT } ?: throw PreviewUnsupported("no segment")
        segmentStart = segment.body
        val found = HashMap<Long, Element>()
        val listed = HashMap<Long, Long>()
        fun list(head: Element) = elements(bytes, head.body, head.end).take(MAX_TRACKS).filter { it.id == SEEK }.forEach { seek ->
            val parts = numbers(seek)
            val at = parts[SEEK_POSITION] ?: return@forEach
            if (at in 0..MAX_POSITION) parts[SEEK_ID]?.let { listed.putIfAbsent(it, segmentStart + at) }
        }
        for (element in elements(bytes, segment.body, segment.end, HEAD).take(MAX_TRACKS)) {
            if (element.id == CLUSTER) break
            found[element.id] = element
            if (element.id == SEEK_HEAD) list(element)
            if (INFO in found && TRACKS in found && (CUES in found || CUES in listed)) break
        }
        fun section(id: Long): Element? = found[id] ?: listed[id]?.let { at -> elements(bytes, at, segment.end, HEAD).firstOrNull()?.takeIf { it.id == id } }

        section(INFO)?.let { info -> numbers(info)[TIME_SCALE]?.let { timeScale = it.coerceIn(1, 1_000_000_000) } }
        val entries = section(TRACKS) ?: throw PreviewUnsupported("no tracks")
        all = elements(bytes, entries.body, entries.end).filter { it.id == TRACK_ENTRY }.take(MAX_TRACKS).mapNotNull(::track).toList()
        clusters = if (tracks.isEmpty()) emptyList() else section(CUES)?.let { readCues(content(it, MAX_INDEX)) }.orEmpty()
    }

    private fun track(entry: Element): InsideTrack? {
        val parts = HashMap<Long, Element>()
        for (part in elements(bytes, entry.body, entry.end).take(MAX_PARTS)) parts.putIfAbsent(part.id, part)
        fun value(id: Long) = parts[id]?.let { number(it) }
        fun text(id: Long) = parts[id]?.takeIf { it.size in 1..1024 }?.let { content(it, 1024).toString(Charsets.UTF_8).trimEnd('\u0000').trim() }?.ifEmpty { null }
        if (value(TRACK_TYPE) != SUBTITLE) return null
        val number = value(TRACK_NUMBER)?.takeIf { it > 0 } ?: return null
        var format = when (text(CODEC_ID)) {
            "S_TEXT/UTF8", "S_TEXT/ASCII" -> TextFormat.Plain
            "S_TEXT/WEBVTT" -> TextFormat.WebVtt
            "S_TEXT/ASS", "S_ASS" -> TextFormat.Ass
            "S_TEXT/SSA", "S_SSA" -> TextFormat.Ssa
            else -> TextFormat.None
        }
        parts[ENCODINGS]?.let { encodings -> packing(encodings)?.let { packings[number] = it } ?: run { format = TextFormat.None } }
        // What is not said is English, says the format
        return InsideTrack(
            number, format, text(LANGUAGE_TAG) ?: text(LANGUAGE) ?: "eng", text(NAME), isForced = value(FORCED) == 1L,
            header = parts[CODEC_PRIVATE]?.takeIf { it.size in 1..MAX_HEADER }?.let { content(it, MAX_HEADER) } ?: ByteArray(0),
        )
    }

    /** Null when it is encrypted, packed in a way nobody uses, or several times */
    private fun packing(encodings: Element): Packing? {
        val encoding = elements(bytes, encodings.body, encodings.end).take(3).filter { it.id == ENCODING }.toList().singleOrNull() ?: return null
        val parts = elements(bytes, encoding.body, encoding.end).take(MAX_PARTS).toList()
        if (parts.any { it.id == ENCODING_TYPE && number(it) != 0L }) return null
        // Only the header of the track is packed
        if (parts.any { it.id == ENCODING_SCOPE && number(it) and 1L == 0L }) return Packing(false, ByteArray(0))
        val how = parts.firstOrNull { it.id == COMPRESSION }?.let { elements(bytes, it.body, it.end).take(MAX_PARTS).toList() }.orEmpty()
        return when (how.firstOrNull { it.id == ALGORITHM }?.let(::number) ?: 0L) {
            0L -> Packing(true, ByteArray(0))
            3L -> Packing(false, how.firstOrNull { it.id == ALGORITHM_SETTINGS }?.let { content(it, 1024) } ?: ByteArray(0))
            else -> null
        }
    }

    /** Fills [places], and returns where clusters start */
    private fun readCues(cues: ByteArray): List<LongArray> {
        val here = Here(cues)
        val wanted = tracks.mapTo(HashSet()) { it.number }
        val starts = ArrayList<LongArray>()
        for (point in elements(here, 0, cues.size.toLong()).filter { it.id == CUE_POINT }) {
            val parts = elements(here, point.body, point.end).take(MAX_TRACKS * 4).toList()
            val time = toMs(parts.firstOrNull { it.id == CUE_TIME }?.let { number(it, here) } ?: continue) ?: continue
            for (positions in parts.filter { it.id == CUE_POSITIONS }) {
                val values = numbers(positions, here)
                val cluster = values[CUE_CLUSTER]?.takeIf { it in 0..MAX_POSITION }?.let { segmentStart + it } ?: continue
                if (starts.lastOrNull()?.get(1) != cluster) starts += longArrayOf(time, cluster)
                val track = values[CUE_TRACK]?.takeIf { it in wanted } ?: continue
                val offset = values[CUE_OFFSET]?.takeIf { it in 0..MAX_POSITION }
                if (offset == null) {
                    vague += track
                    continue
                }
                val list = places.getOrPut(track, ::ArrayList)
                if (list.size >= MAX_LINES) throw PreviewUnsupported("too many lines")
                // The size of the cluster is written in one to eight bytes, which is only seen there
                list += LinePlace(time, cluster + 5 + offset, FIRST_READ, values[CUE_DURATION]?.let(::toMs)?.let { time + it })
            }
        }
        return starts.sortedBy { it[0] }
    }

    override fun index(track: InsideTrack): List<LinePlace>? = places[track.number].takeIf { track.number !in vague }?.sortedBy { it.startMs }

    override fun lineAt(track: InsideTrack, place: LinePlace, bytes: PreviewBytes): InsideLine? {
        for (length in listOf(sizeLength) + (1..8)) {
            val group = elements(bytes, place.position + length - 1, MAX_POSITION).firstOrNull()?.takeIf { it.id == BLOCK_GROUP || it.id == SIMPLE_BLOCK } ?: continue
            if (group.size !in 4..MAX_LINE) continue
            val (block, duration) = block(group, track.number, bytes) ?: continue
            sizeLength = length
            val text = text(track, block, bytes) ?: return null
            return InsideLine(place.startMs, place.endMs ?: duration?.let { place.startMs + it }, text)
        }
        return null
    }

    /** The block of [group] when it is one of track [number], with how long it is shown */
    private fun block(group: Element, number: Long, bytes: PreviewBytes): Pair<Element, Long?>? {
        fun isOfTrack(block: Element) = vint(bytes.read(block.body, 8), 0)?.first == number
        if (group.id == SIMPLE_BLOCK) return (group to null).takeIf { isOfTrack(group) }
        val parts = ArrayList<Element>()
        for (part in elements(bytes, group.body, group.end).take(MAX_PARTS)) {
            // Those of the video are left at once
            if (part.id == BLOCK && !isOfTrack(part)) return null
            parts += part
        }
        val block = parts.firstOrNull { it.id == BLOCK } ?: return null
        return block to parts.firstOrNull { it.id == BLOCK_DURATION }?.let { toMs(number(it, bytes)) }
    }

    /** The text in [block], unpacked. Null when it is too long, damaged, or several in one, which is not done with subtitles. */
    private fun text(track: InsideTrack, block: Element, bytes: PreviewBytes): ByteArray? {
        if (block.size !in 4..MAX_LINE) return null
        val data = bytes.read(block.body, block.size.toInt())
        if (data.size < block.size) return null
        val header = (vint(data, 0) ?: return null).second + 3
        if (header > data.size || data.u8(header - 1) and 0x06 != 0) return null
        val text = data.copyOfRange(header, data.size)
        val packing = packings[track.number] ?: return text
        return if (packing.isZlib) inflated(text) else packing.prefix + text
    }

    override fun startFor(timeMs: Long): Long? {
        // Some of what is shown now started a little earlier
        val before = (timeMs - 10_000).coerceAtLeast(0)
        // Without any index there is only the start, and no way to a place later on but through all of the film
        return clusters.lastOrNull { it[0] <= before }?.get(1) ?: segmentStart.takeIf { before < 60_000 || clusters.isNotEmpty() }
    }

    override fun follow(track: InsideTrack, position: Long, bytes: PreviewBytes, goesOn: (timeMs: Long) -> Boolean, onLine: (InsideLine) -> Unit): Long? {
        var at = position
        var clusterTime = 0L
        // Every step goes on by two bytes at least, no size can send it back
        for (step in 0 until MAX_STEPS) {
            val element = elements(bytes, at, MAX_POSITION).firstOrNull() ?: return null
            when (element.id) {
                CLUSTER -> {
                    if (!goesOn(toMs(clusterTime) ?: 0)) return at
                    at = element.body
                    continue
                }
                CLUSTER_TIME -> clusterTime = number(element, bytes)
                SIMPLE_BLOCK, BLOCK_GROUP -> block(element, track.number, bytes)?.let { (block, duration) ->
                    val header = bytes.read(block.body, 12)
                    val length = vint(header, 0)?.second ?: return@let
                    if (header.size < length + 2) return@let
                    val start = toMs(clusterTime + header.u16(length).toShort()) ?: return@let
                    text(track, block, bytes)?.let { onLine(InsideLine(start, duration?.let { start + it }, it)) }
                }
            }
            // Of what is in no cluster only live videos do not say the size
            if (element.end >= MAX_POSITION) return null
            at = element.end
        }
        return null
    }

    private fun toMs(ticks: Long): Long? =
        if (ticks !in 0..Long.MAX_VALUE / timeScale) null else (ticks * timeScale / 1_000_000).takeIf { it <= MAX_TIME_MS }

    private fun content(element: Element, limit: Int, from: PreviewBytes = bytes): ByteArray {
        if (element.size !in 0..limit) throw PreviewUnsupported("an element of ${element.size} bytes")
        return from.read(element.body, element.size.toInt()).also { if (it.size < element.size) throw PreviewUnsupported("the file is cut") }
    }

    private fun number(element: Element, from: PreviewBytes = bytes): Long =
        if (element.size !in 0..8) -1 else content(element, 8, from).let { it.number(0, it.size) }

    /** The numbers right in [element] */
    private fun numbers(element: Element, from: PreviewBytes = bytes): Map<Long, Long> =
        elements(from, element.body, element.end).take(MAX_PARTS).filter { it.size <= 8 }.associate { it.id to number(it, from) }

    /** Bytes that are here already */
    private class Here(private val data: ByteArray) : PreviewBytes {
        override fun read(position: Long, length: Int, ahead: Int): ByteArray {
            val from = position.coerceIn(0, data.size.toLong()).toInt()
            return data.copyOfRange(from, minOf(from.toLong() + length, data.size.toLong()).toInt())
        }
    }

    private companion object {
        const val SEGMENT = 0x18538067L
        const val SEEK_HEAD = 0x114D9B74L
        const val SEEK = 0x4DBBL
        const val SEEK_ID = 0x53ABL
        const val SEEK_POSITION = 0x53ACL
        const val INFO = 0x1549A966L
        const val TIME_SCALE = 0x2AD7B1L
        const val TRACKS = 0x1654AE6BL
        const val TRACK_ENTRY = 0xAEL
        const val TRACK_NUMBER = 0xD7L
        const val TRACK_TYPE = 0x83L
        const val SUBTITLE = 0x11L
        const val FORCED = 0x55AAL
        const val NAME = 0x536EL
        const val LANGUAGE = 0x22B59CL
        const val LANGUAGE_TAG = 0x22B59DL
        const val CODEC_ID = 0x86L
        const val CODEC_PRIVATE = 0x63A2L
        const val ENCODINGS = 0x6D80L
        const val ENCODING = 0x6240L
        const val ENCODING_SCOPE = 0x5032L
        const val ENCODING_TYPE = 0x5033L
        const val COMPRESSION = 0x5034L
        const val ALGORITHM = 0x4254L
        const val ALGORITHM_SETTINGS = 0x4255L
        const val CUES = 0x1C53BB6BL
        const val CUE_POINT = 0xBBL
        const val CUE_TIME = 0xB3L
        const val CUE_POSITIONS = 0xB7L
        const val CUE_TRACK = 0xF7L
        const val CUE_CLUSTER = 0xF1L
        const val CUE_OFFSET = 0xF0L
        const val CUE_DURATION = 0xB2L
        const val CLUSTER = 0x1F43B675L
        const val CLUSTER_TIME = 0xE7L
        const val SIMPLE_BLOCK = 0xA3L
        const val BLOCK_GROUP = 0xA0L
        const val BLOCK = 0xA1L
        const val BLOCK_DURATION = 0x9BL

        const val HEAD = 64 * 1024
        const val MAX_INDEX = 20 * 1024 * 1024
        const val MAX_HEADER = 4 * 1024 * 1024
        const val MAX_PARTS = 100
        const val MAX_STEPS = 50_000_000

        /** Longer than nearly all lines, so one request is enough for each */
        const val FIRST_READ = 4 * 1024

        /** A number whose length is in its first bits, and that length. [keepMarker] for ids, which are written with it. */
        fun vint(data: ByteArray, at: Int, keepMarker: Boolean = false): Pair<Long, Int>? {
            if (at >= data.size || data.u8(at) == 0) return null
            val length = data.u8(at).countLeadingZeroBits() - 23
            if (at + length > data.size) return null
            val value = data.number(at, length)
            val ones = (1L shl 7 * length) - 1
            // All ones is a size that is not known
            return (if (keepMarker) value else if (value and ones == ones) -1L else value and ones) to length
        }

        fun elements(bytes: PreviewBytes, from: Long, to: Long, ahead: Int = 0): Sequence<Element> = sequence {
            var position = from
            while (position in 0 until to) {
                val header = bytes.read(position, 12, ahead)
                val (id, idLength) = vint(header, 0, keepMarker = true) ?: break
                val (size, sizeLength) = vint(header, idLength) ?: break
                val body = position + idLength + sizeLength
                // Never past what it is in
                val end = if (size < 0 || size > to - body) to else body + size
                if (end < body) break
                yield(Element(id, body, end))
                position = end
            }
        }

        /** Null when it is damaged or gets longer than any line, which a few bytes can be made to do */
        fun inflated(data: ByteArray): ByteArray? {
            val inflater = Inflater()
            try {
                inflater.setInput(data)
                var out = ByteArray(maxOf(256, data.size * 3))
                var size = 0
                while (!inflater.finished()) {
                    if (size == out.size) out = if (size >= MAX_LINE) return null else out.copyOf(size * 2)
                    val count = inflater.inflate(out, size, out.size - size)
                    if (count == 0 && !inflater.finished()) return null
                    size += count
                }
                return out.copyOf(size)
            } catch (_: java.util.zip.DataFormatException) {
                return null
            } finally {
                inflater.end()
            }
        }
    }
}
