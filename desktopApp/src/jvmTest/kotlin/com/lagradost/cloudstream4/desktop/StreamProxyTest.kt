package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.cast.FakeSite
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import java.net.URI
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamProxyTest {
    @Test
    fun sendsTheHeadersAndRewritesPlaylists() = FakeSite().use { site ->
        site.add("/a/index.m3u8", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/k\"\n\n#EXTINF:4,\nseg.ts\n")
        val url = StreamProxy.proxy("${site.url}/a/index.m3u8", mapOf("referer" to "https://b.example/", "X-Key" to "1"), "https://a.example/")
        val prefix = url.substringBefore("&u=") + "&u="
        fun proxied(path: String) = prefix + URLEncoder.encode(site.url + path, Charsets.UTF_8)
        assertEquals("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"${proxied("/k")}\"\n\n#EXTINF:4,\n${proxied("/a/seg.ts")}\n", URI(url).toURL().readText())
        val headers = site.asked.single().second
        assertEquals("https://b.example/", headers["referer"])
        assertEquals("1", headers["x-key"])
    }
}
