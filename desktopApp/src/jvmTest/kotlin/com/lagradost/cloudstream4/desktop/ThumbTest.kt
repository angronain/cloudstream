package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.Thumb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThumbTest {
    private val rating = Rating(MediaEntry("Film", "https://example.com/film", "Example"), stars = 3.5f, updatedAt = 1)

    @Test
    fun olderLikesCountAsAThumbUp() {
        assertEquals(Thumb.Up, rating.copy(liked = true).opinion)
        assertNull(rating.opinion)
    }

    @Test
    fun olderVersionsStillSeeWhatIsLiked() {
        assertTrue(rating.with(Thumb.Up).liked)
        assertTrue(rating.with(Thumb.Love).liked)
        assertFalse(rating.copy(liked = true).with(Thumb.Down).liked)
    }

    @Test
    fun takingItBackLeavesTheStars() {
        val back = rating.copy(liked = true).with(null)
        assertNull(back.opinion)
        assertEquals(3.5f, back.stars)
    }

    @Test
    fun isReadBackFromTheFileAndFromOlderFiles() {
        val loved = rating.with(Thumb.Love)
        val json = mapper.writeValueAsString(loved)
        assertEquals(loved, mapper.readValue<Rating>(json))
        assertFalse("opinion" in json)
        val older = """{"media":{"name":"Film","url":"u","apiName":"a"},"stars":null,"liked":true,"updatedAt":5}"""
        assertEquals(Thumb.Up, mapper.readValue<Rating>(older).opinion)
    }
}
