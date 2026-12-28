package com.lagradost.cloudstream4.desktop.player.picture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.SharpMode
import com.lagradost.cloudstream4.desktop.player.VideoPicture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skiko.GraphicsApi
import java.awt.Window

/** Draws the pictures of a video sharper where they are enlarged, see [SharpShader]. Only for the UI thread. */
internal class SharpPicture(private val mode: SharpMode) {
    private val watch = PictureWatch(tooMuch)
    private var last: Any? = null
    private var sharpens = false
    private var isAllowed = false
    private var failed = false

    /** Looks from time to time if the computer is up to it */
    suspend fun followComputer() {
        while (true) {
            // The processor would take a second for a picture
            val hasChip = Window.getWindows().none { it is ComposeWindow && it.renderApi in setOf(GraphicsApi.SOFTWARE_FAST, GraphicsApi.SOFTWARE_COMPAT) }
            isAllowed = hasChip && (mode == SharpMode.Always || !withContext(Dispatchers.IO) { PowerSource.isBattery() })
            delay(30_000)
        }
    }

    /** If [picture] should be drawn sharper at this size. The same one can be drawn several times, below moving controls. */
    fun wants(picture: Any, width: Int, height: Int, shownWidth: Float, shownHeight: Float): Boolean {
        if (failed || !isAllowed || !SharpRules.enlarges(width, height, shownWidth, shownHeight)) return false
        if (mode == SharpMode.Always) return true
        if (picture !== last) {
            last = picture
            val before = sharpens
            sharpens = watch.next(System.nanoTime() / 1_000_000, shownWidth.toLong() * shownHeight.toLong())
            if (sharpens != before) AppLog.log("Player: sharper picture ${if (sharpens) "on" else "off"}, ${width}x$height at ${shownWidth.toInt()}x${shownHeight.toInt()}")
        }
        return sharpens
    }

    /** Over [video], which is drawn at this size already. Nothing if that is as good as it gets. */
    fun draw(canvas: Canvas, video: VideoPicture, width: Float, height: Float) {
        if (!wants(video, video.format.width, video.format.height, width, height)) return
        try {
            video.shader()?.use { pixels ->
                val shader = SharpShader.of(pixels, video.format.width / width, video.format.height / height)
                if (shader == null) failed = true
                else video.forScreen(shader).use { shown -> Paint().use { paint ->
                    paint.shader = shown
                    canvas.drawRect(Rect.makeWH(width, height), paint)
                } }
            }
        } catch (t: Throwable) {
            logError(t)
            failed = true
        }
    }

    private companion object {
        val tooMuch = TooMuch()
    }
}

/** For the video in this place, null while it is turned off */
@Composable
internal fun rememberSharpPicture(): SharpPicture? {
    val settings by AppData.settings.collectAsState()
    val mode = settings.sharpPicture
    if (mode == SharpMode.Off) return null
    val sharp = remember(mode) { SharpPicture(mode) }
    LaunchedEffect(sharp) { sharp.followComputer() }
    return sharp
}
