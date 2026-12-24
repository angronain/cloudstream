package com.lagradost.cloudstream4.desktop.player.preview

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** One box of an MP4 file, its content is from [body] to [end] */
private class Box(val type: String, val start: Long, val body: Long, val end: Long)

/** Bytes that are already here */
private class FixedBytes(private val data: ByteArray) : PreviewBytes {
    override fun read(position: Long, length: Int, ahead: Int): ByteArray =
        data.copyOfRange(minOf(position, data.size.toLong()).toInt(), minOf(position + length, data.size.toLong()).toInt())
}

/** The boxes between [from] and [to], read one at a time so nothing after the last one used is asked for */
private fun PreviewBytes.boxes(from: Long, to: Long, ahead: Int = 0): Sequence<Box> = sequence {
    var position = from
    while (position + 8 <= to) {
        val header = read(position, 16, ahead)
        if (header.size < 8) break
        val short = header.u32(0)
        val size = when {
            short == 1L && header.size >= 16 -> header.u64(8)
            short == 0L -> to - position
            else -> short
        }
        if (size < 8) break
        yield(Box(String(header, 4, 4, Charsets.ISO_8859_1), position, position + if (short == 1L) 16 else 8, position + size))
        position += size
    }
}

private fun PreviewBytes.content(box: Box): ByteArray {
    val length = box.end - box.body
    if (length !in 0..MAX_TABLE) throw PreviewUnsupported("a ${box.type} box of $length bytes")
    return read(box.body, length.toInt()).also { if (it.size < length) throw PreviewUnsupported("the ${box.type} box is cut") }
}

private const val MAX_TABLE = 24L * 1024 * 1024

/** The video track of an MP4 file, and what a file of one of its frames needs to be decoded */
internal class Mp4Track(bytes: PreviewBytes, moovStart: Long, moovEnd: Long) {
    val id: Long
    val timescale: Long
    private val copied: Map<String, ByteArray>
    private val tables: Map<String, Pair<Long, Long>>
    val isFragmented: Boolean
    /** Sample flags and size of fragments that do not give their own */
    var defaultSize = 0L
        private set
    var defaultFlags = 0L
        private set

    init {
        var movieHeader = ByteArray(0)
        var fragmented = false
        var chosen: Pair<Map<String, ByteArray>, Map<String, Pair<Long, Long>>>? = null
        val defaults = HashMap<Long, Pair<Long, Long>>()
        for (box in bytes.boxes(moovStart, moovEnd, AHEAD)) when (box.type) {
            "mvhd" -> movieHeader = bytes.content(box)
            "mvex" -> {
                fragmented = true
                bytes.boxes(box.body, box.end, AHEAD).filter { it.type == "trex" }.forEach {
                    val trex = bytes.content(it)
                    defaults[trex.u32(4)] = trex.u32(16) to trex.u32(20)
                }
            }
            "trak" -> if (chosen == null) chosen = videoTrack(bytes, box)
        }
        val (headers, sampleTables) = chosen ?: throw PreviewUnsupported("no video track")
        copied = headers + ("mvhd" to movieHeader)
        tables = sampleTables
        isFragmented = fragmented
        val trackHeader = headers.getValue("tkhd")
        id = trackHeader.u32(if (trackHeader.u8(0) == 1) 20 else 12)
        val mediaHeader = headers.getValue("mdhd")
        timescale = mediaHeader.u32(if (mediaHeader.u8(0) == 1) 20 else 12).coerceAtLeast(1)
        defaults[id]?.let { (size, flags) ->
            defaultSize = size
            defaultFlags = flags
        }
    }

    /** The headers and the places of the tables of a track, null unless it is video. Audio and its long tables are left out. */
    private fun videoTrack(bytes: PreviewBytes, trak: Box): Pair<Map<String, ByteArray>, Map<String, Pair<Long, Long>>>? {
        val headers = HashMap<String, ByteArray>()
        val tables = HashMap<String, Pair<Long, Long>>()
        for (box in bytes.boxes(trak.body, trak.end, AHEAD)) when (box.type) {
            "tkhd" -> headers["tkhd"] = bytes.content(box)
            "mdia" -> for (media in bytes.boxes(box.body, box.end, AHEAD)) when (media.type) {
                "mdhd" -> headers["mdhd"] = bytes.content(media)
                "hdlr" -> headers["hdlr"] = bytes.content(media).also { if (String(it, 8, 4, Charsets.ISO_8859_1) != "vide") return null }
                "minf" -> for (info in bytes.boxes(media.body, media.end, AHEAD)) when (info.type) {
                    "vmhd", "dinf" -> headers[info.type] = bytes.content(info)
                    "stbl" -> for (table in bytes.boxes(info.body, info.end, AHEAD)) when (table.type) {
                        "stsd" -> headers["stsd"] = bytes.content(table)
                        "stts", "stss", "stsc", "stsz", "stco", "co64" -> tables[table.type] = table.body to table.end
                    }
                }
            }
        }
        val description = headers["stsd"] ?: return null
        if (description.size < 16 || headers["tkhd"] == null || headers["mdhd"] == null || headers["hdlr"] == null) return null
        when (String(description, 12, 4, Charsets.ISO_8859_1)) {
            "encv" -> throw PreviewUnsupported("the video is encrypted")
            // Cover art
            "jpeg", "mjpa", "png " -> return null
        }
        return headers to tables
    }

    fun table(bytes: PreviewBytes, type: String): ByteArray? =
        tables[type]?.let { (from, to) -> bytes.content(Box(type, from, from, to)) }

    /**
     * What VLC gets to decode the frame [data]: a Matroska file for the usual kinds of video, since VLC does not show an
     * H.264 frame that is alone in an MP4 file.
     */
    fun clipOf(data: ByteArray): PreviewClip.Video {
        val description = copied.getValue("stsd")
        val (codec, settings) = when (String(description, 12, 4, Charsets.ISO_8859_1)) {
            "avc1", "avc3" -> "V_MPEG4/ISO/AVC" to "avcC"
            "hvc1", "hev1", "dvh1", "dvhe" -> "V_MPEGH/ISO/HEVC" to "hvcC"
            "av01" -> "V_AV1" to "av1C"
            "vp09" -> "V_VP9" to null
            else -> return PreviewClip.Video(fileOf(data))
        }
        // The boxes come after the fields every video has
        val end = minOf(8 + description.u32(8), description.size.toLong())
        val found = settings?.let { name -> FixedBytes(description).run { boxes(8 + 86, end).firstOrNull { it.type == name }?.let { content(it) } } }
        if (settings != null && found == null) throw PreviewUnsupported("no $settings box")
        return PreviewClip.Video(matroskaFile(codec, found, description.u16(8 + 32), description.u16(8 + 34), data))
    }

    /** An MP4 file of nothing but the frame [data] */
    private fun fileOf(data: ByteArray): ByteArray {
        fun numbers(vararg values: Int) = ByteArrayOutputStream().also { out -> DataOutputStream(out).run { values.forEach(::writeInt) } }.toByteArray()
        fun box(type: String, vararg contents: ByteArray) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).run {
                writeInt(8 + contents.sumOf { it.size })
                writeBytes(type)
                contents.forEach { write(it) }
            }
        }.toByteArray()
        fun copy(type: String) = copied[type]?.let { box(type, it) } ?: ByteArray(0)

        val fileType = box("ftyp", "isom".toByteArray(), numbers(0), "isomiso6mp41".toByteArray())
        fun movie(dataStart: Int) = box(
            "moov", copy("mvhd"),
            box(
                "trak", copy("tkhd"),
                box(
                    "mdia", copy("mdhd"), copy("hdlr"),
                    box(
                        "minf", copy("vmhd"), copy("dinf"),
                        box(
                            "stbl", copy("stsd"),
                            box("stts", numbers(0, 1, 1, timescale.toInt())),
                            box("stsc", numbers(0, 1, 1, 1, 1)),
                            box("stsz", numbers(0, 0, 1, data.size)),
                            box("stco", numbers(0, 1, dataStart)),
                        ),
                    ),
                ),
            ),
        )
        return fileType + movie(fileType.size + movie(0).size + 8) + box("mdat", data)
    }

    private companion object {
        /** An index is read in pieces of this size, long tables in one go */
        const val AHEAD = 128 * 1024
    }
}

/** Where the first key frame of the fragment is, whose moof box is at [position] */
internal fun PreviewBytes.fragmentKeyFrame(position: Long, track: Mp4Track): LongRange? {
    val moof = boxes(position, Long.MAX_VALUE, 32 * 1024).take(8).firstOrNull { it.type == "moof" } ?: return null
    for (traf in boxes(moof.body, moof.end).filter { it.type == "traf" }) {
        var base = moof.start
        var defaultSize = track.defaultSize
        var defaultFlags = track.defaultFlags
        var next: Long? = null
        for (box in boxes(traf.body, traf.end)) {
            if (box.type != "tfhd" && box.type != "trun") continue
            val data = content(box)
            val flags = data.u32(0).toInt() and 0xffffff
            var at = 4
            fun has(flag: Int) = flags and flag != 0
            if (box.type == "tfhd") {
                if (data.u32(at) != track.id) break
                at += 4
                if (has(0x1)) base = data.u64(at).also { at += 8 }
                if (has(0x2)) at += 4
                if (has(0x8)) at += 4
                if (has(0x10)) defaultSize = data.u32(at).also { at += 4 }
                if (has(0x20)) defaultFlags = data.u32(at)
                next = base
                continue
            }
            val count = data.u32(at).also { at += 4 }
            var offset = if (has(0x1)) base + data.u32(at).toInt().also { at += 4 } else next ?: return null
            val firstFlags = if (has(0x4)) data.u32(at).also { at += 4 } else null
            for (sample in 0 until count) {
                if (has(0x100)) at += 4
                val size = if (has(0x200)) data.u32(at).also { at += 4 } else defaultSize
                val own = if (has(0x400)) data.u32(at).also { at += 4 } else null
                if (has(0x800)) at += 4
                val sampleFlags = (if (sample == 0L) firstFlags else null) ?: own ?: defaultFlags
                // The bit that says the frame needs others
                if (sampleFlags and 0x10000 == 0L && size > 0) return offset until offset + size
                offset += size
            }
            next = offset
        }
    }
    return null
}

/** Pictures of an MP4 file, from the key frames its index lists, or its fragments */
internal class Mp4Frames(private val bytes: PreviewBytes, local: Boolean) : PreviewSource {
    private val track: Mp4Track
    private val times: LongArray
    /** Where the key frames are, or the fragments */
    private val positions: LongArray
    /** Null for fragments, they say it themselves */
    private val sizes: IntArray?

    init {
        var movie: Mp4Track? = null
        var index: Box? = null
        val fragments = ArrayList<Box>()
        for (box in bytes.boxes(0, Long.MAX_VALUE, 64 * 1024)) {
            when (box.type) {
                "moov" -> movie = Mp4Track(bytes, box.body, box.end)
                "sidx" -> if (index == null) index = box
                "moof" -> fragments += box
            }
            // Fragments are only gone through one by one on this computer
            if (movie != null && (!movie.isFragmented || index != null || fragments.isNotEmpty() && !local)) break
        }
        track = movie ?: throw PreviewUnsupported("no index")
        if (!track.isFragmented) {
            val found = keyFrames()
            times = found.times
            positions = found.positions
            sizes = found.sizes
        } else {
            val found = index?.let { fragmentsIn(bytes.content(it), it.end) }
                ?: if (local) fragments.map { (fragmentTime(it) ?: 0) to it.start } else emptyList()
            times = LongArray(found.size) { found[it].first }
            positions = LongArray(found.size) { found[it].second }
            sizes = null
        }
        if (times.isEmpty()) throw PreviewUnsupported("no index of key frames")
    }

    private class KeyFrames(val times: LongArray, val positions: LongArray, val sizes: IntArray)

    private fun keyFrames(): KeyFrames {
        fun table(type: String) = track.table(bytes, type)
        val durations = table("stts")
        val chunkRuns = table("stsc")
        val sampleSizes = table("stsz")
        val chunks = table("stco")
        val longChunks = if (chunks == null) table("co64") else null
        if (durations == null || chunkRuns == null || sampleSizes == null || (chunks ?: longChunks) == null) throw PreviewUnsupported("no index of frames")
        val keys = table("stss")
        val sameSize = sampleSizes.u32(4)
        val sampleCount = sampleSizes.u32(8).toInt()
        val chunkCount = (chunks ?: longChunks)!!.u32(4).toInt()
        val runCount = chunkRuns.u32(4).toInt()

        val times = ArrayList<Long>()
        val positions = ArrayList<Long>()
        val sizes = ArrayList<Int>()
        var sample = 0
        var time = 0L
        var durationRun = 0
        var durationLeft = if (durations.u32(4) > 0) durations.u32(8) else 0
        var key = 0
        var run = 0
        for (chunk in 0 until chunkCount) {
            while (run + 1 < runCount && chunkRuns.u32(8 + (run + 1) * 12) <= chunk + 1) run++
            var offset = if (chunks != null) chunks.u32(8 + chunk * 4) else longChunks!!.u64(8 + chunk * 8)
            repeat(chunkRuns.u32(8 + run * 12 + 4).toInt()) {
                if (sample >= sampleCount) return@repeat
                val size = if (sameSize > 0) sameSize else sampleSizes.u32(12 + sample * 4)
                val timeMs = time * 1000 / track.timescale
                val isKey = if (keys == null) {
                    // Every frame can be decoded by itself, one per second is plenty
                    times.isEmpty() || timeMs - times.last() >= 1000
                } else {
                    key < keys.u32(4) && keys.u32(8 + key * 4) == sample + 1L
                }
                if (isKey) {
                    key++
                    times += timeMs
                    positions += offset
                    sizes += size.toInt()
                }
                offset += size
                sample++
                if (durationRun < durations.u32(4)) {
                    time += durations.u32(8 + durationRun * 8 + 4)
                    if (--durationLeft <= 0 && ++durationRun < durations.u32(4)) durationLeft = durations.u32(8 + durationRun * 8)
                }
            }
        }
        return KeyFrames(times.toLongArray(), positions.toLongArray(), sizes.toIntArray())
    }

    /** Times and places of the fragments that the index [sidx] lists, the first one is after [end] */
    private fun fragmentsIn(sidx: ByteArray, end: Long): List<Pair<Long, Long>> {
        val long = sidx.u8(0) == 1
        val timescale = sidx.u32(8).coerceAtLeast(1)
        var time = 0L
        var position = end + if (long) sidx.u64(20) else sidx.u32(16)
        val list = if (long) 28 else 20
        return (0 until sidx.u16(list + 2)).mapNotNull { i ->
            val reference = sidx.u32(list + 4 + i * 12)
            val here = time * 1000 / timescale to position
            time += sidx.u32(list + 4 + i * 12 + 4)
            position += reference and 0x7fffffff
            // An index of more indexes is not followed
            here.takeIf { reference and 0x80000000L == 0L }
        }
    }

    private fun fragmentTime(moof: Box): Long? {
        for (traf in bytes.boxes(moof.body, moof.end).filter { it.type == "traf" }) {
            val boxes = bytes.boxes(traf.body, traf.end).toList()
            val header = boxes.firstOrNull { it.type == "tfhd" } ?: continue
            if (bytes.content(header).u32(4) != track.id) continue
            val time = boxes.firstOrNull { it.type == "tfdt" }?.let { bytes.content(it) } ?: return null
            return (if (time.u8(0) == 1) time.u64(4) else time.u32(4)) * 1000 / track.timescale
        }
        return null
    }

    override fun spotAt(timeMs: Long): PreviewSpot {
        val i = closest(times, timeMs)
        return PreviewSpot(positions[i]) {
            val place = if (sizes != null) positions[i] until positions[i] + sizes[i]
            else bytes.fragmentKeyFrame(positions[i], track) ?: throw NoKeyFrame()
            val length = (place.last - place.first + 1).toInt()
            val data = bytes.read(place.first, length)
            if (data.size < length) throw PreviewUnsupported("the file is cut")
            track.clipOf(data)
        }
    }

    override fun close() = bytes.close()

    companion object {
        /** Where the content of the moov box is in [bytes], which are read from the start */
        fun movieIn(bytes: PreviewBytes): Pair<Long, Long>? =
            bytes.boxes(0, Long.MAX_VALUE).firstOrNull { it.type == "moov" }?.let { it.body to it.end }
    }
}
