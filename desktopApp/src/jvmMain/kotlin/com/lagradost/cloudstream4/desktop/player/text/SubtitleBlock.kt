package com.lagradost.cloudstream4.desktop.player.text

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.FontHinting
import org.jetbrains.skia.FontSlant
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.PathBuilder
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.paragraph.Alignment
import org.jetbrains.skia.paragraph.BaselineMode
import org.jetbrains.skia.paragraph.DecorationStyle
import org.jetbrains.skia.paragraph.Direction
import org.jetbrains.skia.paragraph.Paragraph
import org.jetbrains.skia.paragraph.ParagraphBuilder
import org.jetbrains.skia.paragraph.ParagraphStyle
import org.jetbrains.skia.paragraph.PlaceholderAlignment
import org.jetbrains.skia.paragraph.PlaceholderStyle
import org.jetbrains.skia.paragraph.RectHeightMode
import org.jetbrains.skia.paragraph.RectWidthMode
import org.jetbrains.skia.paragraph.TextStyle
import kotlin.math.ceil
import kotlin.math.floor

/** What keeps the text apart from the picture behind it */
enum class SubtitleLook { Outline, Shadow, Box }

/** How subtitles are drawn: letters of [size] pixels, in lines no wider than [maxWidth] */
internal data class SubtitleStyle(val size: Float, val maxWidth: Float, val look: SubtitleLook, val writing: Writing) {
    val lineHeight: Float get() = size * LINE
    /** Letters of the readings, and what they add to the height of a line that has some */
    val readingSize: Float get() = size * READING
    val readingHeight: Float get() = readingSize * 1.15f

    companion object {
        const val LINE = 1.2f
        private const val READING = 0.48f
    }
}

/**
 * One line of a subtitle file as it is drawn, in one or more lines on the screen. It is made once, and then painted once
 * into a picture of its own. Any thread can do that, but Skia's fonts take one at a time.
 */
internal class SubtitleBlock(val text: AnnotatedString, val style: SubtitleStyle, readings: List<Reading> = emptyList()) : AutoCloseable {
    /** A line on the screen. The characters from [start] to [end], [x] and [y] in the block. Its letters start [lead] after [x]. */
    private class Line(val laid: Laid, val x: Float, val y: Float, val height: Float) {
        val start get() = laid.start
        val end get() = laid.end
        val lead get() = laid.lead
        val width get() = laid.width
    }

    /** The characters of a line with [gaps] before some of them, by where those are, and the [readings] with how far from the first letter */
    private class Laid(val start: Int, val end: Int, val paragraph: Paragraph, val width: Float, val lead: Float = 0f, val gaps: Map<Int, Float> = emptyMap(), val readings: List<Triple<Reading, Paragraph, Float>> = emptyList()) {
        /** A gap counts as a character for Skia. The one before [at] is only part of what comes before with [after]. */
        fun place(at: Int, after: Boolean): Int = at - start + gaps.keys.count { if (after) it <= at else it < at }
    }

    /** Broken files have a whole chapter in one line, which would take long to lay out and nobody could read */
    private val plain = text.text.take(LONGEST)
    /** Arabic and Hebrew start at the right, whatever the app's language is */
    private val isRightToLeft = isRightToLeft(plain)
    /** Lines of two speakers start below each other, else one does not see where the second one begins */
    private val isDialogue = isDialogue(plain)

    /** Those of whole words of Chinese, which is never written from the right */
    private val readings = if (isRightToLeft) emptyList() else readings.filter { it.start < it.end && it.end <= plain.length }

    private val lines: List<Line>
    val width: Float
    val height: Float
    /** False when something in it is wider than allowed, a very long word */
    val fits: Boolean

    init {
        val made = synchronized(SubtitleFonts) { ranges().map { (start, end) -> laid(start, end) } }
        width = made.maxOfOrNull { it.width } ?: 0f
        fits = width <= style.maxWidth * 1.01f
        var y = 0f
        lines = made.map { laid ->
            val x = if (!isDialogue) (width - laid.width) / 2 else if (isRightToLeft) width - laid.width else 0f
            val high = style.lineHeight + if (laid.readings.isEmpty()) 0f else style.readingHeight
            Line(laid, x, y, high).also { y += high }
        }
        height = y
    }

    private fun laid(start: Int, end: Int): Laid {
        val natural = paragraph(start, end, outline = false)
        val own = readings.filter { it.start >= start && it.end <= end }
        if (own.isEmpty()) return Laid(start, end, natural, natural.width())
        val small = own.map { reading(it, outline = false) }
        val words = own.map { natural.span(it.start - start, it.end - start) }
        val row = ReadingRow.spread(
            FloatArray(own.size) { words[it].start }, FloatArray(own.size) { words[it].endInclusive }, FloatArray(own.size) { small[it].width() },
            natural.width(), style.readingSize * READING_SPACE,
        )
        val gaps = own.indices.filter { row.gaps[it] > 0f }.associate { own[it].start to row.gaps[it] }
        val paragraph = if (gaps.isEmpty()) natural else paragraph(start, end, outline = false, gaps).also { natural.close() }
        return Laid(start, end, paragraph, row.width, row.lead, gaps, own.indices.map { Triple(own[it], small[it], row.at[it]) })
    }

    /** From where to where the characters are, 0 to 0 for none */
    private fun Paragraph.span(from: Int, to: Int): ClosedFloatingPointRange<Float> {
        val rects = if (from >= to) emptyArray() else getRectsForRange(from, to, RectHeightMode.MAX, RectWidthMode.TIGHT)
        return if (rects.isEmpty()) 0f..0f else rects.minOf { it.rect.left }..rects.maxOf { it.rect.right }
    }

    private fun Paragraph.width() = maxIntrinsicWidth

    /** The characters of each line on the screen */
    private fun ranges(): List<Pair<Int, Int>> {
        val own = buildList {
            var start = 0
            plain.split('\n').forEach { line ->
                if (line.isNotBlank()) add(start to start + line.length)
                start += line.length + 1
            }
        }
        val broken = own.map { (start, end) -> broken(start, end) }
        if (broken.all { it.size == 1 }) return own
        // Broken for a smaller screen by whoever wrote it: starting over beats a single word on a line of its own.
        // Not for two people, or two languages below each other.
        val mixes = own.map { (start, end) -> plain.substring(start, end).any(::isEastAsian) }.distinct().size > 1
        return if (own.size > 1 && !isDialogue && !mixes) broken(own.first().first, own.last().second) else broken.flatten()
    }

    private fun broken(start: Int, end: Int): List<Pair<Int, Int>> {
        val part = plain.substring(start, end)
        val whole = laid(start, end)
        val pieces = try {
            if (whole.width <= style.maxWidth) return listOf(start to end)
            // A reading is above its whole word, and may stick out on both sides of a line
            val inside = whole.readings.flatMapTo(HashSet()) { (reading) -> reading.start - start + 1 until reading.end - start }
            val max = style.maxWidth - if (whole.readings.isEmpty()) 0f else style.size * READING_ROOM
            val pieces = LineBreaks.pieces(part, style.writing.locale, inside)
            fun width(from: Int, to: Int): Float {
                if (from >= to) return 0f
                val first = whole.place(start + from, after = true)
                val rects = whole.paragraph.getRectsForRange(first, whole.place(start + to, after = false), RectHeightMode.MAX, RectWidthMode.TIGHT)
                return rects.sumOf { (it.rect.right - it.rect.left).toDouble() }.toFloat() + (whole.gaps[start + from] ?: 0f)
            }
            pieces to LineBreaks.choose(
                FloatArray(pieces.size) { width(pieces[it].start, pieces[it].end) },
                FloatArray(pieces.size) { i -> width(pieces[i].start + part.substring(pieces[i].start, pieces[i].end).trimEnd().length, pieces[i].end) },
                FloatArray(pieces.size) { pieces[it].bonus },
                max,
            )
        } finally {
            whole.close()
        }
        var first = 0
        return pieces.second.map { last ->
            val from = pieces.first[first].start
            first = last + 1
            // What it is broken at is not part of either line
            val shown = part.substring(from, pieces.first[last].end)
            val skipped = shown.length - shown.trimStart().length
            start + from + skipped to start + from + shown.trimEnd().length.coerceAtLeast(skipped)
        }.filter { it.first < it.second }
    }

    private fun Laid.close() {
        paragraph.close()
        readings.forEach { it.second.close() }
    }

    /** [reading] in the colour of the word under it */
    private fun reading(reading: Reading, outline: Boolean): Paragraph {
        val made = TextStyle()
        made.fontFamilies = SubtitleFonts.of(style.writing, reading.text)
        made.fontSize = style.readingSize
        made.fontEdging = FontEdging.ANTI_ALIAS
        made.fontHinting = FontHinting.NONE
        made.subpixel = true
        made.fontStyle = FontStyle(500, 5, FontSlant.UPRIGHT)
        if (outline) made.foreground = stroke(style.readingSize)
        else made.color = (text.spanStyles.lastOrNull { it.start <= reading.start && it.end > reading.start && it.item.color.isSpecified }?.item?.color ?: Color.White).toArgb()
        return ParagraphBuilder(ParagraphStyle().also { it.textStyle = made }, SubtitleFonts.collection).pushStyle(made).addText(reading.text).build().layout(ENDLESS)
    }

    /** [gaps] by the character they are before */
    private fun paragraph(start: Int, end: Int, outline: Boolean, gaps: Map<Int, Float> = emptyMap()): Paragraph {
        val part = plain.substring(start, end).replace('\n', ' ')
        val families = SubtitleFonts.of(style.writing, part)
        // A little stronger than text on paper. Arabic fonts have no such weight, and bold instead is too much.
        val weight = if (isRightToLeft) 400 else 500
        val black = if (outline) stroke(style.size) else null
        fun style(at: Int): TextStyle {
            val spans = if (at < 0) emptyList() else text.spanStyles.filter { it.start <= at && it.end > at }.map { it.item }
            val color = spans.lastOrNull { it.color.isSpecified }?.color ?: Color.White
            return TextStyle().also { made ->
                made.fontFamilies = families
                made.fontSize = style.size
                made.locale = style.writing.locale
                // It goes over a picture, where letters with coloured edges would show them
                made.fontEdging = FontEdging.ANTI_ALIAS
                made.fontHinting = FontHinting.NONE
                made.subpixel = true
                made.fontStyle = FontStyle(
                    if (spans.any { it.fontWeight == FontWeight.Bold }) 700 else weight, 5,
                    if (spans.any { it.fontStyle == androidx.compose.ui.text.font.FontStyle.Italic }) FontSlant.ITALIC else FontSlant.UPRIGHT,
                )
                if (black != null) made.foreground = black else made.color = color.toArgb()
                if (black == null && spans.any { it.textDecoration == TextDecoration.Underline }) {
                    made.decorationStyle = DecorationStyle(true, false, false, false, color.toArgb(), org.jetbrains.skia.paragraph.DecorationLineStyle.SOLID, 1f)
                }
            }
        }
        val paragraphStyle = ParagraphStyle().also {
            it.direction = if (isRightToLeft) Direction.RTL else Direction.LTR
            it.alignment = Alignment.LEFT
            it.textStyle = style(-1)
        }
        val builder = ParagraphBuilder(paragraphStyle, SubtitleFonts.collection)
        val changes = (text.spanStyles.flatMap { listOf(it.start, it.end) }.filter { it > start && it < end } + gaps.keys + start + end).distinct().sorted()
        changes.zipWithNext { from, to ->
            gaps[from]?.let { builder.addPlaceholder(PlaceholderStyle(it, 1f, PlaceholderAlignment.BASELINE, BaselineMode.ALPHABETIC, 0f)) }
            builder.pushStyle(style(from)).addText(part.substring(from - start, to - start)).popStyle()
        }
        return builder.build().layout(ENDLESS)
    }

    private fun stroke(size: Float) = Paint().apply {
        color = BLACK
        mode = PaintMode.STROKE
        strokeWidth = size * (if (style.look == SubtitleLook.Shadow) 0.05f else 0.13f)
        strokeJoin = PaintStrokeJoin.ROUND
        isAntiAlias = true
    }

    /** Where the characters from [start] to [end] are, in more than one place when they go on in the next line */
    fun boxes(start: Int, end: Int): List<Rect> = synchronized(SubtitleFonts) {
        if (closed) return emptyList()
        lines.mapNotNull { line ->
            val from = maxOf(start, line.start)
            val to = minOf(end, line.end)
            val rects = if (from >= to) emptyArray()
            else line.laid.paragraph.getRectsForRange(line.laid.place(from, after = true), line.laid.place(to, after = false), RectHeightMode.MAX, RectWidthMode.TIGHT)
            if (rects.isEmpty()) null
            else Rect(line.x + line.lead + rects.minOf { it.rect.left }, line.y, line.x + line.lead + rects.maxOf { it.rect.right }, line.y + line.height)
        }
    }

    /** What is around the letters in [picture], on each side */
    val around: Int = ceil(style.size * 0.45f).toInt()
    private var painted: Image? = null
    private var closed = false

    /** The letters and what is around them, painted the first time. Null once it is closed. */
    fun picture(): Image? = synchronized(SubtitleFonts) {
        if (closed) return null
        painted ?: Surface.makeRasterN32Premul(ceil(width).toInt() + 2 * around, ceil(height).toInt() + 2 * around).use {
            draw(it.canvas, around.toFloat(), around.toFloat())
            it.makeImageSnapshot()
        }.also { painted = it }
    }

    /** What was drawn already keeps what it needs */
    override fun close() = synchronized(SubtitleFonts) {
        closed = true
        painted?.close()
        painted = null
        lines.forEach { it.laid.close() }
    }

    private fun draw(canvas: Canvas, x: Float, y: Float) {
        /** Something to paint with where it starts and the line its letters stand on */
        class Letters(val paragraph: Paragraph, val left: Float, val baseline: Float) {
            fun paint(on: Canvas, down: Float = 0f) = paragraph.paint(on, left, baseline - paragraph.alphabeticBaseline + down)
        }
        fun letters(of: (Line) -> Paragraph, reading: (Triple<Reading, Paragraph, Float>) -> Paragraph): List<Letters> = lines.flatMap { line ->
            // Fonts have their own idea of how high a line is, the letters of all of them stand on the same one here
            val baseline = floor(y + line.y + line.height - style.lineHeight + style.size * BASELINE + 0.5f)
            val small = floor(y + line.y + style.readingSize * READING_BASELINE + 0.5f)
            val left = x + line.x + line.lead
            listOf(Letters(of(line), left, baseline)) + line.laid.readings.map { Letters(reading(it), left + it.third, small) }
        }
        if (style.look == SubtitleLook.Box) {
            val pad = style.size * 0.28f
            Paint().use { box ->
                box.color = BOX
                box.isAntiAlias = true
                // One shape, see-through boxes over each other have darker stripes
                PathBuilder().use { path ->
                    lines.forEach { line ->
                        path.addRRect(RRect.makeLTRB(x + line.x - pad, y + line.y - pad * 0.15f, x + line.x + line.width + pad, y + line.y + line.height + pad * 0.15f, style.size * 0.14f))
                    }
                    path.detach().use { canvas.drawPath(it, box) }
                }
            }
        } else {
            val outlines = letters({ paragraph(it.start, it.end, outline = true, it.laid.gaps) }, { reading(it.first, outline = true) })
            // Soft and dark behind everything, white letters over a white wall need more than a thin line
            val strong = style.look == SubtitleLook.Shadow
            fun shadow(blur: Float, down: Float, alpha: Int) {
                // Made small and drawn large, nobody sees it in something blurred and it takes a fraction of the time
                val small = if (style.size > 40) 0.25f else 0.5f
                val columns = ceil((x * 2 + width) * small).toInt()
                val rows = ceil((y * 2 + height) * small).toInt()
                Surface.makeRasterN32Premul(columns, rows).use { surface ->
                    Paint().use { layer ->
                        layer.imageFilter = ImageFilter.makeBlur(style.size * blur * small, style.size * blur * small, FilterTileMode.DECAL)
                        surface.canvas.saveLayer(null, layer)
                        surface.canvas.scale(small, small)
                        outlines.forEach { it.paint(surface.canvas, style.size * down) }
                        surface.canvas.restore()
                    }
                    Paint().use { see ->
                        see.alpha = alpha
                        surface.makeImageSnapshot().use { canvas.drawImageRect(it, SkiaRect.makeWH(columns.toFloat(), rows.toFloat()), SkiaRect.makeWH(columns / small, rows / small), FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE), see, true) }
                    }
                }
            }
            if (strong) {
                shadow(0.11f, 0.03f, 255)
                shadow(0.045f, 0.05f, 235)
            } else shadow(0.06f, 0.04f, 130)
            outlines.forEach {
                it.paint(canvas)
                it.paragraph.close()
            }
        }
        letters({ it.laid.paragraph }, { it.second }).forEach { it.paint(canvas) }
    }

    companion object {
        private const val BLACK = 0xff000000.toInt()
        /** As dark as VLC's */
        private const val BOX = 0xa0000000.toInt()
        /** How far below the top of a line its letters stand */
        private const val BASELINE = 0.93f
        /** The same for readings, close to the word they belong to */
        private const val READING_BASELINE = 0.97f
        /** What is left free between two readings, and next to a line for what sticks out, both as a part of the size */
        private const val READING_SPACE = 0.3f
        private const val READING_ROOM = 0.7f
        /** Lines are broken here and not by Skia */
        private const val ENDLESS = 1e6f
        private const val LONGEST = 1_000

        fun isRightToLeft(text: String): Boolean {
            for (char in text) when (Character.getDirectionality(char)) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
            }
            return false
        }

        /** Two people who speak at once, each line starts with a dash */
        fun isDialogue(text: String): Boolean = text.lines().count { it.trimStart(' ', '\u200E', '\u200F', '\u202A', '\u202B').firstOrNull() in dashes } >= 2

        private val dashes = setOf('-', '\u2013', '\u2014', '\u2010', '\u2011', '\u2212', '\uFF0D')
    }
}
