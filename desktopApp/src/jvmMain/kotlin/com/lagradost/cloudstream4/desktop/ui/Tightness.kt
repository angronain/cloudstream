package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout

/**
 * How much a row of buttons has to leave out to fit. It starts with everything, and each step leaves out more until all
 * buttons have room. How wide each step is, is remembered, so making the window larger brings back what fits then.
 */
internal class Tightness(private val steps: Int) {
    private val needed = IntArray(steps + 1)
    /** 0 is everything */
    var level by mutableIntStateOf(0)
        private set

    /** The row as it was drawn for [drawn] would like to be [natural] wide and gets [room]. It can be measured again before it is drawn for a new level. */
    fun measured(drawn: Int, natural: Int, room: Int) {
        needed[drawn] = natural
        level = (0..steps).firstOrNull { needed[it] <= room } ?: steps
    }
}

/** On the row itself, with the level that it is drawn for */
internal fun Modifier.watchedBy(tightness: Tightness, drawn: Int) = layout { measurable, constraints ->
    tightness.measured(drawn, measurable.maxIntrinsicWidth(constraints.maxHeight), constraints.maxWidth)
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}
