package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.ui.Tightness
import com.lagradost.cloudstream4.desktop.ui.label
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class TightnessTest {
    /** Measures until nothing changes, as the row is drawn again after each step. Fails if that never ends. */
    private fun Tightness.settle(room: Int, widths: List<Int>): Int {
        repeat(10) {
            val before = level
            measured(before, widths[before], room)
            // Measured once more before it is drawn again
            measured(before, widths[before], room)
            if (level == before) return level
        }
        error("It goes back and forth at $room")
    }

    @Test
    fun `a row leaves out only as much as it has to, and brings it back`() {
        val widths = listOf(1200, 900, 760)
        val row = Tightness(steps = 2)
        assertEquals(0, row.settle(1280, widths))
        assertEquals(1, row.settle(1100, widths))
        assertEquals(2, row.settle(800, widths))
        // Smaller than anything it can do
        assertEquals(2, row.settle(500, widths))
        assertEquals(1, row.settle(900, widths))
        assertEquals(0, row.settle(1200, widths))
        (700..1300).forEach { room -> assertEquals(if (room >= 1200) 0 else if (room >= 900) 1 else 2, row.settle(room, widths)) }
    }

    @Test
    fun `a quality that is not known is not shown as 400p`() = runBlocking {
        suspend fun link(quality: Int): ExtractorLink = newExtractorLink("Test", "Test", "https://example.invalid/a.mp4") { this.quality = quality }
        assertEquals("Test", link(Qualities.Unknown.value).label())
        assertEquals("Test · 720p", link(720).label())
    }
}
