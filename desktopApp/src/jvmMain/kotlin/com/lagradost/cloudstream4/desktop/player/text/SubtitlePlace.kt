package com.lagradost.cloudstream4.desktop.player.text

/**
 * Where someone moved a subtitle to: the edge its lines start from, as a part of the height of the picture. Below 0 and
 * above 1 is in the black bars. In the lower half that is the bottom, so more lines go up from there, else the top.
 */
data class SubtitlePlace(val y: Float, val fromBottom: Boolean)

/** Null where nobody moved it */
data class SubtitlePlaces(val first: SubtitlePlace? = null, val second: SubtitlePlace? = null) {
    fun of(isSecond: Boolean) = if (isSecond) second else first
    fun with(isSecond: Boolean, place: SubtitlePlace?) = if (isSecond) copy(second = place) else copy(first = place)
}

/** Where the lines of one subtitle stand now, and where they would if they had not been moved. In pixels from the top of the window. */
internal data class SubtitleStand(val top: Float, val height: Float, val normalTop: Float) {
    /** The place for the same lines with their top at [newTop] */
    fun placeAt(newTop: Float, area: SubtitleArea): SubtitlePlace {
        val fromBottom = newTop + height / 2 > area.window.height / 2
        return SubtitlePlace(((if (fromBottom) newTop + height else newTop) - area.videoTop) / area.video.height, fromBottom)
    }
}

/** Moves whole subtitles out of each other's way */
internal object SubtitleRoom {
    /** The top for something [height] high that wants to be at [top], next to what is [taken], between [from] and [to]. The same if there is no room. */
    fun free(top: Float, height: Float, taken: List<ClosedFloatingPointRange<Float>>, from: Float, to: Float): Float {
        fun fits(at: Float) = at >= from - 0.5f && at + height <= to + 0.5f && taken.none { at < it.endInclusive - 0.5f && at + height > it.start + 0.5f }
        if (taken.none { top < it.endInclusive - 0.5f && top + height > it.start + 0.5f }) return top
        return taken.flatMap { listOf(it.start - height, it.endInclusive) }.filter(::fits).minByOrNull { kotlin.math.abs(it - top) } ?: top
    }
}
