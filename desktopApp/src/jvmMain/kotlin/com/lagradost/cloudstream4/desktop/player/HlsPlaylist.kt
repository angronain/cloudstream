package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.USER_AGENT
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Reads and rewrites HLS playlists, for [StreamProxy], CastServer and [LinkChecker], and the headers links are asked for with */
object HlsPlaylist {
    fun isPlaylist(url: String, contentType: String?): Boolean {
        val type = contentType?.lowercase().orEmpty()
        return type.contains("mpegurl") || url.substringBefore('?').lowercase().endsWith(".m3u8")
    }

    private val uriAttribute = Regex("URI=\"([^\"]+)\"")

    /** [playlist], read from [baseUrl], with every url in it (segments, keys, other playlists) replaced by [urlFor] of the full url */
    fun rewrite(baseUrl: String, playlist: String, urlFor: (String) -> String): String {
        val base = baseUrl.toHttpUrlOrNull() ?: return playlist
        fun absolute(uri: String) = base.resolve(uri.trim())?.toString() ?: uri

        return playlist.lineSequence().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriAttribute.replace(line) { match ->
                    "URI=\"${urlFor(absolute(match.groupValues[1]))}\""
                }

                else -> urlFor(absolute(line))
            }
        }
    }

    /** The headers an extension asks for, with [referer] folded in and the app's user agent unless it gives one */
    fun requestHeaders(headers: Map<String, String>, referer: String?): Map<String, String> {
        val all = LinkedHashMap<String, String>()
        all["User-Agent"] = USER_AGENT
        if (!referer.isNullOrBlank()) all["Referer"] = referer
        // Extension headers take priority, regardless of the casing they used
        headers.forEach { (key, value) ->
            all.keys.firstOrNull { it.equals(key, ignoreCase = true) }?.let { all.remove(it) }
            all[key] = value
        }
        return all
    }

    /** The first quality of a master playlist, null for a playlist of segments */
    fun variant(playlist: String): String? {
        val lines = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val index = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (index < 0) return null
        return lines.drop(index + 1).firstOrNull { !it.startsWith("#") }
    }

    fun isLive(playlist: String): Boolean =
        "#EXTINF" in playlist && "#EXT-X-ENDLIST" !in playlist && "#EXT-X-PLAYLIST-TYPE:VOD" !in playlist

    /** Null when the playlist is not finished, as for live streams */
    fun durationMs(playlist: String): Long? {
        if ("#EXT-X-ENDLIST" !in playlist) return null
        val seconds = playlist.lineSequence().filter { it.startsWith("#EXTINF:") }
            .sumOf { it.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0 }
        return (seconds * 1000).toLong().takeIf { it > 0 }
    }
}
