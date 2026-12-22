package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.USER_AGENT
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What the servers that play a stream through this computer share: [StreamProxy] for VLC, CastServer for TVs */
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
}
