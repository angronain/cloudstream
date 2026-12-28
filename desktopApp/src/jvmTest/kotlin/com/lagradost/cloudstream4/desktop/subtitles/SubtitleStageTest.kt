package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.AnnotatedString
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.text.LineBreaks
import com.lagradost.cloudstream4.desktop.player.text.SubtitleArea
import com.lagradost.cloudstream4.desktop.player.text.SubtitleBlock
import com.lagradost.cloudstream4.desktop.player.text.SubtitleFonts
import com.lagradost.cloudstream4.desktop.player.text.SubtitleLook
import com.lagradost.cloudstream4.desktop.player.text.SubtitleRows
import com.lagradost.cloudstream4.desktop.player.text.SubtitleScene
import com.lagradost.cloudstream4.desktop.player.text.SubtitleSetting
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStage
import com.lagradost.cloudstream4.desktop.player.text.Writing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SubtitleStageTest {
    // Breaking lines, as if every character was one wide and Chinese ones two

    private fun broken(text: String, max: Int, locale: String = "en"): List<String> {
        fun width(part: String) = part.sumOf { (if (it > '\u2E80') 2 else 1).toInt() }.toFloat()
        val pieces = LineBreaks.pieces(text, locale)
        val ends = LineBreaks.choose(
            FloatArray(pieces.size) { width(text.substring(pieces[it].start, pieces[it].end)) },
            FloatArray(pieces.size) { i -> text.substring(pieces[i].start, pieces[i].end).let { width(it) - width(it.trimEnd()) } },
            FloatArray(pieces.size) { pieces[it].bonus }, max.toFloat(),
        )
        var from = 0
        return ends.map { last -> text.substring(from, pieces[last].end).trim().also { from = pieces[last].end } }
    }

    @Test
    fun breaksIntoLinesOfAboutTheSameLength() {
        assertEquals(listOf("It fits."), broken("It fits.", 20))
        assertEquals(listOf("one two three four", "five six seven eight"), broken("one two three four five six seven eight", 30))
        // As few lines as fit, and a word that is too long alone
        assertEquals(listOf("a", "unbelievablylongword", "b"), broken("a unbelievablylongword b", 10))
    }

    @Test
    fun keepsTogetherWhatBelongsTogether() {
        // Not "the" at the end, and rather after a comma
        assertEquals(listOf("We could not find", "the old lighthouse keeper"), broken("We could not find the old lighthouse keeper", 28))
        assertEquals(listOf("When it rains,", "we stay in the kitchen"), broken("When it rains, we stay in the kitchen", 26))
        // The space before a French mark or inside of quotes is no place to break
        for (max in 6..30) {
            val lines = broken("Il a dit « bonjour » à qui ? Mais à toi !", max, "fr")
            assertTrue(lines.none { it.first() in "?!»" || it.last() == '«' }, "$max $lines")
        }
    }

    @Test
    fun breaksChineseBetweenWordsAndAfterCommas() {
        val text = "我们明天去电影院看电影，你觉得怎么样？"
        assertEquals(listOf("我们明天去电影院看电影，", "你觉得怎么样？"), broken(text, 26, "zh-Hans"))
        for (max in 10..36) {
            val lines = broken(text, max, "zh-Hans")
            assertTrue(lines.none { it.first() in "，？" }, "$max $lines")
            if (max >= 14) assertTrue(lines.none { it.endsWith("电") || it.endsWith("觉") }, "$max $lines")
        }
        // A space stands for a comma in many files
        assertEquals(listOf("今天下雨了 不过没关系", "我们在家里做饭"), broken("今天下雨了 不过没关系 我们在家里做饭", 26, "zh-Hans"))
    }

    // Writing

    @Test
    fun tellsWritingsApart() {
        fun of(vararg lines: String) = Writing.of(lines.asSequence())
        assertEquals(Writing.Western, of("Bonjour", "Привет"))
        assertEquals(Writing.Simplified, of("你们来这里吗"))
        assertEquals(Writing.Traditional, of("你們來這裡嗎"))
        assertEquals(Writing.Japanese, of("明日は雨が降るでしょう"))
        assertEquals(Writing.Korean, of("내일은 비가 올 거예요"))
        assertTrue(SubtitleBlock.isRightToLeft("- שלום"))
        assertFalse(SubtitleBlock.isRightToLeft("- Hello שלום"))
        assertTrue(SubtitleBlock.isDialogue("- One?\n- Two."))
        assertFalse(SubtitleBlock.isDialogue("- One?\nTwo - three"))
    }

    @Test
    fun hasAFontForEachLanguageOnEachSystem() {
        for (os in OperatingSystem.entries) {
            assertTrue(SubtitleFonts.wanted(Writing.Western, os).isNotEmpty())
            for (writing in Writing.entries) assertTrue(SubtitleFonts.wanted(writing, os).containsAll(SubtitleFonts.wanted(Writing.Western, os)))
        }
    }

    // Places

    private val video = Size(1920f, 1080f)

    @Test
    fun usesTheBlackBarWhenThereIsRoom() {
        val wide = Size(1920f, 804f)
        assertEquals(1080f - 1080f * SubtitleArea.MARGIN, SubtitleArea(video, video, inBar = true).bottom(60f))
        // 138 pixels below the film: two lines fit, and are in the middle of it
        assertEquals(1080f - 9f, SubtitleArea(video, wide, inBar = true).bottom(60f))
        val inPicture = 1080f - 138f - 804f * SubtitleArea.MARGIN
        assertEquals(inPicture, SubtitleArea(video, wide).bottom(60f))
        assertEquals(inPicture, SubtitleArea(video, wide, inBar = true).bottom(80f))
        // Never behind the buttons
        assertEquals(870f, SubtitleArea(video, wide, bottomInset = 210f, inBar = true).bottom(60f))
    }

    @Test
    fun staysBelowTheTitleAndAboveTheFirstSubtitle() {
        val window = Size(1600f, 1000f)
        val picture = Size(1600f, 800f)
        fun top(inset: Float) = SubtitleArea(window, picture, topInset = inset).top(100f)
        assertEquals(128f, top(0f))
        // The controls only push it when they reach over the picture
        assertEquals(128f, top(92f))
        assertEquals(200f, top(200f))
        assertEquals(440f, top(900f))
    }

    @Test
    fun aLineKeepsItsPlaceWhileOthersComeAndGo() {
        // The first of two that come together is read first
        assertEquals(listOf(50f, 0f), SubtitleRows.place(listOf(40f, 50f), emptyMap(), fromBottom = true))
        assertEquals(listOf(0f, 40f), SubtitleRows.place(listOf(40f, 50f), emptyMap(), fromBottom = false))
        // One that comes later goes above, and stays there alone
        assertEquals(listOf(0f, 40f), SubtitleRows.place(listOf(40f, 50f), mapOf(0 to 0f), fromBottom = true))
        assertEquals(listOf(40f), SubtitleRows.place(listOf(50f), mapOf(0 to 40f), fromBottom = true))
        // The next one takes the free place below if it fits
        assertEquals(listOf(40f, 0f), SubtitleRows.place(listOf(50f, 40f), mapOf(0 to 40f), fromBottom = true))
        assertEquals(listOf(40f, 90f), SubtitleRows.place(listOf(50f, 60f), mapOf(0 to 40f), fromBottom = true))
    }

    private fun cue(start: Long, end: Long, text: String, place: Int = 2) = SubtitleCue(start, end, AnnotatedString(text), place >= 7, place)
    private fun setting(bottomInset: Float = 0f, scale: Int = 100, window: Size = video) = SubtitleSetting(SubtitleArea(window, window, bottomInset = bottomInset), scale, 13f, SubtitleLook.Outline)

    @Test
    fun paintsALineOnceAndOnlyMovesItAfterThat() {
        SubtitleStage().use { stage ->
            val lantern = cue(0, 1, "The lantern is still lit")
            stage.prepare(SubtitleScene(listOf(lantern)), setting())
            stage.show(SubtitleScene(listOf(lantern)), setting())
            val item = stage.items.single()
            val picture = assertNotNull(item.block.picture())
            assertEquals(video.height * (1 - SubtitleArea.MARGIN) - item.block.height, item.at.y, 1f)
            // The buttons come up
            stage.show(SubtitleScene(listOf(lantern)), setting(bottomInset = 200f))
            val moved = stage.items.single()
            assertTrue(moved.at.y + moved.block.height <= video.height - 200f)
            assertSame(picture, moved.block.picture())
            // Gone, and what it was painted into with it
            stage.show(SubtitleScene(), setting())
            stage.prepare(SubtitleScene(), setting())
            stage.show(SubtitleScene(listOf(cue(2, 3, "Another one"))), setting())
            assertNull(item.block.picture())
        }
    }

    @Test
    fun makesLongTextSmallerBeforeItCoversThePicture() {
        SubtitleStage().use { stage ->
            val long = cue(0, 1, List(40) { "a rather long story" }.joinToString(" "))
            stage.show(SubtitleScene(listOf(long), listOf(long.copy(startMs = 5))), setting(scale = 200))
            val (first, second) = stage.items
            assertTrue(second.isSecond && second.at.y + second.block.height <= first.at.y)
            assertTrue(first.at.y > 0 && first.block.width <= video.width * 0.92f)
        }
    }

    @Test
    fun knowsWhereEachWordIs() {
        val text = "- Is it far?\n- Not by boat."
        SubtitleStage().use { stage ->
            stage.show(SubtitleScene(listOf(cue(0, 1, text))), setting())
            val block = stage.items.single().block
            val (far) = block.boxes(text.indexOf("far"), text.indexOf("far") + 3)
            val (boat) = block.boxes(text.indexOf("boat"), text.indexOf("boat") + 4)
            assertTrue(far.bottom <= boat.top && far.width > 0 && boat.right <= block.width)
            // Two speakers start below each other
            assertEquals(block.boxes(0, 1).single().left, block.boxes(text.indexOf('\n') + 1, text.indexOf('\n') + 2).single().left)
            assertEquals(2, block.boxes(0, text.length).size)
        }
    }
}
