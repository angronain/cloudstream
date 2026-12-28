package com.lagradost.cloudstream4.desktop.subtitles.inside

import com.lagradost.cloudstream4.desktop.player.preview.PreviewBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.player.preview.u16
import com.lagradost.cloudstream4.desktop.player.preview.u32
import com.lagradost.cloudstream4.desktop.player.preview.u64
import com.lagradost.cloudstream4.desktop.player.preview.u8
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_LINE
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_LINES
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_POSITION
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_TIME_MS
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader.Companion.MAX_TRACKS

/** The text subtitles (mov_text, also called tx3g) of an MP4 file. Its tables always say where every line is. */
internal class Mp4Subtitles(private val bytes: PreviewBytes) : InsideReader {
    /** One box, its content is from [body] to [end] */
    private class Box(val type: String, val body: Long, val end: Long)

    private class Tables(val timescale: Long, val startMs: Long, val boxes: Map<String, Box>)

    private val tables = HashMap<Long, Tables>()
    override val all: List<InsideTrack>

    init {
        // The movie comes after the video itself in many files
        val movie = boxes(0, MAX_POSITION).take(MAX_BOXES).firstOrNull { it.type == "moov" } ?: throw PreviewUnsupported("no movie box")
        val parts = boxes(movie.body, movie.end).take(MAX_BOXES).toList()
        if (parts.any { it.type == "mvex" }) throw PreviewUnsupported("an MP4 file in pieces")
        val movieScale = parts.firstOrNull { it.type == "mvhd" }?.let { header(it) }?.let { it.u32(if (it.u8(0) == 1) 20 else 12) } ?: 0
        val entries = parts.filter { it.type == "trak" }.take(MAX_TRACKS).map(::children)
        // The names of chapters are a text track too, but no subtitle
        val chapters = entries.mapNotNull { it["tref"]?.let(::children)?.get("chap") }.flatMap { box ->
            val ids = header(box)
            (0 until minOf(box.end - box.body, 64L).toInt() / 4).map { ids.u32(it * 4) }
        }.toSet()
        all = entries.mapNotNull { track(it, movieScale) }.filter { it.number !in chapters }
    }

    private fun track(parts: Map<String, Box>, movieScale: Long): InsideTrack? {
        val media = children(parts["mdia"] ?: return null)
        val kind = media["hdlr"]?.let { header(it) } ?: return null
        if (String(kind, 8, 4, Charsets.ISO_8859_1) !in setOf("sbtl", "text", "subt")) return null
        val samples = children(children(media["minf"] ?: return null)["stbl"] ?: return null)
        val description = samples["stsd"]?.let { header(it) } ?: return null
        val isText = String(description, 12, 4, Charsets.ISO_8859_1) == "tx3g"

        val trackHeader = parts["tkhd"]?.let { header(it) } ?: return null
        val number = trackHeader.u32(if (trackHeader.u8(0) == 1) 20 else 12)
        val mediaHeader = media["mdhd"]?.let { header(it) } ?: return null
        val at = if (mediaHeader.u8(0) == 1) 20 else 12
        val timescale = mediaHeader.u32(at).coerceAtLeast(1)
        // Three letters of five bits each, after a length that takes 8 bytes in version 1
        val packed = mediaHeader.u16(at + if (at == 20) 12 else 8)
        val language = listOf(10, 5, 0).map { (packed shr it and 31) + 0x60 }.joinToString("") { it.toChar().toString() }.takeIf { code -> code.all { it in 'a'..'z' } && code != "und" }
        val startMs = parts["edts"]?.let { children(it)["elst"] }?.let { startOf(content(it, 64 * 1024), movieScale, timescale) } ?: 0
        tables[number] = Tables(timescale, startMs, samples)
        val name = parts["udta"]?.let { children(it)["name"] }?.takeIf { it.end - it.body in 1..1024 }?.let { content(it, 1024).toString(Charsets.UTF_8).trim('\u0000', ' ') }
        return InsideTrack(number, if (isText) TextFormat.Plain else TextFormat.None, language, name?.ifEmpty { null })
    }

    /** How much later than in its tables the track starts: it can wait for the video, and leave out its own start */
    private fun startOf(edits: ByteArray, movieScale: Long, timescale: Long): Long {
        if (edits.size < 8 || movieScale <= 0) return 0
        val isLong = edits.u8(0) == 1
        val size = if (isLong) 20 else 12
        var wait = 0L
        for (i in 0 until minOf(edits.u32(4), 16)) {
            val at = 8 + i.toInt() * size
            if (at + size > edits.size) break
            val length = if (isLong) edits.u64(at) else edits.u32(at)
            val from = if (isLong) edits.u64(at + 8) else edits.u32(at + 4).toInt().toLong()
            if (from >= 0) return (wait - from.coerceAtMost(MAX_TIME_MS * 1000) * 1000 / timescale).coerceIn(-MAX_TIME_MS, MAX_TIME_MS)
            wait += length.coerceIn(0, MAX_TIME_MS * 1000) * 1000 / movieScale
        }
        return wait.coerceAtMost(MAX_TIME_MS)
    }

    override fun index(track: InsideTrack): List<LinePlace> {
        val tables = tables.getValue(track.number)
        fun table(type: String) = tables.boxes[type]?.let { content(it, MAX_TABLE) }?.also { if (it.size < 8) throw PreviewUnsupported("the $type box is cut") }

        val sizes = table("stsz") ?: throw PreviewUnsupported("no sizes")
        if (sizes.size < 12) throw PreviewUnsupported("the stsz box is cut")
        val sameSize = sizes.u32(4)
        val count = sizes.u32(8)
        if (count > MAX_LINES || sameSize == 0L && sizes.size < 12 + count * 4) throw PreviewUnsupported("$count lines")
        fun size(i: Int) = if (sameSize > 0) sameSize else sizes.u32(12 + i * 4)

        val positions = positions(count.toInt(), ::size, table("stsc"), table("co64"), table("stco"))
        val times = table("stts") ?: throw PreviewUnsupported("no times")
        val found = ArrayList<LinePlace>()
        var line = 0
        var ticks = 0L
        for (entry in 0 until minOf(times.u32(4), (times.size - 8L) / 8).toInt()) {
            val lines = times.u32(8 + entry * 8)
            val length = times.u32(12 + entry * 8)
            for (n in 0 until minOf(lines, count - line)) {
                val start = ticks * 1000 / tables.timescale + tables.startMs
                ticks += length
                val end = ticks * 1000 / tables.timescale + tables.startMs
                if (start > MAX_TIME_MS) return found
                // Two bytes are the length of a text of nothing, for the time between two lines
                val size = size(line)
                if (size in 3..MAX_LINE && positions[line] >= 0 && end > 0) found += LinePlace(start.coerceAtLeast(0), positions[line], size.toInt(), end)
                line++
            }
        }
        return found
    }

    /** Where each of [count] lines is. They are in chunks, of which one table has the places and one how many lines each has */
    private fun positions(count: Int, size: (Int) -> Long, runs: ByteArray?, long: ByteArray?, short: ByteArray?): LongArray {
        val chunks = long ?: short ?: throw PreviewUnsupported("no places")
        if (runs == null) throw PreviewUnsupported("no chunks")
        val width = if (long != null) 8 else 4
        val chunkCount = minOf(chunks.u32(4), (chunks.size - 8L) / width).toInt()
        val runCount = minOf(runs.u32(4), (runs.size - 8L) / 12).toInt()
        val positions = LongArray(count) { -1 }
        var line = 0
        for (run in 0 until runCount) {
            val from = runs.u32(8 + run * 12)
            val to = if (run + 1 < runCount) runs.u32(20 + run * 12) else chunkCount + 1L
            val each = runs.u32(12 + run * 12)
            for (chunk in maxOf(from, 1L) until minOf(to, chunkCount + 1L)) {
                val at = 8 + (chunk - 1).toInt() * width
                var position = if (long != null) chunks.u64(at) else chunks.u32(at)
                for (n in 0 until minOf(each, (count - line).toLong())) {
                    positions[line] = position.takeIf { it in 0..MAX_POSITION } ?: -1
                    position += size(line++)
                }
                if (line == count) return positions
            }
        }
        return positions
    }

    override fun lineAt(track: InsideTrack, place: LinePlace, bytes: PreviewBytes): InsideLine? {
        val data = bytes.read(place.position, place.length)
        if (data.size < place.length || data.size < 2) return null
        val length = data.u16(0)
        if (length == 0 || 2 + length > data.size) return null
        val isWide = length >= 2 && (data.u16(2) == 0xFEFF || data.u16(2) == 0xFFFE)
        val text = data.copyOfRange(2, 2 + length).toString(if (isWide) Charsets.UTF_16 else Charsets.UTF_8)
        // Text that is no UTF-8 stays as it is, see SubtitleEncoding
        if ('\uFFFD' in text) return InsideLine(place.startMs, place.endMs, data.copyOfRange(2, 2 + length))
        return InsideLine(place.startMs, place.endMs, styled(text, data, 2 + length).toByteArray())
    }

    /** With the tags SubRip has for what is bold, italic or underlined, which follows the text in a box of its own */
    private fun styled(text: String, data: ByteArray, from: Int): String {
        var at = from
        while (at + 10 <= data.size) {
            val size = data.u32(at)
            if (size < 8 || size > data.size - at) break
            if (String(data, at + 4, 4, Charsets.ISO_8859_1) != "styl") {
                at += size.toInt()
                continue
            }
            val points = text.codePoints().toArray()
            val out = StringBuilder()
            var done = 0
            for (i in 0 until minOf(data.u16(at + 8), (size.toInt() - 10) / 12)) {
                val entry = at + 10 + i * 12
                val start = data.u16(entry)
                val end = minOf(data.u16(entry + 2), points.size)
                val tags = listOf(1 to "b", 2 to "i", 4 to "u").filter { data.u8(entry + 6) and it.first != 0 }.map { it.second }
                if (tags.isEmpty() || start < done || start >= end) continue
                out.append(String(points, done, start - done))
                tags.forEach { out.append("<$it>") }
                out.append(String(points, start, end - start))
                tags.asReversed().forEach { out.append("</$it>") }
                done = end
            }
            return out.append(String(points, done, points.size - done)).toString()
        }
        return text
    }

    private fun boxes(from: Long, to: Long): Sequence<Box> = sequence {
        var position = from
        while (position in 0..to - 8) {
            val header = bytes.read(position, 16)
            if (header.size < 8) break
            val short = header.u32(0)
            val isLong = short == 1L && header.size >= 16
            val size = if (isLong) header.u64(8) else if (short == 0L) to - position else short
            if (size < (if (isLong) 16 else 8)) break
            val end = if (size > to - position) to else position + size
            yield(Box(String(header, 4, 4, Charsets.ISO_8859_1), position + if (isLong) 16 else 8, end))
            position = end
        }
    }

    private fun children(box: Box): Map<String, Box> = HashMap<String, Box>().also { found ->
        boxes(box.body, box.end).take(MAX_BOXES).forEach { found.putIfAbsent(it.type, it) }
    }

    /** The start of a box that has a few numbers in it, all of them are there with zeros for what is missing */
    private fun header(box: Box): ByteArray = bytes.read(box.body, minOf(box.end - box.body, 64L).toInt()).copyOf(64)

    private fun content(box: Box, limit: Int): ByteArray {
        val length = box.end - box.body
        if (length !in 0..limit) throw PreviewUnsupported("a ${box.type} box of $length bytes")
        return bytes.read(box.body, length.toInt()).also { if (it.size < length) throw PreviewUnsupported("the ${box.type} box is cut") }
    }

    private companion object {
        const val MAX_BOXES = 500
        const val MAX_TABLE = 4 * 1024 * 1024
    }
}
