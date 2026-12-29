package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.text.SubtitleArea
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlace
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlaces
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStage
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStand
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Moves the subtitles of a title up and down, with the mouse or by steps, and tells [save] where they stay */
@Stable
class SubtitleMover(stored: SubtitlePlaces, private val save: (isSecond: Boolean, SubtitlePlace?) -> Unit) {
    var places by mutableStateOf(stored)
        private set
    /** If that is the second one, null while none is held */
    var dragged by mutableStateOf<Boolean?>(null)
        private set
    /** What the mouse was last pressed on, null for the picture */
    private var pressed: Boolean? = null
    private var steps by mutableStateOf(0)
    private var showsStep by mutableStateOf(false)

    /** One sees where it goes, also where the buttons are */
    val ignoresControls: Boolean get() = dragged != null || showsStep

    /** The lines that were shown last, by them it is known where a step goes from */
    private class Seen(val stand: SubtitleStand, val area: SubtitleArea)
    private val seen = arrayOfNulls<Seen>(2)

    internal fun stands(stage: SubtitleStage, area: SubtitleArea) = listOf(false, true).forEach { isSecond ->
        stage.stand(isSecond)?.let { seen[if (isSecond) 1 else 0] = Seen(it, area) }
    }

    /** A little up or down */
    fun step(isSecond: Boolean, up: Boolean) {
        val by = if (up) -STEP else STEP
        val now = places.of(isSecond)
        move(isSecond, seen[if (isSecond) 1 else 0]?.run {
            val top = (if (now == null) stand.normalTop else area.videoTop + now.y * area.video.height - if (now.fromBottom) stand.height else 0f) + by * area.video.height
            stand.placeAt(top.coerceAtMost(area.window.height - stand.height).coerceAtLeast(0f), area)
        } ?: (now ?: SubtitlePlace(if (isSecond) SubtitleArea.MARGIN else 1 - SubtitleArea.MARGIN, !isSecond)).let { it.copy(y = (it.y + by).coerceIn(0f, 1f)) })
        save(isSecond, places.of(isSecond))
        showsStep = true
        steps++
    }

    /** To where it normally is. False if it is there. */
    fun putBack(isSecond: Boolean): Boolean {
        if (places.of(isSecond) == null) return false
        move(isSecond, null)
        save(isSecond, null)
        return true
    }

    /** For a double click, on whatever the mouse was pressed on */
    fun putBackPressed(): Boolean = pressed.also { pressed = null }?.let(::putBack) == true

    internal fun move(isSecond: Boolean, place: SubtitlePlace?) {
        places = places.with(isSecond, place)
    }

    /**
     * Watches the mouse before the words and the video under the lines do. A press that stays where it is goes on to them,
     * and once it moved none of it does.
     */
    internal suspend fun PointerInputScope.watch(stage: SubtitleStage, area: () -> SubtitleArea) = awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial)
        val item = stage.itemAt(down.position)
        pressed = item?.isSecond
        if (item == null || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        val isSecond = item.isSecond
        // From the mouse up to the top of the lines, so they stay under it
        var hold = 0f
        try {
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (dragged != null) change.consume()
                    break
                }
                if (dragged == null) {
                    if ((change.position - down.position).getDistance() < FROM.toPx()) continue
                    hold = down.position.y - (stage.stand(isSecond) ?: break).top
                    dragged = isSecond
                }
                change.consume()
                drag(stage, area(), isSecond, change.position.y - hold, SNAP.toPx())
            }
        } finally {
            if (dragged != null) {
                dragged = null
                pressed = null
                save(isSecond, places.of(isSecond))
            }
        }
    }

    private fun drag(stage: SubtitleStage, area: SubtitleArea, isSecond: Boolean, top: Float, snap: Float) {
        // Between two lines there is nothing to hold, it goes on with the next one
        val stand = stage.stand(isSecond) ?: return
        val inside = top.coerceAtMost(area.window.height - stand.height).coerceAtLeast(0f)
        move(isSecond, if (abs(inside - stand.normalTop) < snap) null else stand.placeAt(inside, area))
    }

    /** Ends what [step] began */
    @Composable
    internal fun StepEffect() = LaunchedEffect(steps) {
        if (!showsStep) return@LaunchedEffect
        delay(1_500)
        showsStep = false
    }

    private companion object {
        /** A part of the height of the picture */
        const val STEP = 0.025f
        /** As far as a hand moves with a click */
        val FROM = 4.dp
        val SNAP = 10.dp
    }
}

/** For moving a subtitle without the mouse, the menu stays open meanwhile */
@Composable
fun SubtitlePlaceItems(mover: SubtitleMover, isSecond: Boolean, indent: Dp = 0.dp) {
    DropdownMenuItem(text = { Text(tr("Position")) }, onClick = {}, enabled = false, contentPadding = inset(indent))
    Row(Modifier.padding(start = 8.dp + indent, end = 8.dp)) {
        TextButton(onClick = { mover.step(isSecond, up = true) }) { Text(tr("Higher")) }
        TextButton(onClick = { mover.step(isSecond, up = false) }) { Text(tr("Lower")) }
        TextButton(onClick = { mover.putBack(isSecond) }, enabled = mover.places.of(isSecond) != null) { Text(tr("Reset")) }
    }
}
