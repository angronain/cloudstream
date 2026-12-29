package com.lagradost.cloudstream4.desktop.player.text

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Paint
import org.jetbrains.skia.impl.use
import kotlin.math.floor

/** Lines of subtitles below each other to be read at rest, each as large as it is important. Any thread can make it. */
internal class LinePage(lines: List<Line>, window: Size, size: Float, look: SubtitleLook) : AutoCloseable {
    /** [scale] is how large it is next to the others, [strength] how much of it one sees, [space] what is free above it as a part of its size */
    class Line(val cue: SubtitleCue, val isSecond: Boolean, val writing: Writing, val readings: List<Reading>, val scale: Float, val strength: Float = 1f, val space: Float = 0.5f)

    val items: List<SubtitleStage.Item>
    private val strengths = lines.map { it.strength }
    val height: Float

    init {
        var now = size
        var blocks: List<SubtitleBlock>
        var high: Float
        while (true) {
            blocks = lines.map { SubtitleBlock(it.cue.text, SubtitleStyle(now * it.scale, window.width * WIDTH, look, it.writing), it.readings) }
            high = blocks.indices.sumOf { (blocks[it].height + space(lines, it, now)).toDouble() }.toFloat()
            if (now < 6f || blocks.all { it.fits } && high <= window.height * HEIGHT) break
            blocks.forEach { it.close() }
            now *= 0.92f
        }
        height = high
        var y = 0f
        items = lines.mapIndexed { i, line ->
            y += space(lines, i, now)
            SubtitleStage.Item(line.cue, line.isSecond, blocks[i], Offset(floor((window.width - blocks[i].width) / 2), floor(y)), 0f, fromBottom = false, isMain = false)
                .also { y += blocks[i].height }
        }
        items.forEach { it.block.picture() }
    }

    private fun space(lines: List<Line>, i: Int, size: Float) = if (i == 0) 0f else lines[i].space * lines[i].scale * size

    /** With its top at [top] */
    fun itemsAt(top: Float) = items.map { SubtitleStage.Item(it.cue, it.isSecond, it.block, it.at + Offset(0f, floor(top)), it.row, it.fromBottom, it.isMain) }

    fun draw(canvas: Canvas, top: Float) = items.forEachIndexed { i, item ->
        val picture = item.block.picture() ?: return@forEachIndexed
        Paint().use {
            it.alpha = (strengths[i] * 255).toInt()
            canvas.drawImage(picture, item.at.x - item.block.around, item.at.y + floor(top) - item.block.around, it)
        }
    }

    override fun close() = items.forEach { it.block.close() }

    private companion object {
        /** Parts of the window it covers at most */
        const val WIDTH = 0.86f
        const val HEIGHT = 0.68f
    }
}
