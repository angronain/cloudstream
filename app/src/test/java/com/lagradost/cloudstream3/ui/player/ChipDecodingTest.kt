package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.ui.player.source_priority.ChipDecoding.chipFirst
import com.lagradost.cloudstream3.ui.player.source_priority.ChipDecoding.heavyFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChipDecodingTest {
    private val hevc = "video/hevc"
    private val av1 = "video/av01"

    private data class Link(val name: String, val priority: Int, val resolution: Int?)

    private fun order(vararg links: Link) = chipFirst(
        links.toList(), { it.priority }, { it.resolution }, { heavyFormat(it.name, "") != null }
    ).map { it.name }

    @Test
    fun `the format is read from the name`() {
        assertEquals(hevc, heavyFormat("HubCloud [WEB-DL.x265.AAC]", ""))
        assertEquals(hevc, heavyFormat("Server 1 1080p HEVC", ""))
        assertEquals(hevc, heavyFormat("H.265 | 4 GB", ""))
        assertEquals(av1, heavyFormat("BluRay AV1 Opus", ""))
        assertNull(heavyFormat("1080p x264", ""))
        assertNull(heavyFormat("Server 1", ""))
    }

    @Test
    fun `the format is read from the file, not from the rest of the address`() {
        assertEquals(hevc, heavyFormat("Server", "https://a.example/Film.2160p.x265-GROUP.mkv?token=av1"))
        assertNull(heavyFormat("Server", "https://hevc.example/av1/film.mp4?format=hevc"))
        // The name of the link says it better than the file
        assertNull(heavyFormat("x264", "https://a.example/x265.mkv"))
    }

    @Test
    fun `parts of words and several formats at once say nothing`() {
        assertNull(heavyFormat("wav1 x2650 shevchenko", ""))
        assertNull(heavyFormat("x264 and x265", ""))
        assertNull(heavyFormat("HEVC or AV1", ""))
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
