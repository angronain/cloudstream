package com.lagradost.cloudstream3.ui.home

import com.lagradost.cloudstream3.utils.ImageLoader
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeRowTest {
    @Test
    fun `a row prepares as many cards as it shows`() {
        // A TV of 1920 pixels has 2 pixels per dp, a card is 114 dp wide or 180 dp when it lies down
        assertEquals(9, HomeChildItemAdapter.cardsInRow(1920, 228))
        assertEquals(6, HomeChildItemAdapter.cardsInRow(1920, 360))
        assertEquals(4, HomeChildItemAdapter.cardsInRow(1080, 299))
        assertEquals(12, HomeChildItemAdapter.cardsInRow(3840, 100))
        assertEquals(2, HomeChildItemAdapter.cardsInRow(1920, 0))
    }

    @Test
    fun `posters in memory stay small on boxes with little of it`() {
        val mb = 1024L * 1024L
        assertEquals(128 * mb / 10, ImageLoader.memoryCacheSize(128))
        assertEquals(256 * mb / 10, ImageLoader.memoryCacheSize(256))
        assertEquals(32 * mb, ImageLoader.memoryCacheSize(512))
    }
}
