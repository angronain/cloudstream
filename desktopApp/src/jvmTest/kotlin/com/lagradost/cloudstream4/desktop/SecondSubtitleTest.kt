package com.lagradost.cloudstream4.desktop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.data.SUBTITLES_OFF
import com.lagradost.cloudstream4.desktop.player.SubtitleClock
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.ui.SecondPlace
import com.lagradost.cloudstream4.desktop.ui.secondPlace
import com.lagradost.cloudstream4.desktop.ui.videoSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecondSubtitleTest {
    private fun cue(start: Long, end: Long, text: String, top: Boolean = false) = SubtitleCue(start, end, AnnotatedString(text), top)
    private fun SubtitleCues.texts(ms: Long) = at(ms).map { it.text.text }
    private fun read(file: String) = SubtitleCues.parse(WebVtt.convert(file))

    // Lines

    @Test
    fun showsALineFromItsStartUntilItsEnd() {
        val cues = SubtitleCues(listOf(cue(1000, 2000, "a"), cue(2000, 3000, "b"), cue(5000, 6000, "c")))
        assertEquals(emptyList(), cues.texts(999))
        assertEquals(listOf("a"), cues.texts(1000))
        assertEquals(listOf("a"), cues.texts(1999))
        // One goes as the next comes, never both and never none
        assertEquals(listOf("b"), cues.texts(2000))
        assertEquals(emptyList(), cues.texts(3000))
        assertEquals(emptyList(), cues.texts(4000))
        assertEquals(listOf("c"), cues.texts(5500))
        assertEquals(emptyList(), cues.texts(9000))
        // Seeking back
        assertEquals(listOf("a"), cues.texts(1500))
        assertEquals(emptyList(), cues.texts(-500))
    }

    @Test
    fun showsLinesThatOverlap() {
        val cues = SubtitleCues(listOf(cue(3000, 4000, "short"), cue(1000, 9000, "long"), cue(5000, 6000, "later")))
        assertEquals(listOf("long", "short"), cues.texts(3500))
        assertEquals(listOf("long"), cues.texts(4500))
        assertEquals(listOf("long", "later"), cues.texts(5500))
        assertEquals(listOf("long"), cues.texts(8999))
    }

    @Test
    fun knowsWhenTheLinesChangeNext() {
        val cues = SubtitleCues(listOf(cue(1000, 9000, "long"), cue(3000, 4000, "short")))
        assertEquals(1000, cues.nextChange(0))
        assertEquals(3000, cues.nextChange(1000))
        assertEquals(4000, cues.nextChange(3000))
        assertEquals(9000, cues.nextChange(4000))
        assertNull(cues.nextChange(9000))
        assertNull(SubtitleCues(emptyList()).nextChange(0))
    }

    // Files

    @Test
    fun readsSubRipWithoutItsTags() {
        val cues = read("1\n00:00:01,000 --> 00:00:02,500\n<font color=\"#fff\">Hello</font> <i>you</i> & me\n<3\n\n2\n00:00:03,000 --> 00:00:04,000\n{\\an8}Top\n")
        val first = cues.at(1000).single()
        assertEquals("Hello you & me\n<3", first.text.text)
        assertEquals(2500, first.endMs)
        assertEquals("you", first.text.spanStyles.single { it.item.fontStyle == FontStyle.Italic }.let { first.text.text.substring(it.start, it.end) })
        assertEquals(listOf(false, true), listOf(first.top, cues.at(3000).single().top))
        assertEquals("Top", cues.texts(3000).single())
    }

    @Test
    fun readsWebVtt() {
        val cues = read("WEBVTT\n\nintro\n00:01.000 --> 00:02.000 line:10%\n<v Bob>Fish &amp; <c.yellow>chips</c>&nbsp;&#33;\n\n01:00:00.000 --> 01:00:01.000 line:90%\n{\\an8}Late\n")
        assertEquals("Fish & chips\u00A0!", cues.texts(1000).single())
        assertTrue(cues.at(1000).single().top)
        assertEquals("Late", cues.texts(3_600_000).single())
        assertTrue(!cues.at(3_600_000).single().top)
    }

    @Test
    fun readsAss() {
        val cues = read(
            "[Script Info]\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\i1\\pos(3,4)}Well, yes{\\i0}\\Nreally\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 10{\\p0}\n"
        )
        assertEquals(listOf("Well, yes\nreally"), cues.texts(1500))
    }

    @Test
    fun survivesTagsThatAreNotClosedInOrder() {
        assertEquals("a b c", SubtitleCues.styled("<i>a <b>b</i> c").text)
        assertEquals("a", SubtitleCues.styled("a</i>").text)
        assertEquals("&unknown; &#99999999;", SubtitleCues.styled("&unknown; &#99999999;").text)
    }

    // Time

    private val second = 1_000_000_000L

    /** Text is there at once, a picture takes a moment from VLC to the screen */
    private val late = 14L

    @Test
    fun goesOnBetweenTheTimesOfThePlayer() {
        val clock = SubtitleClock()
        clock.update(10_000, true, 1f, 0)
        assertEquals(10_000 - late, clock.at(0))
        assertEquals(10_250 - late, clock.at(second / 4))
        clock.update(10_500, true, 1f, second / 2)
        assertEquals(10_600 - late, clock.at(second * 6 / 10))
    }

    @Test
    fun doesNotFollowASingleTimeThatIsOff() {
        val clock = SubtitleClock()
        for (i in 0..8) clock.update(10_000L + i * 250 + if (i == 6) -50 else 0, true, 1f, i * second / 4)
        assertEquals(12_000 - late, clock.at(2 * second))
        clock.update(12_310, true, 1f, second * 9 / 4)
        assertEquals(12_250 - late, clock.at(second * 9 / 4))
        // But the video that hung for a moment, once the next time says the same
        clock.update(12_350, true, 1f, second * 10 / 4)
        clock.update(12_600, true, 1f, second * 11 / 4)
        assertEquals(12_850 - late, clock.at(second * 12 / 4))
    }

    @Test
    fun followsTheSpeed() {
        val clock = SubtitleClock()
        clock.update(10_000, true, 2f, 0)
        assertEquals(10_500 - 2 * late, clock.at(second / 4))
        // Slowed down before the player gave another time
        clock.update(10_000, true, 0.5f, second / 4)
        assertEquals(10_625 - late / 2, clock.at(second / 2))
    }

    @Test
    fun staysWhereItWasPaused() {
        val clock = SubtitleClock()
        clock.update(10_000, true, 1f, 0)
        // The player's last time is 0.4 s old by then, and the picture that was on its way still comes
        clock.update(10_000, false, 1f, second * 4 / 10)
        assertEquals(10_400, clock.at(5 * second))
        clock.update(10_000, true, 1f, 5 * second)
        assertEquals(10_500 - late, clock.at(5 * second + second / 10))
    }

    @Test
    fun jumpsWhenSeekingAndNotForSmallCorrections() {
        val clock = SubtitleClock()
        clock.update(10_000, true, 1f, 0)
        assertEquals(10_400 - late, clock.at(second * 4 / 10))
        // 50 ms behind what was expected: waits instead of going back
        clock.update(10_350, true, 1f, second * 4 / 10)
        assertEquals(10_400 - late, clock.at(second * 4 / 10))
        assertEquals(10_450 - late, clock.at(second / 2))
        clock.update(3_000, true, 1f, second)
        assertEquals(3_000 - late, clock.at(second))
        // Also while paused, however small the step
        clock.update(3_000, false, 1f, second)
        clock.update(2_900, false, 1f, 2 * second)
        assertEquals(2_900, clock.at(2 * second))
    }

    @Test
    fun waitsWithAStalledStream() {
        val clock = SubtitleClock()
        clock.update(10_000, true, 1f, 0)
        assertEquals(11_500 - late, clock.at(60 * second))
    }

    // Language

    @Test
    fun picksTheSecondLanguage() {
        fun second(setting: String?, ofShow: String? = null, firstOfShow: String? = null, vararg first: String) =
            SubtitleLanguage.secondOf(setting, ofShow, firstOfShow, first.toList())
        assertEquals("fr", second("fr", first = arrayOf("en")))
        assertEquals("fr", second("fr"))
        // Off by default
        assertNull(second("", first = arrayOf("en")))
        assertNull(second(null))
        // Never the language of the first one, wanted or shown
        assertNull(second("fr", first = arrayOf("en", "fr")))
        assertNull(second("pt-br", first = arrayOf("pt")))
        // The choice made in the show counts more than the setting
        assertEquals("ja", second("fr", ofShow = "ja", first = arrayOf("en")))
        assertEquals("ja", second(null, ofShow = "ja", first = arrayOf("en")))
        assertNull(second("fr", ofShow = SUBTITLES_OFF, first = arrayOf("en")))
        // Subtitles turned off in the show turn off the automatic one too
        assertNull(second("fr", firstOfShow = SUBTITLES_OFF))
    }

    // Place

    @Test
    fun staysAwayFromTheFirstSubtitle() {
        assertEquals(SecondPlace.Top, secondPlace(emptyList()))
        assertEquals(SecondPlace.Top, secondPlace(listOf(cue(0, 1, "a"))))
        assertEquals(SecondPlace.Bottom, secondPlace(listOf(cue(0, 1, "a", top = true))))
        assertEquals(SecondPlace.Middle, secondPlace(listOf(cue(0, 1, "a", top = true), cue(0, 1, "b"))))
    }

    @Test
    fun staysInsideThePicture() {
        val window = Size(1600f, 1000f)
        assertEquals(Size(1600f, 900f), videoSize(window, 16f / 9))
        assertEquals(Size(500f, 1000f), videoSize(window, 0.5f))
        assertEquals(window, videoSize(window, null))
    }
}
