package com.lagradost.cloudstream4.desktop.words

import androidx.compose.ui.geometry.Size
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.subtitles.words.AssDialogue
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryEntry
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionarySources
import com.lagradost.cloudstream4.desktop.subtitles.words.LiftedPlace
import com.lagradost.cloudstream4.desktop.subtitles.words.LineWord
import com.lagradost.cloudstream4.desktop.subtitles.words.Meaning
import com.lagradost.cloudstream4.desktop.subtitles.words.Speech
import com.lagradost.cloudstream4.desktop.subtitles.words.WordCard
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLine
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLines
import com.lagradost.cloudstream4.desktop.subtitles.words.WordMeaning
import com.lagradost.cloudstream4.desktop.subtitles.words.WordSpan
import com.lagradost.cloudstream4.desktop.subtitles.words.fileOfTrack
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WordLinesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val srt = """
        1
        00:00:01,000 --> 00:00:03,000
        You are <i>not</i> the one
        that I know.

        2
        00:00:02,000 --> 00:00:04,000
        {\an8}THE SIGN

        3
        00:00:20,000 --> 00:00:21,000
        What is it?
    """.trimIndent()

    private val ass = """
        [Script Info]
        PlayResY: 1080

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Arial,60,2,10,10,40,1
        Style: Sign,Arial,60,8,10,10,40,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,You are {\i1}not{\i0} there, are you?\NI know.
        Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\pos(100,200)}SHOP
        Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\k20}la{\k30}la
        Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\p1}m 0 0 l 10 10{\p0}
        Dialogue: 0,0:00:01.00,0:00:03.00,Sign,,0,0,0,,EXIT
    """.trimIndent()

    @Test
    fun `finds the line that is shown, or was a moment ago`() {
        val lines = WordLines.read(temp.newFile("a.srt").apply { writeText(srt) })
        assertEquals(WordLanguage.English, lines.latin)
        assertTrue(lines.canLookUp(setOf(WordLanguage.English)))
        assertFalse(lines.canLookUp(setOf(WordLanguage.French, WordLanguage.Chinese)))
        val spoken = WordLine("You are not the one\nthat I know.", 1_000)
        assertEquals(spoken, lines.at(1_500))
        // What is said comes before a sign
        assertEquals(spoken, lines.at(2_500))
        assertEquals(WordLine("THE SIGN", 2_000, top = true), lines.at(3_500))
        assertNull(lines.at(6_000))
        assertEquals("THE SIGN", lines.atOrBefore(6_000)?.text)
        assertNull(lines.atOrBefore(15_000))
        assertNull(lines.atOrBefore(500))
    }

    @Test
    fun `only what is said in an ass file can be clicked`() {
        val said = SubtitleCues.parse(WebVtt.convert(AssDialogue.only(ass))).at(2_000)
        assertEquals(listOf("You are not there, are you?\nI know."), said.map { it.text.text })
        assertEquals(srt, AssDialogue.only(srt))
    }

    @Test
    fun `the line comes up over the buttons and hides what is under it`() {
        val window = Size(1280f, 720f)
        // The video fills the window, VLC's line is behind the buttons
        val full = LiftedPlace.of(window, window, 1, 100, top = false, controls = 104f, reach = 56f)
        assertEquals(616f, full.edge)
        assertEquals(616f, full.to)
        assertEquals(560f, full.from)
        assertEquals(0f, full.height)
        // Black bars, two lines reach out over the buttons
        val wide = LiftedPlace.of(window, Size(1280f, 556f), 2, 100, top = false, controls = 104f, reach = 56f)
        assertEquals(616f, wide.edge)
        assertEquals(720f - 82 - 556 * 0.185f, 616f - wide.height, 0.5f)
        // A larger window has room for the whole line over the buttons
        val large = LiftedPlace.of(Size(3840f, 2160f), Size(3840f, 1600f), 1, 100, top = false, controls = 104f, reach = 56f)
        assertEquals(2160f - 280 - 56, large.edge)
        assertEquals(120f, large.height, 0.5f)
        val top = LiftedPlace.of(window, window, 1, 100, top = true, controls = 88f, reach = 56f)
        assertEquals(88f, top.from)
        assertEquals(144f, top.to)
    }

    @Test
    fun `saves all readings of a word, but not what it is a form of`() {
        val source = DictionarySources.all.first { it.id == "cedict" }
        fun entry(word: String, reading: String, vararg meanings: String) = DictionaryEntry(word, meanings.map { Meaning(it) }, reading)
        val span = WordSpan(0, 1)
        val card = WordCard(
            WordLine("行\n吧", 0), false, emptyList(), LineWord(span, WordLanguage.Chinese), listOf(span),
            WordMeaning(source, listOf(entry("行", "háng", "row"), entry("行", "xíng", "OK", "row"), entry("好", "hǎo", "good"))),
        )
        val saved = card.toSave(null, null, 5, 6)!!
        assertEquals("行", saved.word)
        assertEquals("háng, xíng", saved.reading)
        assertEquals(listOf("row", "OK"), saved.meanings)
        assertEquals("行 吧", saved.line)
        assertEquals("zh:行", saved.key)
        assertEquals(6, saved.due)
        assertNull(WordCard(card.line, false, emptyList(), card.word, listOf(span), null).toSave(null, null, 5, 6))
    }

    @Test
    fun `finds the downloaded file that vlc opened by itself`() {
        fun track(id: Int, name: String) = Track(id, name)
        val off = track(-1, "Disable")
        val files = listOf(SubtitleFile("en", "file:///films/a%20film.en.srt"), SubtitleFile("zh", "file:///films/a%20film.zh.srt"))
        val tracks = listOf(off, track(1, "Track 1 - [English]"), track(2, "Track 2 - [Chinese]"))
        assertEquals(File("/films/a film.en.srt"), fileOfTrack(tracks, 1, files))
        assertEquals(File("/films/a film.zh.srt"), fileOfTrack(tracks, 2, files))
        assertNull(fileOfTrack(tracks, -1, files))
        assertNull(fileOfTrack(tracks, 5, files))
        // It may be the one in the video
        assertNull(fileOfTrack(tracks + track(3, "Track 3 - [English]"), 1, files))
        assertNull(fileOfTrack(tracks, 1, listOf(SubtitleFile("en", "https://example.com/a.srt"))))
    }

    @Test
    fun `picks a plain voice of the right country`() {
        val voices = Speech.voices(
            """
            Albert              en_US    # Hello! My name is Albert.
            Samantha (English (US)) en_US    # Hello! My name is Samantha.
            Amélie              fr_CA    # Bonjour! Je m’appelle Amélie.
            Eddy (Chinese (Taiwan)) zh_TW    # 你好，我叫Eddy。
            Eddy (Chinese (China mainland)) zh_CN    # 你好！我叫Eddy。
            Anna                de_DE    # Hallo! Ich heiße Anna.
            """.trimIndent(),
        )
        assertEquals(mapOf(WordLanguage.English to "Samantha (English (US))", WordLanguage.French to "Amélie", WordLanguage.Chinese to "Eddy (Chinese (China mainland))"), voices)
    }
}
