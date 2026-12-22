package com.lagradost.cloudstream4.desktop.cast

import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream4.desktop.player.HlsPlaylist
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** The source is of a kind that is never sent to a TV */
class CastUnsupportedException : IOException("Not a source a TV can play")

/** What a TV has to be told about a video before it plays it */
data class CastFormat(val contentType: String, val fragmentedMp4: Boolean = false)

object CastProbe {
    /** Looks at the start of the video, links rarely say what they really are */
    fun format(url: String, headers: Map<String, String>, type: ExtractorLinkType, client: OkHttpClient): CastFormat {
        // A DASH manifest builds its urls from patterns, they cannot be listed ahead for the server
        if (type == ExtractorLinkType.DASH) throw CastUnsupportedException()
        if (url.startsWith("file:")) return CastFormat(CastServer.contentTypeOf(url))
        return try {
            read(url, headers, client) { finalUrl, contentType, start, rest ->
                when {
                    type == ExtractorLinkType.M3U8 || start.startsWith("#EXTM3U") || HlsPlaylist.isPlaylist(finalUrl, contentType) ->
                        CastFormat(CastServer.HLS, isFragmented(finalUrl, rest(), headers, client))
                    contentType?.contains("dash+xml") == true -> throw CastUnsupportedException()
                    // Often just "a file", the name says more then
                    contentType?.startsWith("video/") == true -> CastFormat(contentType.substringBefore(';').trim())
                    else -> CastFormat(CastServer.contentTypeOf(finalUrl.substringBefore('?').substringAfterLast('/')))
                }
            }
        } catch (e: CastUnsupportedException) {
            throw e
        } catch (_: IOException) {
            // The TV gets its own try
            CastFormat(if (type == ExtractorLinkType.M3U8) CastServer.HLS else CastServer.contentTypeOf(url))
        }
    }

    /** Whether the segments are MP4 pieces, the playlist then names a file they all start with */
    private fun isFragmented(url: String, playlist: String, headers: Map<String, String>, client: OkHttpClient): Boolean {
        if ("#EXT-X-STREAM-INF" !in playlist) return "#EXT-X-MAP" in playlist
        val variant = playlist.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return false
        val variantUrl = url.toHttpUrlOrNull()?.resolve(variant.trim())?.toString() ?: return false
        return read(variantUrl, headers, client) { _, _, _, rest -> "#EXT-X-MAP" in rest() }
    }

    private fun <T> read(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient,
        block: (finalUrl: String, contentType: String?, start: String, rest: () -> String) -> T,
    ): T {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (key, value) -> if (!key.equals("Accept-Encoding", true)) header(key, value) }
        }.build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            block(response.request.url.toString(), response.header("Content-Type"), response.peekBody(7).string()) {
                // A playlist is small, anything longer is the video itself
                response.peekBody(MAX_PLAYLIST).string()
            }
        }
    }

    private const val MAX_PLAYLIST = 2L * 1024 * 1024
}
