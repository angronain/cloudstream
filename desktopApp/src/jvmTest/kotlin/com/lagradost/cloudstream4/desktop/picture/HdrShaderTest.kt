package com.lagradost.cloudstream4.desktop.picture

import com.lagradost.cloudstream4.desktop.player.ColorMatrix
import com.lagradost.cloudstream4.desktop.player.HdrShader
import com.lagradost.cloudstream4.desktop.player.LightCurve
import com.lagradost.cloudstream4.desktop.player.PictureFormat
import com.lagradost.cloudstream4.desktop.player.SourceFormat
import com.lagradost.cloudstream4.desktop.player.VideoPicture
import com.lagradost.cloudstream4.desktop.player.picture.SharpShader
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HdrShaderTest {
    private fun source(light: LightCurve) = SourceFormat("I0AL", 32, 32, 32, 32, ColorMatrix.Bt2020, light = light)

    /** What a picture of one colour looks like, from the numbers of its red, green and blue between 0 and 1 */
    private fun shown(light: LightCurve, numbers: List<Double>, sharper: Boolean = false): List<Int> {
        val (r, g, b) = numbers
        val matrix = ColorMatrix.Bt2020
        val y = matrix.red * r + (1 - matrix.red - matrix.blue) * g + matrix.blue * b
        val samples = listOf(64 + 876 * y, 512 + 896 * (b - y) / (2 * (1 - matrix.blue)), 512 + 896 * (r - y) / (2 * (1 - matrix.red))).map { it.roundToInt() }
        val picture = VideoPicture(PictureFormat.planes(source(light))!!)
        picture.format.planes.forEachIndexed { i, plane ->
            Pointer(picture.addresses[i]).write(0, ShortArray(plane.width * plane.height) { samples[i].toShort() }, 0, plane.width * plane.height)
        }
        picture.finish()
        Surface.makeRasterN32Premul(32, 32).use { surface ->
            if (sharper) Paint().use { paint ->
                paint.shader = picture.forScreen(SharpShader.of(picture.shader()!!, 0.5f, 0.5f)!!)
                surface.canvas.drawPaint(paint)
            } else picture.draw(surface.canvas, 32f, 32f)
            picture.close()
            Bitmap().use { pixels ->
                pixels.allocN32Pixels(32, 32, true)
                surface.readPixels(pixels, 0, 0)
                // Not one pixel, neighbours differ a little on purpose
                return listOf(16, 8, 0).map { shift -> (0 until 1024).map { pixels.getColor(it % 32, it / 32) shr shift and 0xff }.average().roundToInt() }
            }
        }
    }

    private fun assertClose(wanted: List<Int>, got: List<Int>, what: String) =
        assertTrue(wanted.zip(got).all { (a, b) -> abs(a - b) <= 2 }, "$what: $got instead of $wanted")

    private fun gray(nits: Double, sharper: Boolean = false) = shown(LightCurve.Pq, List(3) { HdrShader.pq(nits) }, sharper)

    @Test
    fun `what VLC says about the light is read`() {
        assertEquals(listOf(LightCurve.Pq, LightCurve.Hlg, LightCurve.Usual, LightCurve.Usual), listOf(6, 8, 5, 0).map(LightCurve::of))
        val ints = IntArray(SourceFormat.INTS).apply {
            "I0AL".forEachIndexed { i, char -> this[0] = this[0] or (char.code shl (8 * i)) }
            this[1] = 3840; this[2] = 2176; this[5] = 3840; this[6] = 2160
            this[26] = 6
        }
        val format = SourceFormat.read("I0AL", ints)
        assertEquals(LightCurve.Pq, format?.light)
        // HDR that does not name its colours has the ones all HDR has
        assertEquals(ColorMatrix.Bt2020, format?.matrix)
        assertEquals(LightCurve.Pq, PictureFormat.planes(format!!)?.colors?.light)
    }

    @Test
    fun `the brightness of HDR10 is the one of the standard`() {
        assertEquals(0.5081, HdrShader.pq(100.0), 0.0001)
        assertEquals(0.7518, HdrShader.pq(1000.0), 0.0001)
        assertEquals(1.0, HdrShader.pq(10_000.0), 0.0001)
    }

    @Test
    fun `dark and usual places stay as bright as they were made`() {
        // As ffmpeg shows them, which only cuts off above white
        for ((nits, wanted) in listOf(0.0 to 0, 5.0 to 48, 26.0 to 101, 50.0 to 135)) assertClose(List(3) { wanted }, gray(nits), "$nits nits")
        // A colour made for a normal screen (195, 151, 130) as HDR10 has it at the usual brightness
        assertClose(listOf(195, 151, 130), shown(LightCurve.Pq, listOf(93.7, 67.2, 48.8).map(HdrShader::pq)), "skin")
    }

    @Test
    fun `brighter places are pressed together and never go back down`() {
        val steps = listOf(0.0, 20.0, 80.0, 100.0, 150.0, 203.0, 300.0, 500.0, 800.0, 1000.0, 4000.0, 10_000.0).map { gray(it)[0] }
        assertEquals(steps.sorted(), steps)
        assertClose(listOf(228), listOf(steps[5]), "white")
        assertEquals(255, steps[9])
        assertEquals(255, steps.last())
    }

    @Test
    fun `the HDR of TV stations looks the same`() {
        // 75 percent is white in it, 203 nits
        assertClose(gray(203.0), shown(LightCurve.Hlg, List(3) { 0.75 }), "white")
        // 38 percent is a gray of 26 nits
        assertClose(gray(26.0), shown(LightCurve.Hlg, List(3) { 0.38 }), "gray")
        assertClose(listOf(0, 0, 0), shown(LightCurve.Hlg, List(3) { 0.0 }), "black")
        assertClose(listOf(255, 255, 255), shown(LightCurve.Hlg, List(3) { 1.0 }), "the brightest")
    }

    @Test
    fun `the sharper picture has the same colours`() {
        for (nits in listOf(10.0, 100.0, 400.0)) assertClose(gray(nits), gray(nits, sharper = true), "$nits nits")
    }

    @Test
    fun `all other videos are left alone`() {
        val shader = Shader.makeColor(0xff102030.toInt())
        assertSame(shader, HdrShader.of(shader, LightCurve.Usual))
        shader.close()
        // Half of the way from black to white, as always
        assertClose(listOf(128, 128, 128), shown(LightCurve.Usual, List(3) { 0.5 }), "gray")
    }
}
