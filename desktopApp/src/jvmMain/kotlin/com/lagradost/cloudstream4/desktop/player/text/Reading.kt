package com.lagradost.cloudstream4.desktop.player.text

/** How the characters from [start] to [end] of a line are said, written small above them */
data class Reading(val start: Int, val end: Int, val text: String)

/** Puts the readings of a line above their words. One that is wider than its word moves the words after it a little further. */
internal object ReadingRow {
    /**
     * @param gaps how much further each word goes, on top of what the ones before it did
     * @param at where each reading starts, from where the letters of the line do
     * @param lead how much the first one sticks out before the line
     * @param width of the line with all of it
     */
    class Row(val gaps: FloatArray, val at: FloatArray, val lead: Float, val width: Float)

    /** Words from [left] to [right] in a line [width] wide, readings as wide as [widths] with at least [space] between them */
    fun spread(left: FloatArray, right: FloatArray, widths: FloatArray, width: Float, space: Float): Row {
        val gaps = FloatArray(widths.size)
        val at = FloatArray(widths.size)
        var moved = 0f
        var end = Float.NEGATIVE_INFINITY
        for (i in widths.indices) {
            val start = (left[i] + right[i] - widths[i]) / 2 + moved
            gaps[i] = (end + space - start).coerceAtLeast(0f)
            moved += gaps[i]
            at[i] = start + gaps[i]
            end = at[i] + widths[i]
        }
        val lead = maxOf(0f, -(at.firstOrNull() ?: 0f))
        return Row(gaps, at, lead, lead + maxOf(width + moved, end))
    }
}
