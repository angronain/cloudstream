package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.player.ChipFormats
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChipFormatsTest {
    private fun link(name: String, quality: Int): ExtractorLink = runBlocking {
        newExtractorLink("Source", name, "https://example.com/watch", ExtractorLinkType.VIDEO) { this.quality = quality }
    }

    private fun order(vararg links: Pair<String, Int>, chip: Boolean = true) = ChipFormats.first(links.map { link(it.first, it.second) }, chip).map { it.name }

    @Test
    fun `the format is read from the name, then from the file`() {
        assertEquals(false, ChipFormats.onChip("WEB-DL AV1 Opus", ""))
        assertEquals(true, ChipFormats.onChip("1080p x265", ""))
        assertEquals(true, ChipFormats.onChip("H.264", ""))
        assertEquals(false, ChipFormats.onChip("Server", "https://a.example/Film.2160p.AV1.mkv?x=x264"))
        assertNull(ChipFormats.onChip("Server", "https://av1.example/hevc/film.mp4"))
        assertNull(ChipFormats.onChip("AV1 or x264", ""))
        assertNull(ChipFormats.onChip("x264 10bit", ""))
        assertNull(ChipFormats.onChip("wav1", ""))
    }

    @Test
    fun `AV1 goes after a link of the same resolution that the chip can decode`() {
        assertEquals(listOf("x265", "AV1"), order("AV1" to 1080, "x265" to 1080))
        assertEquals(listOf("x265", "Server", "AV1"), order("AV1" to 1080, "Server" to 1080, "x265" to 1080))
    }

    @Test
    fun `never for a lower resolution, an unknown format or without the chip`() {
        assertEquals(listOf("AV1", "x265"), order("AV1" to 2160, "x265" to 1080))
        assertEquals(listOf("AV1", "Server"), order("AV1" to 1080, "Server" to 1080))
        assertEquals(listOf("AV1", "x265"), order("AV1" to 0, "x265" to 0))
        assertEquals(listOf("AV1", "x265"), order("AV1" to 1080, "x265" to 1080, chip = false))
    }
}
