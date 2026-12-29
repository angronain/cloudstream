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
    /** What is written small above the words of a line, by its text */
    val readings: Map<String, List<Reading>> = emptyMap(),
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
    class Item(val cue: SubtitleCue, val isSecond: Boolean, val block: SubtitleBlock, val at: Offset, internal val row: Float, internal val fromBottom: Boolean, /** If it can be moved, a sign at the top of the picture stays there */ val isMain: Boolean)

    /** One line of a scene and where it goes */
    private class Wanted(val cue: SubtitleCue, val isSecond: Boolean, val writing: Writing) {
        /** 0 is the bottom, 2 the top */
        val row = (cue.place - 1) / 3
    }

    private data class Key(val text: AnnotatedString, val style: SubtitleStyle, val readings: List<Reading>)

    var items: List<Item> = emptyList()
        private set
    private var shown: Triple<SubtitleScene, SubtitleSetting, SubtitlePlaces>? = null
    private val stands = arrayOfNulls<SubtitleStand>(2)

    private val blocks = HashMap<Key, SubtitleBlock>()
    private var coming = emptySet<SubtitleBlock>()
    @Volatile
    private var closed = false

    private fun block(text: AnnotatedString, style: SubtitleStyle, readings: List<Reading>): SubtitleBlock {
        val key = Key(text, style, readings)
        synchronized(blocks) { blocks[key]?.let { return it } }
        val made = SubtitleBlock(text, style, readings)
        // Someone else may have made it meanwhile
        return synchronized(blocks) { blocks.getOrPut(key) { made } }
    }

    private fun forgetOthers() = synchronized(blocks) {
        val used = items.mapTo(HashSet()) { it.block } + coming
        blocks.values.removeAll { block -> (closed || block !in used).also { if (it) block.close() } }
    }

    /** Paints the lines that come next, on any thread. They are there at once then, painting can take longer than a picture is shown. */
    fun prepare(scene: SubtitleScene, setting: SubtitleSetting) {
        val next = groups(scene, shown?.third?.second != null).flatMap { blocksOf(it, scene, setting) }
        next.forEach { it.picture() }
        synchronized(blocks) { coming = next.toSet() }
        if (closed) forgetOthers()
    }

    fun show(scene: SubtitleScene, setting: SubtitleSetting, places: SubtitlePlaces = SubtitlePlaces()) {
        if (shown == Triple(scene, setting, places)) return
        shown = Triple(scene, setting, places)
        val before = items
        stands.fill(null)
        val normals = FloatArray(2)
        val placed = groups(scene, places.second != null).map { group ->
            val isSecond = group.first().isSecond
            val isMain = isSecond || group.first().row == 0
            val blocks = blocksOf(group, scene, setting)
            val normal = place(group, blocks, setting.area, before, isMain)
            // The controls only push it away for a moment
            if (isMain) normals[if (isSecond) 1 else 0] = place(group, blocks, setting.area.copy(topInset = 0f, bottomInset = 0f), before, isMain).span().start
            val place = places.of(isSecond)?.takeIf { isMain } ?: return@map normal
            within(place(group, blocks, setting.area, before, isMain = true, place), setting.area)
        }
        items = placed.flatMap { group ->
            val isSecond = group.first().isSecond
            // Only once one was moved. Before that they are at two edges of the picture.
            val free = if (!isSecond || places == SubtitlePlaces()) group else {
                val taken = placed.filterNot { it.first().isSecond }.map { it.span() }
                val span = group.span()
                val (from, to) = limits(setting.area)
                group.moved(floor(SubtitleRoom.free(span.start, span.endInclusive - span.start, taken, from, to)) - span.start)
            }
            if (group.first().isMain) free.span().let { stands[if (isSecond) 1 else 0] = SubtitleStand(it.start, it.endInclusive - it.start, normals[if (isSecond) 1 else 0]) }
            free
        }
        forgetOthers()
    }

    /** Where the first or the second subtitle stands, null while it shows nothing that can be moved */
    fun stand(isSecond: Boolean): SubtitleStand? = stands[if (isSecond) 1 else 0]

    /** The line at [point] that can be moved */
    fun itemAt(point: Offset): Item? = items.firstOrNull { it.isMain && point.x in it.at.x..it.at.x + it.block.width && point.y in it.at.y..it.at.y + it.block.height }

    private fun List<Item>.span() = minOf { it.at.y }..maxOf { it.at.y + it.block.height }
    private fun List<Item>.moved(by: Float) = if (by == 0f) this else map { Item(it.cue, it.isSecond, it.block, it.at + Offset(0f, by), it.row, it.fromBottom, it.isMain) }

    /** What the lines someone moved may cover, all of the window but for the controls */
    private fun limits(area: SubtitleArea): Pair<Float, Float> {
        val edge = area.window.height * EDGE
        return maxOf(edge, area.topInset) to area.window.height - maxOf(edge, area.bottomInset)
    }

    private fun within(group: List<Item>, area: SubtitleArea): List<Item> {
        val (from, to) = limits(area)
        val span = group.span()
        return group.moved(floor((to - span.endInclusive).coerceAtMost(0f).let { it + (from - span.start - it).coerceAtLeast(0f) }))
    }

    /** The lines that share an edge of the picture, one below the other. A sign there does not hold a second subtitle that was moved. */
    private fun groups(scene: SubtitleScene, isSecondMoved: Boolean): Collection<List<Wanted>> {
        // ASS files draw the same line several times, for shadows
        fun distinct(cues: List<SubtitleCue>) = cues.distinctBy { it.text to it.place }
        val all = distinct(scene.first).map { Wanted(it, false, scene.firstWriting) } +
            distinct(scene.second.map { it.copy(place = scene.secondPlace, top = scene.secondPlace >= 7) }).map { Wanted(it, true, scene.secondWriting) }
        // In the middle of the picture there is room next to each other
        return all.groupBy { (isSecondMoved && it.isSecond) to if (it.row == 1) it.cue.place else -it.row }.values
    }

    /** Made smaller before they cover the picture */
    private fun blocksOf(group: List<Wanted>, scene: SubtitleScene, setting: SubtitleSetting): List<SubtitleBlock> {
        val video = setting.area.video
        val share = if (scene.first.isEmpty() || scene.second.isEmpty()) ALONE else SHARED
        var size = SubtitleArea.textSize(video, setting.scale, setting.smallest)
        while (true) {
            val made = group.map { block(it.cue.text, SubtitleStyle(size, video.width * SubtitleArea.WIDTH, setting.look, it.writing), scene.readings[it.cue.text.text].orEmpty()) }
            if (size < 6f || made.all { it.fits } && made.sumOf { it.height.toDouble() } <= video.height * share) return made
            size *= 0.92f
        }
    }

    /** At its edge of the picture, or at [moved] */
    private fun place(group: List<Wanted>, blocks: List<SubtitleBlock>, area: SubtitleArea, before: List<Item>, isMain: Boolean, moved: SubtitlePlace? = null): List<Item> {
        val heights = blocks.map { it.height }
        val row = group.first().row
        val fromBottom = moved?.fromBottom ?: (row == 0)
        val taken = if (row == 1 && moved == null) emptyMap() else group.indices.mapNotNull { i ->
            before.firstOrNull { it.cue == group[i].cue && it.isSecond == group[i].isSecond && it.block === blocks[i] && it.fromBottom == fromBottom }?.let { i to it.row }
        }.toMap()
        val rows = SubtitleRows.place(heights, taken, fromBottom)
        val all = heights.sum()
        return group.mapIndexed { i, wanted ->
            val edge = when {
                moved != null -> area.videoTop + moved.y * area.video.height
                row == 0 -> area.bottom(blocks[i].style.lineHeight)
                row == 1 -> area.videoTop + (area.video.height - all) / 2
                else -> area.top(all)
            }
            val y = if (fromBottom) edge - rows[i] - heights[i] else edge + rows[i]
            // Whole pixels, letters between two of them are blurred
            Item(wanted.cue, wanted.isSecond, blocks[i], Offset(floor(area.side(wanted.cue.place, blocks[i].width)), floor(y)), rows[i], fromBottom, isMain)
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
        /** What stays free at the edge of the window next to lines that were moved there */
        const val EDGE = 0.008f
    }
}
