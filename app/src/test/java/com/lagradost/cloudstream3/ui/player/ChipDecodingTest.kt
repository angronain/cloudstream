package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.ui.player.source_priority.ChipDecoding.chipFirst
import com.lagradost.cloudstream3.ui.player.source_priority.LinkVideo
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChipDecodingTest {
    private val hevc = "video/hevc"
    private val av1 = "video/av01"
    private val avc = "video/avc"
    private val vp9 = "video/x-vnd.on2.vp9"

    private fun read(
        name: String,
        url: String = "",
        resolution: Int? = null,
        type: ExtractorLinkType = ExtractorLinkType.VIDEO
    ) = LinkVideo.read(name, url, resolution, type)

    private class Chip(
        override val tenBit: Boolean?,
        private val largest: Int,
        private val fastest: Double = 60.0
    ) : LinkVideo.Chip {
        override fun canDecode(width: Int, height: Int, frameRate: Double?) =
            width <= largest * 16 / 9 && height <= largest && (frameRate ?: 0.0) <= fastest
    }

    /** H.264 and HEVC up to 1080p, HEVC without 10 bits, as many old boxes */
    private val oldBox = mapOf(avc to listOf(Chip(false, 1088)), hevc to listOf(Chip(false, 1088)))

    /** 4K in everything but AV1, with 60 pictures a second only up to 1080p */
    private val box = mapOf(
        avc to listOf(Chip(false, 2160, 30.0)), hevc to listOf(Chip(false, 1080), Chip(true, 2160, 30.0)),
        vp9 to listOf(Chip(null, 2160))
    )

    private fun Map<String, List<Chip>>.isSlow(video: LinkVideo) =
        video.isOnlyForProcessor { this[it].orEmpty() }

    private data class Link(val name: String, val priority: Int, val resolution: Int?)

    private fun order(vararg links: Link) = chipFirst(
        links.toList(), { it.priority }, { it.resolution }, { hevc in read(it.name).formats }
    ).map { it.name }

    @Test
    fun `the format is read from the name`() {
        assertEquals(setOf(hevc), read("HubCloud [WEB-DL.x265.AAC]").formats)
        assertEquals(setOf(hevc), read("Server 1 1080p HEVC").formats)
        assertEquals(setOf(hevc), read("H.265 | 4 GB").formats)
        assertEquals(setOf(av1), read("BluRay AV1 Opus").formats)
        assertEquals(setOf(avc), read("1080p x264").formats)
        assertEquals(setOf(avc, hevc), read("x264 and x265").formats)
        assertEquals(LinkVideo(), read("Server 1"))
        assertEquals(LinkVideo(), read("wav1 x2650 shevchenko advd hdrip 110bit"))
    }

    @Test
    fun `the format is read from the file, not from the rest of the address`() {
        assertEquals(setOf(hevc), read("Server", "https://a.example/Film.2160p.x265-GROUP.mkv?token=av1").formats)
        assertEquals(LinkVideo(), read("Server", "https://hevc.example/av1/film.mp4?format=hevc"))
        // The name of the link says it better than the file
        assertEquals(setOf(avc), read("x264", "https://a.example/x265.mkv").formats)
    }

    @Test
    fun `10 bits are read from the name`() {
        for (name in listOf("x265 10bit", "HEVC 10-bit", "10 bits", "HDR", "HDR10+", "x265.HDR10.mkv", "DV", "Dolby Vision", "Main 10", "Hi10P"))
            assertTrue(name, read(name).tenBit)
        for (name in listOf("x265 8bit", "HDR to SDR", "HDTV", "DVDRip", "10 GB", "8bit HDR"))
            assertFalse(name, read(name).tenBit)
        assertEquals(setOf(avc), read("Hi10P").formats)
    }

    @Test
    fun `pictures a second are read from the name`() {
        assertEquals(60.0, read("4K 60fps").frameRate!!, 0.0)
        assertEquals(23.976, read("23.976 fps").frameRate!!, 0.0)
        assertEquals(50.0, read("1080p50").frameRate!!, 0.0)
        assertEquals(60.0, read("1080p60fps").frameRate!!, 0.0)
        assertNull(read("1080p x264").frameRate)
        assertNull(read("30fps and 60fps").frameRate)
        assertNull(read("5 fps").frameRate)
    }

    @Test
    fun `a link that says nothing is never marked`() {
        assertFalse(emptyMap<String, List<Chip>>().isSlow(read("Server 1")))
        assertFalse(oldBox.isSlow(read("Server 1", resolution = 1080)))
    }

    @Test
    fun `nothing is marked when Android does not tell what it decodes`() {
        assertFalse(read("x265 10bit", resolution = 2160).isOnlyForProcessor { null })
        // It is certain only if all formats are known
        assertFalse(read("Server", resolution = 2160).isOnlyForProcessor { if (it == vp9) null else emptyList() })
    }

    @Test
    fun `the chip has to know the format and its bits`() {
        assertTrue(oldBox.isSlow(read("AV1")))
        assertFalse(oldBox.isSlow(read("x265", resolution = 1080)))
        assertTrue(oldBox.isSlow(read("x265 10bit", resolution = 1080)))
        assertFalse(box.isSlow(read("x265 10bit", resolution = 1080)))
        assertTrue(box.isSlow(read("Hi10P x264", resolution = 1080)))
        // This chip does not say if it knows 10 bits
        assertFalse(box.isSlow(read("VP9 HDR", resolution = 1080)))
    }

    @Test
    fun `the chip has to be large and fast enough`() {
        assertTrue(oldBox.isSlow(read("x265", resolution = 2160)))
        assertTrue(oldBox.isSlow(read("Server 1", resolution = 2160)))
        assertFalse(box.isSlow(read("x265 HDR", resolution = 2160)))
        assertTrue(box.isSlow(read("x265 HDR 60fps", resolution = 2160)))
        // One chip knows 10 bits, another 4K, that is not enough
        val two = mapOf(hevc to listOf(Chip(true, 1080), Chip(false, 2160)))
        assertTrue(two.isSlow(read("x265 10bit", resolution = 2160)))
    }

    @Test
    fun `of an unclear name every format has to be too much`() {
        assertFalse(oldBox.isSlow(read("x264 or AV1", resolution = 1080)))
        assertTrue(oldBox.isSlow(read("HEVC or AV1, 10bit", resolution = 1080)))
    }

    @Test
    fun `a stream in several sizes is only judged by its format`() {
        val hls = ExtractorLinkType.M3U8
        assertFalse(oldBox.isSlow(read("Server", resolution = 2160, type = hls)))
        assertFalse(oldBox.isSlow(read("x265", resolution = 2160, type = hls)))
        assertTrue(oldBox.isSlow(read("AV1", resolution = 1080, type = hls)))
    }

    @Test
    fun `the slow one goes behind the others of its resolution`() {
        assertEquals(
            listOf("x264 b", "c", "HEVC a", "HEVC d"),
            order(Link("HEVC a", 7, 1080), Link("x264 b", 7, 1080), Link("c", 7, 1080), Link("HEVC d", 7, 1080))
        )
    }

    @Test
    fun `priorities and other resolutions are left alone`() {
        val links = arrayOf(
            Link("HEVC preferred", 9, 1080), Link("x264", 7, 1080),
            Link("HEVC 720", 6, 720), Link("x264 480 of a better source", 6, 480)
        )
        assertEquals(links.map { it.name }, order(*links))
        // A link between the two keeps its place
        assertEquals(
            listOf("b", "720", "HEVC a"),
            order(Link("HEVC a", 7, 1080), Link("720", 7, 720), Link("b", 7, 1080))
        )
    }

    @Test
    fun `nothing moves when the resolution is not known`() {
        assertEquals(listOf("HEVC", "x264"), order(Link("HEVC", 5, null), Link("x264", 5, null)))
    }
}
