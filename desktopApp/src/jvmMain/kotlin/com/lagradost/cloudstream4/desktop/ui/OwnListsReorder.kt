package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.abs
import kotlin.math.roundToInt

/** Where something is dropped: next to the card [key], on its left or right */
internal data class DropPlace(val key: String, val after: Boolean) {
    /** What it then comes before, null for the end */
    fun before(keys: List<String>): String? = if (after) keys.getOrNull(keys.indexOf(key) + 1) else key

    companion object {
        /** The place nearest to [pointer] between [cards], which are laid out in rows. Null without any */
        fun at(pointer: Offset, cards: Map<String, Rect>): DropPlace? {
            fun away(card: Rect) = maxOf(card.top - pointer.y, pointer.y - card.bottom, 0f)
            val row = cards.values.minByOrNull(::away) ?: return null
            // Cards of a row can be of different heights, they start at the same one
            val (key, card) = cards.entries.filter { abs(it.value.top - row.top) < 1f }.minBy { abs(it.value.center.x - pointer.x) }
            return DropPlace(key, pointer.x > card.center.x)
        }
    }
}

/** The cards of a grid that can be dragged to another place */
@Stable
internal class Reordering {
    /** Where the cards on screen are, in the grid */
    val cards = mutableStateMapOf<String, Rect>()
    var origin = Offset.Zero

    var dragged by mutableStateOf<String?>(null)
    var pointer by mutableStateOf(Offset.Zero)
    /** The part of the card that was grabbed, and its size */
    var grabbed = Offset.Zero
    var size = Size.Zero

    fun cardAt(position: Offset): String? = cards.entries.firstOrNull { it.value.contains(position) }?.key
}

/** Goes on each card in a [ReorderBox] */
@Composable
internal fun Modifier.reorderable(state: Reordering, key: String): Modifier {
    DisposableEffect(key) { onDispose { state.cards -= key } }
    return onGloballyPositioned { state.cards[key] = Rect(it.positionInRoot() - state.origin, it.size.toSize()) }
        .alpha(if (state.dragged == key) 0.35f else 1f)
}

/**
 * Lets the mouse drag the cards of the [content], a grid with [keys] in this order. A line shows where the card would
 * go, and [onMove] is told what it then comes before, null for the end.
 */
@Composable
internal fun ReorderBox(
    state: Reordering,
    grid: LazyGridState,
    keys: List<String>,
    enabled: Boolean,
    onMove: (key: String, before: String?) -> Unit,
    /** What follows the mouse, in the size of the card */
    ghost: @Composable (key: String) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val current by rememberUpdatedState(keys)
    val move by rememberUpdatedState(onMove)
    val density = LocalDensity.current
    var height by remember { mutableStateOf(0) }
    Box(
        Modifier.fillMaxSize().clipToBounds()
            .onGloballyPositioned { state.origin = it.positionInRoot(); height = it.size.height }
            .then(if (!enabled) Modifier else Modifier.pointerInput(state) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                    val key = state.cardAt(down.position) ?: return@awaitEachGesture
                    val card = state.cards.getValue(key)
                    // Consumed, so letting go is not a click on the card
                    val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() } ?: return@awaitEachGesture
                    state.grabbed = down.position - card.topLeft
                    state.size = card.size
                    state.pointer = start.position
                    state.dragged = key
                    try {
                        val dropped = drag(start.id) {
                            state.pointer = it.position
                            it.consume()
                        }
                        if (dropped) DropPlace.at(state.pointer, state.cards)?.let { move(key, it.before(current)) }
                    } finally {
                        state.dragged = null
                    }
                }
            }),
    ) {
        content()
        val key = state.dragged ?: return@Box
        // Near the top or bottom the grid moves along
        LaunchedEffect(key) {
            val edge = with(density) { 72.dp.toPx() }
            val step = with(density) { 9.dp.toPx() }
            while (true) {
                withFrameNanos { }
                val y = state.pointer.y
                if (y < edge) grid.scrollBy(-step) else if (y > height - edge) grid.scrollBy(step)
            }
        }
        DropPlace.at(state.pointer, state.cards)?.let { place ->
            val card = state.cards[place.key] ?: return@let
            val width = 4.dp
            Box(
                Modifier.offset { IntOffset((if (place.after) card.right else card.left).roundToInt() - width.roundToPx() / 2, card.top.roundToInt()) }
                    .size(width, with(density) { card.height.toDp() }).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary)
            )
        }
        Box(
            Modifier.offset { (state.pointer - state.grabbed).let { IntOffset(it.x.roundToInt(), it.y.roundToInt()) } }
                .size(with(density) { state.size.toDpSize() }).alpha(0.9f)
        ) { ghost(key) }
    }
}
