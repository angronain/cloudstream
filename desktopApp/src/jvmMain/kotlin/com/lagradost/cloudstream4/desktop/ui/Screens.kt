package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.lagradost.cloudstream4.desktop.data.tr
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Window
import kotlinx.coroutines.delay

/** A screen, TV or projector that is connected to this computer */
internal data class Display(val number: Int, val bounds: Rectangle, val hasWindow: Boolean) {
    val title: String get() = if (hasWindow) tr("This screen") else tr("Screen {0} ({1} × {2})", number, bounds.width, bounds.height)
}

/** Which screen a window is on: the one that has the most of it */
internal fun displaysOf(screens: List<Rectangle>, window: Rectangle): List<Display> {
    val own = screens.indices.maxByOrNull { i -> screens[i].intersection(window).let { if (it.isEmpty) 0L else it.width.toLong() * it.height } }
    return screens.mapIndexed { i, bounds -> Display(i + 1, bounds, i == own) }
}

/** Where a window goes before it fills another screen: in the middle, and never larger than that */
internal fun placeOn(screen: Rectangle, width: Int, height: Int): Rectangle {
    val w = minOf(width, screen.width * 9 / 10)
    val h = minOf(height, screen.height * 9 / 10)
    return Rectangle(screen.x + (screen.width - w) / 2, screen.y + (screen.height - h) / 2, w, h)
}

internal object Displays {
    fun around(window: Window?): List<Display> = runCatching {
        val screens = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration.bounds }
        displaysOf(screens, window?.bounds ?: Rectangle())
    }.getOrDefault(emptyList())

    private var before: WindowPosition? = null

    /** The window fills the screen it is on, so it goes there first. Back on its own screen when it is small again. */
    suspend fun fill(display: Display, state: WindowState, window: Window?) {
        if (!display.hasWindow && window != null) {
            if (state.placement == WindowPlacement.Fullscreen) {
                state.placement = WindowPlacement.Floating
                delay(SETTLES_MS)
            }
            before = state.position
            val place = placeOn(display.bounds, window.width, window.height)
            state.position = WindowPosition(place.x.dp, place.y.dp)
            delay(SETTLES_MS)
        }
        state.placement = WindowPlacement.Fullscreen
    }

    suspend fun leave(state: WindowState) {
        state.placement = WindowPlacement.Floating
        val back = before ?: return
        before = null
        delay(SETTLES_MS)
        state.position = back
    }

    /** macOS slides a window into full screen and back */
    private const val SETTLES_MS = 900L
}

/** Asks which screen to fill, only when there are several */
@Composable
internal fun DisplayMenu(displays: List<Display>?, onPick: (Display) -> Unit, onClose: () -> Unit) {
    Box {
        DropdownMenu(displays != null, onDismissRequest = onClose, offset = DpOffset(0.dp, 0.dp)) {
            displays.orEmpty().forEach { display -> DropdownMenuItem(text = { Text(display.title) }, onClick = { onPick(display) }) }
        }
    }
}
