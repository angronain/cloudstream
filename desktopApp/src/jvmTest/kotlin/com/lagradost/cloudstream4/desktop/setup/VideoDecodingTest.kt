package com.lagradost.cloudstream4.desktop.setup

import com.lagradost.cloudstream4.desktop.player.VideoDecoding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoDecodingTest {
    @Test
    fun `asks for more pixels than the video has, so VLC draws the subtitles`() {
        for ((width, height) in listOf(1920 to 1088, 3840 to 2160, 1280 to 720, 1001 to 563, 2 to 1)) {
            val (askedWidth, askedHeight) = VideoDecoding.frameSize(width, height)
            assertEquals(width, askedWidth)
            assertTrue(askedHeight > height && askedHeight - height <= 3)
            assertEquals(0, askedHeight % 2)
        }
    }

    @Test
    fun `only counts playing as playing`() {
        assertEquals(250, VideoDecoding.played(1_000, 1_250))
        // A seek, in both directions
        assertEquals(0, VideoDecoding.played(1_000, 600_000))
        assertEquals(0, VideoDecoding.played(600_000, 1_000))
    }

    @Test
    fun `knows the codecs that never use the chip`() {
        listOf("VP90", "av01", "VP80 ").forEach { assertTrue(VideoDecoding.neverOnChip(it), it) }
        listOf("h264", "hevc", "mp4v", "", null).forEach { assertFalse(VideoDecoding.neverOnChip(it), it) }
    }

    @Test
    fun `tries VLC's own decoders after the chip`() {
        assertEquals(":codec=videotoolbox,dav1d,avcodec,any", VideoDecoding.chipOptions(tenBit = true).first())
        // Eight bits when VLC makes the colours, it is slow at ten
        assertTrue(VideoDecoding.chipOptions(tenBit = false).any { "420v" in it })
        assertFalse(VideoDecoding.chipOptions(tenBit = true).any { "420v" in it })
    }
}
