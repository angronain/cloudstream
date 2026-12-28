package com.lagradost.cloudstream4.desktop.player.picture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.SharpMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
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

    /** False if [frame] is to be drawn as usual */
    fun draw(scope: DrawScope, frame: ImageBitmap): Boolean {
        val (width, height) = scope.size
        if (!wants(frame, frame.width, frame.height, width, height)) return false
        try {
            Image.makeFromBitmap(frame.asSkiaBitmap()).use { image ->
                image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, NEAREST).use { pixels ->
                    val shader = SharpShader.of(pixels, image.width / width, image.height / height)
                    if (shader == null) {
                        failed = true
                        return false
                    }
                    shader.use {
                        val area = Rect.makeWH(width, height)
                        scope.drawIntoCanvas { canvas ->
                            // Stays visible if the driver refuses the shader, Skia then leaves out what is drawn with it
                            canvas.nativeCanvas.drawImageRect(image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()), area, LINEAR, null, true)
                            Paint().use { paint ->
                                paint.shader = shader
                                canvas.nativeCanvas.drawRect(area, paint)
                            }
                        }
                    }
                }
            }
            return true
        } catch (t: Throwable) {
            logError(t)
            failed = true
            return false
        }
    }

    private companion object {
        val tooMuch = TooMuch()
        val NEAREST = FilterMipmap(FilterMode.NEAREST, MipmapMode.NONE)
        val LINEAR = FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE)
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

/** Draws [frame] sharper in place of the content, which shows the same picture and fills the same area */
internal fun Modifier.sharpened(sharp: SharpPicture?, frame: ImageBitmap): Modifier =
    if (sharp == null) this else drawWithContent { if (!sharp.draw(this, frame)) drawContent() }
