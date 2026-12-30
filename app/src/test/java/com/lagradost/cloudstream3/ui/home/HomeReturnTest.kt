package com.lagradost.cloudstream3.ui.home

import android.content.ComponentCallbacks2
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.KeptView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeReturnTest {
    private data class Card(
        override val url: String,
        override val name: String = url,
        override val apiName: String = "",
        override var type: TvType? = null,
        override var posterUrl: String? = null,
        override var posterHeaders: Map<String, String>? = null,
        override var id: Int? = null,
        override var quality: SearchQuality? = null,
        override var score: Score? = null,
    ) : SearchResponse

    private fun row(vararg urls: String) = urls.map { Card(it) }

    @Test
    fun `the focus goes to the card that was opened, wherever it is now`() {
        val opened = CardPlace("c", "c", 2)
        assertEquals(2, opened.findIn(row("a", "b", "c", "d")))
        // What was just watched moves to the front
        assertEquals(0, opened.findIn(row("c", "a", "b", "d")))
        assertEquals(4, opened.findIn(row("x", "y", "a", "b", "c")))
    }

    @Test
    fun `without the card the focus goes to the one that took its place`() {
        val opened = CardPlace("c", "c", 2)
        assertEquals(2, opened.findIn(row("a", "b", "d", "e")))
        assertEquals(1, opened.findIn(row("a", "b")))
        assertNull(opened.findIn(row()))
    }

    @Test
    fun `two films at the same address are not the same card`() {
        val cards = listOf(Card("a", "One"), Card("a", "Two"))
        assertEquals(1, CardPlace("a", "Two", 0).findIn(cards))
    }

    @Test
    fun `of the pictures that do not fit, the largest go first`() {
        val pictures = listOf(8, 1, 1, 8, 2)
        fun over(limit: Long) = KeptView.overLimit(pictures, limit) { it.toLong() }
        assertEquals(emptyList<Int>(), over(20))
        assertEquals(listOf(8), over(19))
        assertEquals(listOf(8, 8), over(4))
        assertEquals(listOf(2, 8, 8), over(3))
        assertEquals(5, over(0).size)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `a hidden app only gives its pictures back, one in need everything`() {
        assertEquals(KeptView.Free.PICTURES, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(KeptView.Free.PICTURES, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertEquals(KeptView.Free.ALL, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertEquals(KeptView.Free.ALL, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertEquals(KeptView.Free.ALL, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(KeptView.Free.ALL, KeptView.whatToFree(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }
}
