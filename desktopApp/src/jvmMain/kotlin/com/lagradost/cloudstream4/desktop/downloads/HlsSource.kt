package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.HlsPlaylistParser
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** The playlist of segments a download reads, found through the list of qualities if there is one */
class HlsSource(
    val url: String,
    /** The length of all segments together */
    val durationMs: Long?,
    /** Holds the start of the file for streams cut out of an MP4, whose segments do not play without it */
    val initUrl: String?,
    /** If the segments are parts of one file, which only the usual way of loading them knows what to do with */
    val hasByteRanges: Boolean = false,
) {
    companion object {
        private val map = Regex("""#EXT-X-MAP:.*?URI="([^"]+)"""")
        private val segment = Regex("""#EXTINF:\s*([0-9.]+)""")

        suspend fun find(link: String, headers: Map<String, String>, maxQuality: Int): HlsSource {
            var url = link
            var text = app.get(url, headers = headers, verify = false).text
            // Rarely a list of qualities leads to another one
            for (depth in 0 until 3) {
                url = variant(url, text, maxQuality) ?: break
                text = app.get(url, headers = headers, verify = false).text
            }
            return of(url, text)
        }

        fun of(url: String, playlist: String): HlsSource {
            // Some hosts leave the end mark out, the segments tell the length all the same
            val seconds = segment.findAll(playlist).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
            return HlsSource(
                url,
                durationMs = HlsPlaylist.durationMs(playlist) ?: (seconds * 1000).toLong().takeIf { it > 0 },
                initUrl = map.find(playlist)?.let { url.toHttpUrlOrNull()?.resolve(it.groupValues[1])?.toString() },
                hasByteRanges = "#EXT-X-BYTERANGE" in playlist,
            )
        }

        /**
         * A segment of an MP4 stream without the index of its own it can start with. In the whole file VLC would take
         * the first one for the index of everything, and neither know the length nor be able to seek.
         */
        fun withoutIndex(segment: ByteArray): ByteArray {
            val buffer = ByteBuffer.wrap(segment)
            val kept = ByteArrayOutputStream(segment.size)
            var position = 0
            while (position + 8 <= segment.size) {
                val size = buffer.getInt(position)
                val type = String(segment, position + 4, 4, Charsets.ISO_8859_1)
                // The rest of the segment, or sizes only very large boxes use
                if (size < 8 || size > segment.size - position) break
                if (type != "sidx" && type != "styp") kept.write(segment, position, size)
                position += size
            }
            kept.write(segment, position, segment.size - position)
            return kept.toByteArray()
        }

        /**
         * The best quality of a list within [maxQuality] (0 is no limit), the lowest if they are all above it.
         * Null for a playlist of segments.
         */
        fun variant(url: String, playlist: String, maxQuality: Int): String? {
            val parsed = HlsPlaylistParser.parse(url, playlist) ?: return null
            // The sound of the others is in a file of its own, which would have to be mixed in
            val variants = parsed.variants.filter { it.isPlayableStandalone(parsed) }
            if (variants.isEmpty()) throw IllegalStateException("M3u8 contains no video with audio")
            val order = compareBy<HlsPlaylistParser.Variant> { (it.format.width * it.format.height).toLong() * 1000L + it.format.averageBitrate.toLong() }
            val allowed = if (maxQuality > 0) variants.filter { it.format.height <= maxQuality } else variants
            return (allowed.maxWithOrNull(order) ?: variants.minWith(order)).url.toString()
        }
    }
}
