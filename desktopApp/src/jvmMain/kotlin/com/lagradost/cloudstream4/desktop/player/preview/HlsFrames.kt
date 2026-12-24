package com.lagradost.cloudstream4.desktop.player.preview

import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A part of a file, [from] is null for all of it */
internal data class HlsPart(val url: String, val from: Long? = null, val length: Long = 0)

internal class HlsKey(val url: String, val iv: ByteArray?)

/** Several small pictures in one image, [columns] by [rows], each for [eachMs] */
internal class HlsTiles(val columns: Int, val rows: Int, val eachMs: Long)

internal class HlsSegment(
    val part: HlsPart,
    val startMs: Long,
    val durationMs: Long,
    /** Its number, which an encrypted one may need */
    val sequence: Long,
    val key: HlsKey?,
    /** The headers fragmented MP4 needs before its first segment */
    val header: HlsPart?,
    val tiles: HlsTiles?,
)

/** The playlists worth taking pictures from, and what is in them */
internal object HlsPreviews {
    enum class Kind { Images, KeyFrames, Video }
    data class Stream(val url: String, val kind: Kind, val bandwidth: Long, val height: Int?)

    private val attribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^",]*)""")

    private fun attributes(line: String): Map<String, String> =
        attribute.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    /**
     * What a master playlist offers for pictures, the cheapest first: images made for this, then playlists of nothing but key
     * frames, then the video in its lowest quality. Null for a playlist of segments.
     */
    fun streams(playlist: String, base: HttpUrl): List<Stream>? {
        val lines = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val found = lines.mapIndexedNotNull { index, line ->
            val kind = when {
                line.startsWith("#EXT-X-IMAGE-STREAM-INF:") -> Kind.Images
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") -> Kind.KeyFrames
                line.startsWith("#EXT-X-STREAM-INF:") -> Kind.Video
                else -> return@mapIndexedNotNull null
            }
            val values = attributes(line)
            val uri = values["URI"] ?: lines.drop(index + 1).firstOrNull { !it.startsWith("#") } ?: return@mapIndexedNotNull null
            val height = values["RESOLUTION"]?.substringAfter('x')?.toIntOrNull()
            val codecs = values["CODECS"]?.split(',')?.map { it.trim() }.orEmpty()
            // Sound without a picture
            if (kind == Kind.Video && height == null && codecs.isNotEmpty() && codecs.all { it.startsWith("mp4a") || it.startsWith("ac-3") || it.startsWith("ec-3") || it.startsWith("opus") }) {
                return@mapIndexedNotNull null
            }
            Stream(base.resolve(uri)?.toString() ?: return@mapIndexedNotNull null, kind, values["BANDWIDTH"]?.toLongOrNull() ?: Long.MAX_VALUE, height)
        }
        if (found.none { it.kind == Kind.Video } && lines.none { it.startsWith("#EXT-X-STREAM-INF") }) return null
        // Tiny ones, made for the very worst connections, only when there is nothing else
        return found.sortedWith(compareBy({ it.kind }, { (it.height ?: MIN_HEIGHT) < MIN_HEIGHT }, { it.bandwidth }))
    }

    /** The segments of a playlist, throws if it is live, or encrypted in a way only a player can open */
    fun segments(playlist: String, base: HttpUrl): List<HlsSegment> {
        if (HlsPlaylist.isLive(playlist)) throw PreviewUnsupported("a live stream")
        val segments = ArrayList<HlsSegment>()
        var startMs = 0.0
        var durationMs = 0.0
        var sequence = 0L
        var key: HlsKey? = null
        var header: HlsPart? = null
        var tiles: HlsTiles? = null
        var range: Pair<Long?, Long>? = null
        var gap = false
        // A range without a start goes on where the last one of the same file ended
        var last: HlsPart? = null
        fun range(text: String) = text.substringAfter('@', "").toLongOrNull() to (text.substringBefore('@').toLongOrNull() ?: 0)
        fun url(uri: String) = base.resolve(uri)?.toString() ?: throw PreviewUnsupported("a segment without an address")
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF:") -> durationMs = (line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0) * 1000
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-BYTERANGE:") -> range = range(line.substringAfter(':').trim())
                line == "#EXT-X-GAP" -> gap = true
                line.startsWith("#EXT-X-MAP:") -> attributes(line).let { values ->
                    val part = values["BYTERANGE"]?.let(::range)
                    header = values["URI"]?.let { HlsPart(url(it), part?.let { p -> p.first ?: 0 }, part?.second ?: 0) }
                }
                line.startsWith("#EXT-X-KEY:") -> attributes(line).let { values ->
                    key = when (values["METHOD"]) {
                        "NONE", null -> null
                        "AES-128" -> {
                            if (values["KEYFORMAT"].let { it != null && it != "identity" }) throw PreviewUnsupported("encrypted")
                            val iv = values["IV"]?.removePrefix("0x")?.removePrefix("0X")?.padStart(32, '0')
                            HlsKey(url(values["URI"] ?: throw PreviewUnsupported("no key")), iv?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray())
                        }
                        else -> throw PreviewUnsupported("encrypted with ${values["METHOD"]}")
                    }
                }
                line.startsWith("#EXT-X-TILES:") -> attributes(line).let { values ->
                    val (columns, rows) = values["LAYOUT"].orEmpty().split('x').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 && it.all { n -> n > 0 } } ?: listOf(1, 1)
                    tiles = HlsTiles(columns, rows, ((values["DURATION"]?.toDoubleOrNull() ?: 0.0) * 1000).toLong())
                }
                line.startsWith("#") -> Unit
                else -> {
                    val url = url(line)
                    val part = range?.let { (from, length) -> HlsPart(url, from ?: last?.takeIf { it.url == url }?.let { it.from!! + it.length } ?: 0, length) } ?: HlsPart(url)
                    last = part.takeIf { it.from != null }
                    if (!gap && durationMs > 0) segments += HlsSegment(part, startMs.toLong(), durationMs.toLong(), sequence, key, header, tiles)
                    startMs += durationMs
                    durationMs = 0.0
                    sequence++
                    range = null
                    gap = false
                }
            }
        }
        if (segments.isEmpty()) throw PreviewUnsupported("no segments")
        return segments
    }

    fun segmentAt(segments: List<HlsSegment>, timeMs: Long): HlsSegment {
        val after = segments.binarySearch { it.startMs.compareTo(timeMs) }
        return segments[(if (after >= 0) after else -after - 2).coerceIn(0, segments.size - 1)]
    }

    private const val MIN_HEIGHT = 180
}

/** Pictures of an HLS stream: the start of the one segment they are in, of the lowest quality there is */
internal class HlsFrames(private val net: PreviewFetcher, url: String) : PreviewSource {
    private val segments: List<HlsSegment>
    private val kind: HlsPreviews.Kind
    private val headers = HashMap<HlsPart, ByteArray>()
    private val tracks = HashMap<HlsPart, Mp4Track>()
    private val keys = HashMap<String, ByteArray>()
    /** The last images with several pictures in them, the next one often is from there too */
    private val images = PreviewCache<ByteArray>(3)
    /** What the transport streams of key frames carry, which they leave out themselves */
    private var program: TsFrames.Program? = null

    init {
        val (base, playlist) = playlist(url)
        val streams = HlsPreviews.streams(playlist, base)
        if (streams == null) {
            segments = HlsPreviews.segments(playlist, base)
            kind = HlsPreviews.Kind.Video
        } else {
            var chosen: Pair<HlsPreviews.Kind, List<HlsSegment>>? = null
            // Whatever is odd about the images or key frames, the video itself is there for everyone
            val worthTrying = streams.groupBy { it.kind }.map { it.value.first() }
            for (stream in worthTrying) {
                try {
                    val (streamBase, streamPlaylist) = playlist(stream.url)
                    chosen = stream.kind to HlsPreviews.segments(streamPlaylist, streamBase)
                    break
                } catch (e: PreviewUnsupported) {
                    if (stream === worthTrying.last()) throw e
                }
            }
            segments = chosen?.second ?: throw PreviewUnsupported("no video in the playlist")
            kind = chosen.first
        }
    }

    private fun playlist(url: String): Pair<HttpUrl, String> {
        val (finalUrl, bytes) = net.get(HlsPart(url), MAX_PLAYLIST)
        val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        if (!text.trimStart().startsWith("#EXTM3U")) throw PreviewUnsupported("not a playlist")
        return (finalUrl.toHttpUrlOrNull() ?: throw PreviewUnsupported("no address")) to text
    }

    override fun spotAt(timeMs: Long): PreviewSpot {
        val segment = HlsPreviews.segmentAt(segments, timeMs)
        val tiles = segment.tiles
        if (kind == HlsPreviews.Kind.Images) {
            val count = tiles?.let { it.columns * it.rows } ?: 1
            val eachMs = tiles?.eachMs?.takeIf { it > 0 } ?: (segment.durationMs / count)
            val index = ((timeMs - segment.startMs) / eachMs.coerceAtLeast(1)).toInt().coerceIn(0, count - 1)
            return PreviewSpot(segment.startMs * 1000 + index) {
                val bytes = images[segment.startMs] ?: net.get(segment.part, MAX_IMAGE).second.also { images.put(segment.startMs, it) }
                PreviewClip.Tile(bytes, tiles?.columns ?: 1, tiles?.rows ?: 1, index)
            }
        }
        return PreviewSpot(segment.startMs) { load(segment) }
    }

    private fun load(segment: HlsSegment): PreviewClip = net.open(segment.part) { body ->
        val bytes = StreamBytes(segment.key?.let { decrypted(body, it, segment.sequence) } ?: body)
        val start = bytes.read(0, 16)
        val isMp4 = segment.header != null || start.size >= 8 && String(start, 4, 4, Charsets.ISO_8859_1) in setOf("styp", "moof", "sidx", "ftyp")
        if (isMp4) mp4Frame(bytes, segment) else tsFrame(bytes, segment)
    }

    private fun tsFrame(bytes: PreviewBytes, segment: HlsSegment): PreviewClip {
        val frames = TsFrames(bytes)
        if (segment.part.from != null) frames.program = program
        frames.keyFrames(0).firstOrNull()?.let { return it.clip() }
        if (segment.part.from == null || frames.program != null) throw NoKeyFrame()
        // Lists of key frames point past the start of the file, which says what is in it
        val start = segment.header ?: HlsPart(segment.part.url, 0, 10L * TsFrames.PACKET)
        val head = TsFrames(StreamBytes(headers.getOrPut(start) { net.get(start, MAX_HEADER).second }.inputStream()))
        head.timeAt(0)
        program = head.program ?: throw PreviewUnsupported("no program in the stream")
        frames.program = program
        return frames.keyFrames(0).firstOrNull()?.clip() ?: throw NoKeyFrame()
    }

    private fun mp4Frame(bytes: PreviewBytes, segment: HlsSegment): PreviewClip {
        val part = segment.header ?: throw PreviewUnsupported("no header for the segments")
        val track = tracks.getOrPut(part) {
            val header = StreamBytes(headers.getOrPut(part) { net.get(part, MAX_HEADER).second }.inputStream())
            val movie = Mp4Frames.movieIn(header) ?: throw PreviewUnsupported("no header for the segments")
            Mp4Track(header, movie.first, movie.second)
        }
        val place = bytes.fragmentKeyFrame(0, track) ?: throw NoKeyFrame()
        return track.clipOf(bytes.read(place.first, (place.last - place.first + 1).toInt()))
    }

    private fun decrypted(body: InputStream, key: HlsKey, sequence: Long): InputStream {
        val secret = keys.getOrPut(key.url) { net.get(HlsPart(key.url), 1024).second }
        if (secret.size != 16) throw PreviewUnsupported("a key of ${secret.size} bytes")
        val iv = key.iv ?: ByteArray(16) { i -> if (i < 8) 0 else (sequence shr (8 * (15 - i))).toByte() }
        // The padding is at the end, which is not read
        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(iv)) }
        return CipherInputStream(body, cipher)
    }

    private companion object {
        const val MAX_PLAYLIST = 4 * 1024 * 1024
        const val MAX_IMAGE = 8 * 1024 * 1024
        const val MAX_HEADER = 1024 * 1024
    }
}
