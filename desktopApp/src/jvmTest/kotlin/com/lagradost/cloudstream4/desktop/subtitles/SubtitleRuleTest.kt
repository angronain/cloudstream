package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.text.SubtitleRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which files the app draws and which it leaves to VLC */
class SubtitleRuleTest {
    private fun ass(vararg events: String, styles: String = "Style: Default,Arial,&H00FFFFFF,0,2\nStyle: Up,Arial,&H00FFFFFF,-1,8") =
        "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\nFormat: Name, Fontname, PrimaryColour, Italic, Alignment\n$styles\n\n" +
            "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" + events.joinToString("\n") { "Dialogue: 0,0:00:01.00,0:00:02.50,$it" }

    private fun srt(text: String) = "1\n00:00:01,000 --> 00:00:02,000\n$text\n"

    @Test
    fun drawsOrdinaryFiles() {
        assertEquals("Hello", SubtitleRule.lines(srt("Hello"))!!.cues.single().text.text)
        assertEquals("Hello", SubtitleRule.lines("WEBVTT\n\n00:01.000 --> 00:02.000 line:90% position:50% align:middle\nHello\n")!!.cues.single().text.text)
        val cue = SubtitleRule.lines(ass("Default,,0,0,0,,Well, {\\i1}yes{\\i0} & <no>\\Nreally", "Up,,0,0,0,,A sign"))!!.cues.first()
        assertEquals("Well, yes & <no>\nreally", cue.text.text)
        assertEquals("yes", cue.text.spanStyles.single().let { cue.text.text.substring(it.start, it.end) })
        assertEquals(1000L to 2500L, cue.startMs to cue.endMs)
    }

    @Test
    fun leavesWhatHasALookOfItsOwnToVlc() {
        for (look in listOf("{\\pos(10,20)}Shop", "{\\an8\\move(1,2,3,4)}Shop", "{\\k20}la{\\k30}la", "{\\kf20}la", "{\\p1}m 0 0 l 1 1{\\p0}", "{\\frz20}Shop", "{\\t(\\fs40)}Shop", "{\\clip(1,2,3,4)}Shop", "{\\c&H0000FF&}Shop")) {
            assertNull(SubtitleRule.lines(ass("Default,,0,0,0,,Hello", "Default,,0,0,0,,$look")), look)
        }
        assertNull(SubtitleRule.lines(ass("Default,,0,0,0,Banner;30,Hello")))
        // Two people in two colours, but not a style nobody uses
        val styles = "Style: Default,Arial,&H00FFFFFF,0,2\nStyle: Other,Arial,&H0000FFFF,0,2"
        assertNull(SubtitleRule.lines(ass("Default,,0,0,0,,Hello", "Other,,0,0,0,,Hi", styles = styles)))
        assertNotNull(SubtitleRule.lines(ass("Default,,0,0,0,,Hello", styles = styles)))
        assertNull(SubtitleRule.lines("WEBVTT\n\n00:01.000 --> 00:02.000 vertical:rl\n你好\n"))
        // Fading and a larger font change nothing about reading it
        assertNotNull(SubtitleRule.lines(ass("Default,,0,0,0,,{\\fad(200,200)\\fs50}Hello")))
    }

    @Test
    fun leavesWhatItCannotReadToVlc() {
        assertNull(SubtitleRule.lines(""))
        assertNull(SubtitleRule.lines("{100}{200}Hello"))
        assertNull(SubtitleRule.lines("# VobSub index file, v7\ntimestamp: 00:00:01:000, filepos: 000000000\n"))
    }

    @Test
    fun knowsWhereLinesGo() {
        fun place(text: String) = SubtitleRule.lines(text)!!.cues.single().let { it.place to it.top }
        assertEquals(2 to false, place(srt("Hello")))
        assertEquals(8 to true, place(srt("{\\an8}Hello")))
        assertEquals(4 to false, place(srt("{\\an4}Hello")))
        assertEquals(8 to true, place(ass("Up,,0,0,0,,Hello")))
        assertEquals(1 to false, place(ass("Up,,0,0,0,,{\\an1}Hello")))
        // Old files count the places in another way
        assertEquals(8 to true, place(ass("Default,,0,0,0,,{\\a6}Hello")))
        assertEquals(7 to true, place("WEBVTT\n\n00:01.000 --> 00:02.000 line:5% position:10%\nHello\n"))
        assertEquals(3 to false, place("WEBVTT\n\n00:01.000 --> 00:02.000 line:85% position:90%\nHello\n"))
        assertEquals(2 to false, place("WEBVTT\n\n00:01.000 --> 00:02.000 align:start line:-1\nHello\n"))
    }

    @Test
    fun keepsColoursOneCanRead() {
        fun colour(text: String) = SubtitleRule.lines(text)!!.cues.single().text.spanStyles.singleOrNull()?.item?.color
        assertEquals(Color(0xffffff00), colour(srt("<font color=\"#FFFF00\">Hello</font> you")))
        assertEquals(Color.Cyan, colour(srt("<font color=cyan>Hello</font>")))
        assertEquals(Color.Yellow, colour("WEBVTT\n\n00:01.000 --> 00:02.000\n<c.yellow.bg_black>Hello</c>\n"))
        assertEquals(Color.Unspecified, colour(srt("<font color=\"#000000\">Hello</font>")))
        val italic = SubtitleRule.lines(ass("Up,,0,0,0,,Hello"))!!.cues.single().text
        assertTrue(italic.spanStyles.isNotEmpty() && italic.spanStyles.all { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun endsALineWhenTheNextOneComesRightThen() {
        fun cue(start: Long, end: Long, text: String) = SubtitleCue(start, end, AnnotatedString(text))
        val cues = SubtitleRule.withoutTouching(listOf(cue(0, 1040, "a"), cue(1000, 3000, "b"), cue(1000, 3000, "c"), cue(2000, 4000, "d"), cue(3950, 4100, "e")))
        // Two that talk at once, and one who starts in the middle, stay as they are
        assertEquals(listOf(1000L, 3000L, 3000L, 3950L, 4100L), cues.map { it.endMs })
    }
}
