package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.AnnotatedString
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.text.LineBreaks
import com.lagradost.cloudstream4.desktop.player.text.Reading
import com.lagradost.cloudstream4.desktop.player.text.ReadingRow
import com.lagradost.cloudstream4.desktop.player.text.SubtitleArea
import com.lagradost.cloudstream4.desktop.player.text.SubtitleBlock
import com.lagradost.cloudstream4.desktop.player.text.SubtitleFonts
import com.lagradost.cloudstream4.desktop.player.text.SubtitleLook
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlace
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlaces
import com.lagradost.cloudstream4.desktop.player.text.SubtitleRows
import com.lagradost.cloudstream4.desktop.player.text.SubtitleScene
import com.lagradost.cloudstream4.desktop.player.text.SubtitleSetting
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStage
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStyle
import com.lagradost.cloudstream4.desktop.player.text.Writing
import org.jetbrains.skia.Bitmap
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

    // Readings over the words

    private val chinese = "我们明天去电影院看电影，你觉得怎么样？"
    private val pinyin = listOf("我们" to "wǒmen", "明天" to "míngtiān", "去" to "qù", "电影院" to "diànyǐngyuàn", "看" to "kàn", "电影" to "diànyǐng", "你" to "nǐ", "觉得" to "juéde", "怎么样" to "zěnmeyàng").let { words ->
        var at = 0
        words.map { (word, text) -> chinese.indexOf(word, at).let { start -> at = start + word.length; Reading(start, at, text) } }
    }

    private fun style(size: Float, maxWidth: Float) = SubtitleStyle(size, maxWidth, SubtitleLook.Outline, Writing.Simplified)

    @Test
    fun readingsMoveTheirWordsApartInsteadOfTouching() {
        fun of(vararg values: Float) = floatArrayOf(*values)
        // They fit: nothing moves
        ReadingRow.spread(of(0f, 50f), of(40f, 90f), of(30f, 40f), 100f, 5f).run {
            assertEquals(listOf(0f, 0f), gaps.toList())
            assertEquals(listOf(5f, 50f), at.toList())
            assertEquals(0f to 100f, lead to width)
        }
        // Wider than their words, also before the first and after the last one
        ReadingRow.spread(of(0f, 20f, 40f), of(20f, 40f, 60f), of(30f, 40f, 30f), 60f, 5f).run {
            assertEquals(listOf(-5f, 30f, 75f), at.toList())
            assertEquals(listOf(0f, 20f, 20f), gaps.toList())
            assertEquals(5f, lead)
            assertEquals(110f, width)
            // Each still over the middle of its word
            assertEquals(20f + gaps[1] + 10f, at[1] + 20f)
        }
    }

    @Test
    fun aLineWithReadingsIsHigherAndItsWordsStayWhole() {
        for (size in listOf(20f, 61f)) SubtitleBlock(AnnotatedString(chinese), style(size, 5_000f)).use { plain ->
            SubtitleBlock(AnnotatedString(chinese), style(size, 5_000f), pinyin).use { block ->
                assertTrue(block.height > plain.height * 1.3f && block.width > plain.width)
                val words = pinyin.map { block.boxes(it.start, it.end).single() }
                words.zipWithNext { a, b -> assertTrue(a.right <= b.left + 0.5f, "$a $b") }
                assertTrue(words.first().left >= 0 && words.last().right <= block.width)
            }
            // In rows no wider than they may be, and never cut inside of a word
            for (max in listOf(6, 9, 13)) SubtitleBlock(AnnotatedString(chinese), style(size, size * max), pinyin).use { block ->
                assertTrue(block.fits, "$size $max")
                assertTrue(block.boxes(0, chinese.length).size >= 2)
                pinyin.forEach { assertEquals(1, block.boxes(it.start, it.end).size, "$max ${it.text}") }
            }
        }
    }

    @Test
    fun everythingIsPaintedWhereItWasMeasured() {
        /** From where to where something is painted between two heights, in the block */
        fun SubtitleBlock.painted(from: Float, to: Float): ClosedFloatingPointRange<Float> {
            val pixels = Bitmap.makeFromImage(assertNotNull(picture()))
            // Its outline is black, only the letters count
            val columns = (0 until pixels.width).filter { x -> (from.toInt() until to.toInt()).any { y -> pixels.getColor(x, y + around.toInt()).let { it ushr 24 > 200 && it and 0xff > 200 } } }
            return (columns.first() - around).toFloat()..(columns.last() - around).toFloat()
        }
        // The shorter one of two lines is in the middle
        SubtitleBlock(AnnotatedString("A much longer line\nshort"), SubtitleStyle(40f, 2_000f, SubtitleLook.Outline, Writing.Western)).use { block ->
            val short = block.painted(block.style.lineHeight, block.height)
            val box = block.boxes(19, 24).single()
            assertEquals(box.left, short.start, 5f)
            assertEquals(box.right, short.endInclusive, 5f)
            assertEquals(block.width / 2, box.center.x, 1f)
        }
        // The readings go from over the first word to over the last one
        SubtitleBlock(AnnotatedString(chinese), style(40f, 5_000f), pinyin).use { block ->
            val small = block.painted(0f, block.style.readingHeight * 0.8f)
            assertTrue(small.start < 10f && small.endInclusive > block.boxes(chinese.length - 4, chinese.length - 1).single().center.x, "$small")
        }
    }

    // Moved ones

    private val places = SubtitlePlaces(first = SubtitlePlace(0.7f, true))
    private fun SubtitleStage.bottomOf(isSecond: Boolean) = items.filter { it.isSecond == isSecond }.maxOf { it.at.y + it.block.height }
    private fun SubtitleStage.topOf(isSecond: Boolean) = items.filter { it.isSecond == isSecond }.minOf { it.at.y }

    @Test
    fun aMovedSubtitleStaysThereForAllItsLines() {
        SubtitleStage().use { stage ->
            stage.show(SubtitleScene(listOf(cue(0, 1, "The lantern is still lit"), cue(0, 1, "A sign", place = 8))), setting(), places)
            assertEquals(756f, stage.items.first { it.isMain }.let { it.at.y + it.block.height }, 1.5f)
            // Signs stay where the file has them
            assertEquals(1080f * SubtitleArea.MARGIN, stage.items.first { !it.isMain }.at.y, 1.5f)
            // Two lines go up from there
            stage.show(SubtitleScene(listOf(cue(2, 3, "The lantern\nis still lit"))), setting(), places)
            assertEquals(756f, stage.bottomOf(false), 1.5f)
            // Another size of the window, the same place in the picture
            stage.show(SubtitleScene(listOf(cue(2, 3, "Another"))), setting(window = Size(960f, 540f)), places)
            assertEquals(378f, stage.bottomOf(false), 1.5f)
        }
    }

    @Test
    fun movedOnesStayInTheWindowAndOutOfEachOthersWay() {
        SubtitleStage().use { stage ->
            val scene = SubtitleScene(listOf(cue(0, 1, "One\ntwo")), listOf(cue(0, 1, "Un\ndeux")))
            for (y in listOf(-1f, 0f, 0.3f, 0.5f, 0.97f, 2f)) for (other in listOf(-1f, 0.28f, 0.5f, 0.8f, 2f)) for (inset in listOf(0f, 200f)) {
                stage.show(scene, setting(bottomInset = inset), SubtitlePlaces(SubtitlePlace(y, y > 0.5f), SubtitlePlace(other, other > 0.5f)))
                val name = "$y $other $inset"
                assertTrue(stage.topOf(false) >= 0 && stage.bottomOf(false) <= 1080f - inset, name)
                assertTrue(stage.topOf(true) >= 0 && stage.bottomOf(true) <= 1080f - inset, name)
                assertTrue(stage.bottomOf(true) <= stage.topOf(false) + 1 || stage.bottomOf(false) <= stage.topOf(true) + 1, name)
            }
            // Only the first one was moved, onto the second
            stage.show(scene, setting(), SubtitlePlaces(first = SubtitlePlace(0.02f, false)))
            assertTrue(stage.topOf(true) >= stage.bottomOf(false) - 1)
        }
    }

    @Test
    fun aMovedOneCanStandInTheBlackBar() {
        val area = SubtitleArea(video, Size(1920f, 804f))
        SubtitleStage().use { stage ->
            stage.show(SubtitleScene(listOf(cue(0, 1, "Below the film"))), SubtitleSetting(area, 100, 13f, SubtitleLook.Outline), SubtitlePlaces(first = SubtitlePlace(1.1f, true)))
            assertEquals(138f + 804f * 1.1f, stage.bottomOf(false), 1.5f)
            // Put down where it stands it is the same place again
            val stand = assertNotNull(stage.stand(false))
            assertEquals(1.1f, stand.placeAt(stand.top, area).y, 0.003f)
            assertTrue(stand.normalTop < stand.top)
        }
    }
}
