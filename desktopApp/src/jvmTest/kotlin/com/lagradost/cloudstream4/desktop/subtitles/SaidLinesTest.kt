package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.AnnotatedString
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.ui.LineReview
import com.lagradost.cloudstream4.desktop.ui.ReviewedVideo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SaidLinesTest {
    private fun cue(start: Long, end: Long, text: String, top: Boolean = false) = SubtitleCue(start, end, AnnotatedString(text), top)
    private fun List<SaidLine>.texts() = map { it.first?.text to it.second?.text }

    private val first = SubtitleCues(listOf(cue(1_000, 3_000, "One"), cue(4_000, 6_000, "Two"), cue(10_000, 12_000, "Three")))

    @Test
    fun `one line after the other with what the second subtitle says to it`() {
        // Another file is never timed quite the same, and may have two lines where this one has one
        val second = SubtitleCues(listOf(cue(1_200, 3_300, "Un"), cue(4_100, 5_000, "Deux"), cue(5_000, 6_300, "et demi"), cue(7_000, 8_000, "Seul"), cue(11_900, 14_000, "Plus tard")))
        assertEquals(listOf("One" to "Un", "Two" to "Deux\net demi", "Three" to null), SaidLines.of(first, 0, second, 0).texts())
        assertEquals(listOf(null to "Un", null to "Deux"), SaidLines.of(null, 0, second, 0).texts().take(2))
        assertEquals(emptyList(), SaidLines.of(null, 0, null, 0))
    }

    @Test
    fun `goes by the time of the video when a subtitle was moved`() {
        val lines = SaidLines.of(first, 500, SubtitleCues(listOf(cue(0, 2_000, "Un"))), 1_500)
        assertEquals(1_500, lines[0].startMs)
        assertEquals("Un", lines[0].second?.text)
        assertNull(SaidLines.last(lines, 1_400))
        assertEquals(0, SaidLines.last(lines, 4_400))
        assertEquals(2, SaidLines.last(lines, 99_000))
    }

    @Test
    fun `signs are no lines and what is one line is shown once`() {
        val cues = SubtitleCues(
            listOf(cue(0, 5_000, "HARBOUR", top = true), cue(1_000, 2_000, "Hello"), cue(1_010, 2_500, "Who is there?"), cue(3_000, 3_500, "Me"), cue(3_500, 4_000, "Me"), cue(9_000, 9_500, "Me")),
        )
        assertEquals(listOf("Hello\nWho is there?", "Me", "Me"), SaidLines.of(cues, 0, null, 0).map { it.first?.text })
        // A file with nothing else
        assertEquals(1, SaidLines.of(SubtitleCues(listOf(cue(0, 5_000, "All at the top", top = true))), 0, null, 0).size)
    }

    // The view of them

    private class Video(override var timeMs: Long, override var isPlaying: Boolean = true) : ReviewedVideo {
        val asked = ArrayList<String>()
        override fun setPaused(paused: Boolean) {
            asked += if (paused) "pause" else "play"
            isPlaying = !paused
        }
        override fun seekTo(ms: Long) {
            asked += "seek $ms"
            timeMs = ms
        }
    }

    private val lines = SaidLines.of(first, 0, null, 0)

    @Test
    fun `shows the line that was missed and goes back to the film`() {
        // Nothing is said any more at 8 seconds
        val video = Video(8_000)
        val review = LineReview(video)
        assertFalse(review.onKey(LineReview.KEY))
        review.open()
        review.show(lines)
        assertEquals("Two", review.line?.first?.text)
        assertEquals("One", review.before?.first?.text)
        assertTrue(review.onKey(LineReview.KEY))
        assertFalse(review.isOpen)
        assertEquals(listOf("pause", "play"), video.asked)
        assertEquals(8_000, video.timeMs)
    }

    @Test
    fun `stays paused if it was`() {
        val video = Video(8_000, isPlaying = false)
        val review = LineReview(video)
        review.open()
        review.show(lines)
        review.onKey(Key.Escape)
        assertFalse(video.isPlaying)
        assertFalse(review.isOpen)
    }

    @Test
    fun `the arrows go through all lines and enter plays from the one shown`() {
        val video = Video(8_000, isPlaying = false)
        val review = LineReview(video)
        review.open()
        review.show(lines)
        repeat(5) { review.onKey(Key.DirectionLeft) }
        assertEquals("One", review.line?.first?.text)
        assertNull(review.before)
        repeat(5) { review.onKey(Key.DirectionDown) }
        assertEquals("Three", review.line?.first?.text)
        review.onKey(Key.DirectionUp)
        assertTrue(review.onKey(Key.Enter))
        assertEquals(listOf("pause", "seek 3850", "play"), video.asked)
        assertFalse(review.isOpen)
    }

    @Test
    fun `more lines that come in do not take the one away that is read`() {
        val review = LineReview(Video(5_000))
        review.open()
        assertNull(review.line)
        review.onKey(Key.DirectionLeft)
        review.show(lines.drop(1))
        assertEquals("Two", review.line?.first?.text)
        review.show(lines)
        assertEquals("Two", review.line?.first?.text)
        assertEquals("One", review.before?.first?.text)
        // Before anything was said there is the first one
        val early = LineReview(Video(0))
        early.open()
        early.show(lines)
        assertEquals("One", early.line?.first?.text)
        // The room or a phone plays on
        early.forget()
        assertFalse(early.isOpen)
    }
}
