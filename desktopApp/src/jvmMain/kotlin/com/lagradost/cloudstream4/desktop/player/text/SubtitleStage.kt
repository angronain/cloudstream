package com.lagradost.cloudstream4.desktop.player.text

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.AnnotatedString
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import org.jetbrains.skia.Canvas
import kotlin.math.floor

/** Where subtitles go: [video] is as large as it is drawn, in the middle of [window]. All in pixels of the screen. */
internal data class SubtitleArea(
    val window: Size, val video: Size,
    /** Taken by the controls and messages over the video */
    val topInset: Float = 0f, val bottomInset: Float = 0f,
    /** In the black bar below a wide film, if there is room */
    val inBar: Boolean = false,
) {
    val videoTop: Float get() = (window.height - video.height) / 2
    private val videoBottom: Float get() = window.height - videoTop

    /** Where the last line ends for lines this high */
    fun bottom(lineHeight: Float): Float {
        // Two lines fit nearly always. Only one would make the text jump between the bar and the picture.
        val room = videoTop - 2 * lineHeight
        val own = if (inBar && room >= lineHeight * 0.2f) window.height - room / 2 else videoBottom - video.height * MARGIN
        return if (bottomInset > 0f) minOf(own, window.height - bottomInset) else own
    }

    /** Where text of [height] starts at the top: below the controls while they show, but never as low as the first subtitle */
    fun top(height: Float): Float {
        val own = videoTop + video.height * MARGIN
        return maxOf(own, topInset).coerceAtMost(maxOf(own, videoTop + video.height * 0.55f - height))
    }

    fun side(place: Int, width: Float): Float {
        val left = (window.width - video.width) / 2
        return when (place % 3) {
            1 -> left + video.width * SIDE
            0 -> left + video.width * (1 - SIDE) - width
            else -> (window.width - width) / 2
        }
    }

    companion object {
        /** VLC's, measured with version 3.0.23 */
        const val MARGIN = 0.035f
        private const val SIDE = 0.05f

        /** Letters as large as VLC's, but still readable in a small picture-in-picture window. [smallest] is for that. */
        fun textSize(video: Size, scale: Int, smallest: Float): Float = maxOf(video.height * TEXT * scale.coerceIn(10, 500) / 100, smallest)
        private const val TEXT = 0.0625f
        /** Text is not wider than this part of the picture */
        const val WIDTH = 0.9f
    }
}

/** One that was there before keeps its place, so nobody loses the line while another one comes or goes */
internal object SubtitleRows {
    /**
     * How far from the edge each of [heights] starts. [taken] are the ones already there with how far they are from it, by
     * their place in the list. New ones go together, the first of them is read first.
     */
    fun place(heights: List<Float>, taken: Map<Int, Float>, fromBottom: Boolean): List<Float> {
        val new = heights.indices.filter { it !in taken }
        val needed = new.sumOf { heights[it].toDouble() }.toFloat()
        var free = 0f
        for ((i, at) in taken.entries.sortedBy { it.value }) {
            if (free + needed <= at + 0.5f) break
            free = maxOf(free, at + heights[i])
        }
        val result = FloatArray(heights.size) { taken[it] ?: 0f }
        for (i in if (fromBottom) new.asReversed() else new) {
            result[i] = free
            free += heights[i]
        }
        return result.toList()
    }
}

/** Which lines are on the screen, the second subtitle is all at [secondPlace] of the number keys */
internal data class SubtitleScene(
    val first: List<SubtitleCue> = emptyList(), val second: List<SubtitleCue> = emptyList(), val secondPlace: Int = 8,
    val firstWriting: Writing = Writing.Western, val secondWriting: Writing = Writing.Western,
) {
    val isEmpty: Boolean get() = first.isEmpty() && second.isEmpty()
}

/** Everything besides the lines that decides what they look like. [smallest] is the size letters have at least. */
internal data class SubtitleSetting(val area: SubtitleArea, val scale: Int, val smallest: Float, val look: SubtitleLook)

/**
 * Lays out what is on the screen and paints each line once, before it comes. Drawing it with every picture of the video is
 * then only a small image on top. Everything but [prepare] is for the UI thread.
 */
internal class SubtitleStage : AutoCloseable {
    class Item(val cue: SubtitleCue, val isSecond: Boolean, val block: SubtitleBlock, val at: Offset, internal val row: Float)

    /** One line of a scene and where it goes */
    private class Wanted(val cue: SubtitleCue, val isSecond: Boolean, val writing: Writing) {
        /** 0 is the bottom, 2 the top */
        val row = (cue.place - 1) / 3
    }

    private data class Key(val text: AnnotatedString, val style: SubtitleStyle)

    var items: List<Item> = emptyList()
        private set
    private var shown: Pair<SubtitleScene, SubtitleSetting>? = null

    private val blocks = HashMap<Key, SubtitleBlock>()
    private var coming = emptySet<SubtitleBlock>()
    @Volatile
    private var closed = false

    private fun block(text: AnnotatedString, style: SubtitleStyle): SubtitleBlock {
        val key = Key(text, style)
        synchronized(blocks) { blocks[key]?.let { return it } }
        val made = SubtitleBlock(text, style)
        // Someone else may have made it meanwhile
        return synchronized(blocks) { blocks.getOrPut(key) { made } }
    }

    private fun forgetOthers() = synchronized(blocks) {
        val used = items.mapTo(HashSet()) { it.block } + coming
        blocks.values.removeAll { block -> (closed || block !in used).also { if (it) block.close() } }
    }

    /** Paints the lines that come next, on any thread. They are there at once then, painting can take longer than a picture is shown. */
    fun prepare(scene: SubtitleScene, setting: SubtitleSetting) {
        val next = groups(scene).flatMap { blocksOf(it, scene, setting) }
        next.forEach { it.picture() }
        synchronized(blocks) { coming = next.toSet() }
        if (closed) forgetOthers()
    }

    fun show(scene: SubtitleScene, setting: SubtitleSetting) {
        if (shown == scene to setting) return
        shown = scene to setting
        val before = items
        items = groups(scene).flatMap { place(it, blocksOf(it, scene, setting), setting.area, before) }
        forgetOthers()
    }

    /** The lines that share an edge of the picture, one below the other */
    private fun groups(scene: SubtitleScene): Collection<List<Wanted>> {
        // ASS files draw the same line several times, for shadows
        fun distinct(cues: List<SubtitleCue>) = cues.distinctBy { it.text to it.place }
        val all = distinct(scene.first).map { Wanted(it, false, scene.firstWriting) } +
            distinct(scene.second.map { it.copy(place = scene.secondPlace, top = scene.secondPlace >= 7) }).map { Wanted(it, true, scene.secondWriting) }
        // In the middle of the picture there is room next to each other
        return all.groupBy { if (it.row == 1) it.cue.place else -it.row }.values
    }

    /** Made smaller before they cover the picture */
    private fun blocksOf(group: List<Wanted>, scene: SubtitleScene, setting: SubtitleSetting): List<SubtitleBlock> {
        val video = setting.area.video
        val share = if (scene.first.isEmpty() || scene.second.isEmpty()) ALONE else SHARED
        var size = SubtitleArea.textSize(video, setting.scale, setting.smallest)
        while (true) {
            val made = group.map { block(it.cue.text, SubtitleStyle(size, video.width * SubtitleArea.WIDTH, setting.look, it.writing)) }
            if (size < 6f || made.all { it.fits } && made.sumOf { it.height.toDouble() } <= video.height * share) return made
            size *= 0.92f
        }
    }

    private fun place(group: List<Wanted>, blocks: List<SubtitleBlock>, area: SubtitleArea, before: List<Item>): List<Item> {
        val heights = blocks.map { it.height }
        val row = group.first().row
        val taken = if (row == 1) emptyMap() else group.indices.mapNotNull { i ->
            before.firstOrNull { it.cue == group[i].cue && it.isSecond == group[i].isSecond && it.block === blocks[i] }?.let { i to it.row }
        }.toMap()
        val rows = SubtitleRows.place(heights, taken, fromBottom = row == 0)
        val all = heights.sum()
        return group.mapIndexed { i, wanted ->
            val y = when (row) {
                0 -> area.bottom(blocks[i].style.lineHeight) - rows[i] - heights[i]
                1 -> area.videoTop + (area.video.height - all) / 2 + rows[i]
                else -> area.top(all) + rows[i]
            }
            // Whole pixels, letters between two of them are blurred
            Item(wanted.cue, wanted.isSecond, blocks[i], Offset(floor(area.side(wanted.cue.place, blocks[i].width)), floor(y)), rows[i])
        }
    }

    fun draw(canvas: Canvas) = items.forEach { item ->
        item.block.picture()?.let { canvas.drawImage(it, item.at.x - item.block.around, item.at.y - item.block.around) }
    }

    override fun close() {
        closed = true
        items = emptyList()
        shown = null
        coming = emptySet()
        forgetOthers()
    }

    private companion object {
        /** How much of the height of the picture the lines at one edge may take, alone and with the other subtitle at the other one */
        const val ALONE = 0.6f
        const val SHARED = 0.42f
    }
}
