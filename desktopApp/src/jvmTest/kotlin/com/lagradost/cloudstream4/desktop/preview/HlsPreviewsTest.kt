package com.lagradost.cloudstream4.desktop.preview

import com.lagradost.cloudstream4.desktop.player.preview.HlsPart
import com.lagradost.cloudstream4.desktop.player.preview.HlsPreviews
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HlsPreviewsTest {
    private val base = "https://host.example/show/master.m3u8?token=1".toHttpUrl()

    private fun streams(vararg lines: String) = HlsPreviews.streams((listOf("#EXTM3U") + lines).joinToString("\n"), base)

    @Test
    fun theLowestQualityIsPicked() {
        val streams = streams(
            "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\"", "1080.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.2\"", "audio.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=90000,RESOLUTION=160x90", "tiny.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360", "/low/360.m3u8?a=b,c",
        )!!
        assertEquals("https://host.example/low/360.m3u8?a=b,c", streams.first().url)
        assertEquals("https://host.example/show/tiny.m3u8", streams.last().url)
        assertEquals(3, streams.size)
    }

    @Test
    fun picturesMadeForThisComeFirstThenKeyFrames() {
        val video = arrayOf("#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360", "360.m3u8")
        val keys = "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=200000,RESOLUTION=1280x720,URI=\"keys.m3u8\""
        val images = "#EXT-X-IMAGE-STREAM-INF:BANDWIDTH=9000,RESOLUTION=320x180,CODECS=\"jpeg\",URI=\"images.m3u8\""
        assertEquals(HlsPreviews.Kind.KeyFrames, streams(*video, keys)!!.first().kind)
        assertEquals(listOf(HlsPreviews.Kind.Images, HlsPreviews.Kind.KeyFrames, HlsPreviews.Kind.Video), streams(*video, keys, images)!!.map { it.kind })
    }

    @Test
    fun aPlaylistOfSegmentsHasNoStreams() = assertNull(streams("#EXTINF:6,", "a.ts", "#EXT-X-ENDLIST"))

    private fun segments(vararg lines: String) = HlsPreviews.segments((listOf("#EXTM3U") + lines + "#EXT-X-ENDLIST").joinToString("\n"), base)

    @Test
    fun theSegmentOfATimeIsFound() {
        val segments = segments("#EXTINF:6.0,", "a.ts", "#EXTINF:4.5,", "b.ts", "#EXTINF:6,", "c.ts")
        fun at(ms: Long) = HlsPreviews.segmentAt(segments, ms).part.url.substringAfterLast('/')
        assertEquals("a.ts", at(0))
        assertEquals("a.ts", at(5_999))
        assertEquals("b.ts", at(6_000))
        assertEquals("c.ts", at(10_500))
        assertEquals("c.ts", at(99_000))
    }

    @Test
    fun rangesKeysAndHeadersAreRead() {
        val segments = segments(
            "#EXT-X-MEDIA-SEQUENCE:7", "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"700@0\"",
            "#EXTINF:6,", "#EXT-X-BYTERANGE:100@700", "all.mp4",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"key\",IV=0x0A",
            "#EXTINF:6,", "#EXT-X-BYTERANGE:50", "all.mp4",
            "#EXT-X-KEY:METHOD=NONE",
            "#EXTINF:6,", "other.mp4",
        )
        val url = "https://host.example/show/all.mp4"
        assertEquals(listOf(HlsPart(url, 700, 100), HlsPart(url, 800, 50), HlsPart("https://host.example/show/other.mp4")), segments.map { it.part })
        assertEquals(HlsPart("https://host.example/show/init.mp4", 0, 700), segments[0].header)
        assertNull(segments[0].key)
        assertEquals(8, segments[1].sequence)
        assertEquals("https://host.example/show/key", segments[1].key!!.url)
        assertContentEquals(ByteArray(15) + 10, segments[1].key!!.iv)
        assertNull(segments[2].key)
    }

    @Test
    fun liveAndProtectedStreamsHaveNone() {
        assertFailsWith<PreviewUnsupported> { HlsPreviews.segments("#EXTM3U\n#EXTINF:6,\na.ts\n", base) }
        assertFailsWith<PreviewUnsupported> { segments("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\",KEYFORMAT=\"com.apple.streamingkeydelivery\"", "#EXTINF:6,", "a.ts") }
    }

    @Test
    fun imagesWithSeveralPicturesAreDescribed() {
        val tiles = segments("#EXTINF:100,", "#EXT-X-TILES:RESOLUTION=160x90,LAYOUT=5x4,DURATION=5", "a.jpg").single().tiles!!
        assertEquals(listOf(5L, 4L, 5_000L), listOf(tiles.columns.toLong(), tiles.rows.toLong(), tiles.eachMs))
    }
}
