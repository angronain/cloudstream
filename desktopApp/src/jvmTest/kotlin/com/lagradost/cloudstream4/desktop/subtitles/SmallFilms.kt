package com.lagradost.cloudstream4.desktop.subtitles

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

private fun number(value: Long, length: Int) = ByteArray(length) { (value shr 8 * (length - 1 - it)).toByte() }

private fun join(parts: List<ByteArray>) = ByteArrayOutputStream().also { out -> parts.forEach(out::write) }.toByteArray()
private fun join(vararg parts: ByteArray) = join(parts.toList())

internal class FilmLine(val startMs: Long, val endMs: Long?, val text: ByteArray) {
    constructor(startMs: Long, endMs: Long?, text: String) : this(startMs, endMs, text.toByteArray())
}

/** Matroska files of a few hundred bytes, with a "video" of zeros in between */
internal object SmallMkv {
    class Track(val number: Int, val codec: String, val lines: List<FilmLine>, val language: String? = "eng", val header: String = "", val packing: ByteArray? = null, val pack: (ByteArray) -> ByteArray = { it })

    fun el(id: Long, body: ByteArray, sizeLength: Int = 8): ByteArray {
        val idLength = (1..4).first { id < 1L shl 8 * it }
        return join(number(id, idLength), number((1L shl 7 * sizeLength) or body.size.toLong(), sizeLength), body)
    }

    private fun el(id: Long, value: Long) = el(id, number(value, 8), 1)
    private fun el(id: Long, text: String) = el(id, text.toByteArray(), 2)

    fun zlib(data: ByteArray): ByteArray = Deflater().run {
        setInput(data)
        finish()
        val out = ByteArray(data.size + 100)
        out.copyOf(deflate(out)).also { end() }
    }

    val zlibPacking = el(0x6D80, el(0x6240, el(0x5034, el(0x4254, 0), 1), 1), 1)
    fun prefixPacking(prefix: ByteArray) = el(0x6D80, el(0x6240, el(0x5034, join(el(0x4254, 3), el(0x4255, prefix, 1)), 1), 1), 1)

    /** [exact] if the index says where in its cluster a line is, [indexed] if it lists the lines at all */
    fun film(tracks: List<Track>, indexed: Boolean = true, exact: Boolean = true, sizeLength: Int = 8, clusterMs: Long = 5_000, padding: Int = 5_000): ByteArray {
        val entries = tracks.map { track ->
            el(0xAE, join(listOfNotNull(
                el(0xD7, track.number.toLong()), el(0x83, 0x11), el(0x86, track.codec), track.language?.let { el(0x22B59C, it) },
                track.header.takeIf { it.isNotEmpty() }?.let { el(0x63A2, it) }, track.packing,
            )))
        }
        val video = el(0xAE, join(el(0xD7, 1), el(0x83, 1), el(0x86, "V_MPEG4/ISO/AVC")))
        val head = join(el(0x1549A966, el(0x2AD7B1, 1_000_000)), el(0x1654AE6B, join(listOf(video) + entries)))
        val body = ByteArrayOutputStream().apply { write(head) }
        val cues = ArrayList<Pair<Long, ByteArray>>()
        val last = tracks.flatMap { it.lines }.maxOfOrNull { it.startMs } ?: 0
        for (clusterStart in 0..last step clusterMs) {
            val at = body.size().toLong()
            val cluster = ByteArrayOutputStream().apply {
                write(el(0xE7, clusterStart))
                write(el(0xA3, join(byteArrayOf(0x81.toByte(), 0, 0, 0x80.toByte()), ByteArray(padding)), 4))
            }
            cues += clusterStart to el(0xBB, join(el(0xB3, clusterStart), el(0xB7, join(el(0xF7, 1), el(0xF1, at)))), 4)
            for (track in tracks) for (line in track.lines.filter { it.startMs in clusterStart until clusterStart + clusterMs }) {
                val offset = cluster.size().toLong()
                val block = join(byteArrayOf((0x80 or track.number).toByte()), number(line.startMs - clusterStart, 2), byteArrayOf(0), track.pack(line.text))
                if (line.endMs == null) cluster.write(el(0xA3, block.also { it[3] = 0x80.toByte() }, 2))
                else cluster.write(el(0xA0, join(el(0xA1, block, 2), el(0x9B, line.endMs - line.startMs)), 3))
                if (indexed) cues += line.startMs to el(0xBB, join(
                    el(0xB3, line.startMs),
                    el(0xB7, join(listOfNotNull(el(0xF7, track.number.toLong()), el(0xF1, at), if (exact) el(0xF0, offset) else null))),
                ), 4)
            }
            body.write(el(0x1F43B675, cluster.toByteArray(), sizeLength))
        }
        // The index comes last, a list of what is where at the start of the segment says so
        fun seek(position: Long) = el(0x114D9B74, el(0x4DBB, join(el(0x53AB, number(0x1C53BB6B, 4), 1), el(0x53AC, position))))
        val shift = seek(0).size
        val moved = cuesMoved(cues, shift)
        val segment = join(seek(body.size() + shift.toLong()), body.toByteArray(), el(0x1C53BB6B, moved))
        return join(el(0x1A45DFA3, el(0x4282, "matroska")), el(0x18538067, segment))
    }

    /** The clusters are written before it is known how long the list in front of them is, their places are always 8 bytes after F1 88 */
    private fun cuesMoved(cues: List<Pair<Long, ByteArray>>, by: Int): ByteArray = join(cues.sortedBy { it.first }.map { (_, cue) ->
        cue.copyOf().also { bytes ->
            val at = (0 until bytes.size - 1).first { bytes[it] == 0xF1.toByte() && bytes[it + 1] == 0x88.toByte() } + 2
            val value = (0..7).fold(0L) { sum, i -> (sum shl 8) or (bytes[at + i].toLong() and 0xff) } + by
            number(value, 8).copyInto(bytes, at)
        }
    })
}

/** MP4 files with one text track, whose lines are between pieces of a "video" of zeros */
internal object SmallMp4 {
    fun box(type: String, vararg parts: ByteArray): ByteArray = join(parts.toList()).let { join(number(it.size + 8L, 4), type.toByteArray(), it) }

    /** Text with the letters from [from] to [to] in the style [flags]: 1 is bold, 2 italic, 4 underlined */
    class Style(val from: Int, val to: Int, val flags: Int)

    fun film(lines: List<FilmLine>, styles: Map<Int, List<Style>> = emptyMap(), language: String = "eng", perChunk: Int = 2, isLong: Boolean = false, delayMs: Long = 0): ByteArray {
        val type = box("ftyp", "isom".toByteArray(), ByteArray(4))
        val samples = ArrayList<ByteArray>()
        val lengths = ArrayList<Long>()
        var time = 0L
        lines.forEachIndexed { i, line ->
            if (line.startMs > time) {
                samples += ByteArray(2)
                lengths += line.startMs - time
            }
            val styled = styles[i]?.let { list ->
                box("styl", number(list.size.toLong(), 2), join(list.map { join(number(it.from.toLong(), 2), number(it.to.toLong(), 2), number(1, 2), byteArrayOf(it.flags.toByte(), 18), ByteArray(4)) }))
            } ?: ByteArray(0)
            samples += join(number(line.text.size.toLong(), 2), line.text, styled)
            lengths += line.endMs!! - line.startMs
            time = line.endMs
        }
        val media = ByteArrayOutputStream()
        val places = ArrayList<Long>()
        samples.chunked(perChunk).forEach { chunk ->
            media.write(ByteArray(3_000))
            places += type.size + 8L + media.size()
            chunk.forEach(media::write)
        }
        val full = ByteArray(4)
        val rest = samples.size % perChunk
        val runs = listOfNotNull(1L to perChunk.toLong(), if (rest > 0) places.size.toLong() to rest.toLong() else null).distinctBy { it.first }
            .let { if (rest > 0 && places.size == 1) listOf(1L to rest.toLong()) else it }
        val table = box(
            "stbl",
            box("stsd", full, number(1, 4), box("tx3g", ByteArray(38))),
            box("stts", full, number(lengths.size.toLong(), 4), join(lengths.map { join(number(1, 4), number(it, 4)) })),
            box("stsc", full, number(runs.size.toLong(), 4), join(runs.map { join(number(it.first, 4), number(it.second, 4), number(1, 4)) })),
            box("stsz", full, number(0, 4), number(samples.size.toLong(), 4), join(samples.map { number(it.size.toLong(), 4) })),
            box(if (isLong) "co64" else "stco", full, number(places.size.toLong(), 4), join(places.map { number(it, if (isLong) 8 else 4) })),
        )
        val packed = language.fold(0L) { sum, c -> (sum shl 5) or (c.code - 0x60).toLong() }
        val edits = if (delayMs == 0L) ByteArray(0)
        else box("edts", box("elst", full, number(2, 4), number(delayMs, 4), number(-1, 4), number(1L shl 16, 4), number(time, 4), number(0, 4), number(1L shl 16, 4)))
        val movie = box(
            "moov",
            box("mvhd", full, ByteArray(8), number(1000, 4), ByteArray(80)),
            box(
                "trak",
                box("tkhd", full, ByteArray(8), number(3, 4), ByteArray(68)),
                edits,
                box(
                    "mdia",
                    box("mdhd", full, ByteArray(8), number(1000, 4), number(time, 4), number(packed, 2), ByteArray(2)),
                    box("hdlr", full, ByteArray(4), "sbtl".toByteArray(), ByteArray(13)),
                    box("minf", table),
                ),
            ),
        )
        return join(type, box("mdat", media.toByteArray()), movie)
    }
}
