package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.player.ColorMatrix
import com.lagradost.cloudstream4.desktop.player.PictureFormat
import com.lagradost.cloudstream4.desktop.player.PictureShader
import com.lagradost.cloudstream4.desktop.player.PlaneColors
import com.lagradost.cloudstream4.desktop.player.PlaneKind
import com.lagradost.cloudstream4.desktop.player.PlaneSize
import com.lagradost.cloudstream4.desktop.player.PlaneTypes
import com.lagradost.cloudstream4.desktop.player.SourceFormat
import com.lagradost.cloudstream4.desktop.player.VideoPicture
import com.lagradost.cloudstream4.desktop.player.picture.SharpShader
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PictureFormatTest {
    /** What VLC 3.0 has in memory for a 1080p video decoded by dav1d */
    private fun described(chroma: String = "I420", change: IntArray.() -> Unit = {}) = IntArray(SourceFormat.INTS).apply {
        this[0] = chroma.foldIndexed(0) { i, all, char -> all or (char.code shl (8 * i)) }
        this[1] = 1920; this[2] = 1152; this[5] = 1920; this[6] = 1080
        this[25] = 5; this[26] = 2; this[27] = 2
        change()
    }

    @Test
    fun `VLC's description of a video is read`() {
        assertEquals(SourceFormat("I420", 1920, 1152, 1920, 1080, ColorMatrix.Bt709), SourceFormat.read("I420", described()))
        assertEquals(ColorMatrix.Bt601, SourceFormat.read("I420", described { this[27] = 1 })?.matrix)
        assertNull(assertNotNull(SourceFormat.read("I420", described { this[27] = 0 })).matrix)
        // Only its first byte counts
        assertEquals(true, SourceFormat.read("I420", described { this[28] = 0x7fff01 })?.fullRange)
        assertEquals(false, SourceFormat.read("I420", described { this[28] = 0x7fff00 })?.fullRange)
        // HDR from the AV1 decoder, which says 709
        assertEquals(ColorMatrix.Bt2020, SourceFormat.read("I0AL", described("I0AL") { this[25] = 4 })?.matrix)
    }

    @Test
    fun `anything that does not look like VLC's description is left alone`() {
        assertNull(SourceFormat.read("I420", described("NV12")))
        assertNull(SourceFormat.read("I420", IntArray(4)))
        assertNull(SourceFormat.read("I420", described { this[5] = 4000 }))
        assertNull(SourceFormat.read("I420", described { this[6] = 0 }))
        assertNull(SourceFormat.read("I420", described { this[27] = 77 }))
    }

    @Test
    fun `planes have the size of what is shown, not of the padding`() {
        val planes = assertNotNull(PictureFormat.planes(SourceFormat("I420", 1920, 1152, 1920, 1080)))
        assertEquals(listOf(PlaneSize(1920, 1080, 1), PlaneSize(960, 540, 1), PlaneSize(960, 540, 1)), planes.planes)
        assertEquals("I420", planes.chroma)
        val odd = assertNotNull(PictureFormat.planes(SourceFormat("I0AL", 1008, 578, 999, 561)))
        assertEquals(PlaneSize(500, 281, 2), odd.planes[1])
        // Asked for by the name it has, else VLC converts it
        assertEquals("J420", PictureFormat.planes(SourceFormat("J420", 640, 480, 640, 480))?.chroma)
        assertNull(PictureFormat.planes(SourceFormat("RV16", 640, 480, 640, 480)))
        assertNull(PictureFormat.planes(SourceFormat("I420", 7680, 4320, 7680, 4320)))
    }

    @Test
    fun `pictures of the chip are asked for higher, so VLC draws the subtitles`() {
        val eight = assertNotNull(PictureFormat.chipPlanes(SourceFormat("CVPN", 1920, 1088, 1920, 1080)))
        assertEquals("NV12", eight.chroma)
        assertTrue(eight.height > 1088)
        assertEquals(PlaneSize(960, eight.height / 2, 2), eight.planes[1])
        assertEquals("I0AL", PictureFormat.chipPlanes(SourceFormat("CVPP", 3840, 2160, 3840, 2160))?.chroma)
        assertNull(PictureFormat.chipPlanes(SourceFormat("I420", 1920, 1080, 1920, 1080)))
    }

    @Test
    fun `videos that do not say their colours get the usual ones`() {
        fun matrix(height: Int) = PictureFormat.planes(SourceFormat("I420", 720, height, 720, height))?.colors?.matrix
        assertEquals(ColorMatrix.Bt601, matrix(480))
        assertEquals(ColorMatrix.Bt601, matrix(576))
        assertEquals(ColorMatrix.Bt709, matrix(720))
    }

    @Test
    fun `colour samples lie where the video says`() {
        fun shift(place: Int, kind: PlaneKind = PlaneKind.I420) = PlaneColors(kind, ColorMatrix.Bt709, false, place).chromaShift
        assertEquals(0.25 to 0.0, shift(0))
        assertEquals(0.0 to 0.0, shift(2))
        assertEquals(0.25 to 0.25, shift(3))
        assertEquals(0.0 to 0.0, shift(3, PlaneKind.I444))
        // HDR has them at the upper left unless it says otherwise
        assertEquals(0.25 to 0.25, PictureFormat.planes(SourceFormat("I0AL", 3840, 2160, 3840, 2160, ColorMatrix.Bt2020))?.colors?.chromaShift)
    }

    @Test
    fun `smaller pictures look at more places`() {
        assertEquals(1, PictureShader.taps(0.5f))
        assertEquals(1, PictureShader.taps(1.5f))
        assertEquals(2, PictureShader.taps(2f))
        assertEquals(6, PictureShader.taps(100f))
    }

    /** The colour a picture of one colour ends up with, drawn like in the player */
    private fun drawn(chroma: String, matrix: ColorMatrix, fullRange: Boolean, rgb: List<Double>): List<Int> {
        val format = PictureFormat.planes(SourceFormat(chroma, 16, 16, 16, 16, matrix, fullRange))!!
        val kind = format.colors!!.kind
        val y = matrix.red * rgb[0] + (1 - matrix.red - matrix.blue) * rgb[1] + matrix.blue * rgb[2]
        val u = (rgb[2] - y) / (2 * (1 - matrix.blue))
        val v = (rgb[0] - y) / (2 * (1 - matrix.red))
        val step = 1 shl (kind.bits - 8)
        val top = (1 shl kind.bits) - 1
        val light = if (fullRange) y * top else (16 + 219 * y) * step
        val (blue, red) = listOf(u, v).map { if (fullRange) it * top + 128 * step else (128 + 224 * it) * step }
        val picture = VideoPicture(format)
        val samples = if (kind.pairs) listOf(listOf(light), listOf(blue, red)) else listOf(listOf(light), listOf(blue), listOf(red))
        format.planes.forEachIndexed { i, plane ->
            val bytes = samples[i].flatMap { value ->
                val number = value.roundToInt()
                if (kind.bits > 8) listOf(number.toByte(), (number shr 8).toByte()) else listOf(number.toByte())
            }
            Pointer(picture.addresses[i]).write(0, ByteArray(plane.bytes) { bytes[it % bytes.size] }, 0, plane.bytes)
        }
        picture.finish()
        Surface.makeRasterN32Premul(16, 16).use { surface ->
            picture.draw(surface.canvas, 16f, 16f)
            picture.close()
            Bitmap().use { pixels ->
                pixels.allocN32Pixels(16, 16, true)
                surface.readPixels(pixels, 0, 0)
                val color = pixels.getColor(8, 8)
                return listOf(color shr 16 and 0xff, color shr 8 and 0xff, color and 0xff)
            }
        }
    }

    @Test
    fun `every way of storing a picture gives the same colours`() {
        val colors = listOf(listOf(1.0, 1.0, 1.0), listOf(0.0, 0.0, 0.0), listOf(0.75, 0.2, 0.1), listOf(0.1, 0.6, 0.3), listOf(0.2, 0.3, 0.9))
        for (chroma in listOf("I420", "NV12", "I444", "I0AL", "I2AL", "I0CL")) for (matrix in ColorMatrix.entries) for (full in listOf(false, true)) for (rgb in colors) {
            val got = drawn(chroma, matrix, full, rgb)
            val wanted = rgb.map { (it * 255).roundToInt() }
            assertTrue(got.zip(wanted).all { (a, b) -> abs(a - b) <= 3 }, "$chroma $matrix full=$full: $got instead of $wanted")
        }
    }

    @Test
    fun `Skia has a type for every plane`() {
        for (kind in PlaneKind.entries) {
            val format = assertNotNull(PictureFormat.planes(SourceFormat(kind.chroma, 64, 64, 64, 64)))
            format.planes.forEach { assertNotNull(PlaneTypes.of(it, kind), "$kind") }
            assertTrue(PictureShader.takes(format))
        }
    }

    /** Red, green and blue of a picture drawn twice as large, the sharper way or as usual */
    private fun enlarged(format: PictureFormat, sharper: Boolean, sample: (plane: Int, x: Int, y: Int) -> Int): List<List<Int>> {
        val picture = VideoPicture(format)
        format.planes.forEachIndexed { i, plane ->
            val bytes = ByteArray(plane.bytes)
            for (y in 0 until plane.height) for (x in 0 until plane.width) {
                val value = sample(i, x, y)
                for (part in 0 until plane.bytesPerPixel) bytes[y * plane.pitch + x * plane.bytesPerPixel + part] = (value shr (8 * part)).toByte()
            }
            Pointer(picture.addresses[i]).write(0, bytes, 0, bytes.size)
        }
        picture.finish()
        Surface.makeRasterN32Premul(format.width * 2, format.height * 2).use { surface ->
            if (sharper) {
                val shader = SharpShader.of(picture.shader()!!, 0.5f, 0.5f)
                Paint().use { paint -> paint.shader = shader; surface.canvas.drawPaint(paint) }
            } else picture.draw(surface.canvas, format.width * 2f, format.height * 2f)
            picture.close()
            Bitmap().use { pixels ->
                pixels.allocN32Pixels(format.width * 2, format.height * 2, true)
                surface.readPixels(pixels, 0, 0)
                return listOf(16, 8, 0).map { shift -> List(format.width * format.height * 4) { pixels.getColor(it % (format.width * 2), it / (format.width * 2)) shr shift and 0xff } }
            }
        }
    }

    @Test
    fun `the sharper picture has the same colours in the same place`() {
        val light = { x: Int, y: Int -> if (x in 20..43 && y in 12..35) 190 else 70 }
        val cases = mapOf<String, Pair<PictureFormat, (Int, Int, Int) -> Int>>(
            "8 bit" to (PictureFormat.planes(SourceFormat("I420", 64, 48, 64, 48, ColorMatrix.Bt709))!! to { plane, x, y -> listOf(light(x, y), 110, 140)[plane] }),
            "HDR" to (PictureFormat.planes(SourceFormat("I0AL", 64, 48, 64, 48, ColorMatrix.Bt2020))!! to { plane, x, y -> 4 * listOf(light(x, y), 110, 140)[plane] }),
            "chip" to (PictureFormat.chipPlanes(SourceFormat("CVPN", 64, 46, 64, 46, ColorMatrix.Bt709))!! to { plane, x, y -> if (plane == 0) light(x, y) else 140 * 256 + 110 }),
            "colours by VLC" to (PictureFormat.rgb(64, 48) to { _, x, y -> light(x, y) * 0x010101 }),
        )
        for ((name, case) in cases) {
            val (format, sample) = case
            val usual = enlarged(format, false, sample)
            val sharp = enlarged(format, true, sample)
            for (color in 0..2) {
                assertTrue(abs(usual[color].average() - sharp[color].average()) < 1, "$name: ${usual[color].average()} and ${sharp[color].average()}")
                // Where the middle of the bright square lies
                fun middle(of: List<Int>, place: (Int) -> Int): Double {
                    val least = of.min()
                    return of.indices.sumOf { (of[it] - least).toDouble() * place(it) } / of.sumOf { it - least }
                }
                val across = format.width * 2
                assertTrue(abs(middle(usual[color]) { it % across } - middle(sharp[color]) { it % across }) < 0.25, "$name moved sideways")
                assertTrue(abs(middle(usual[color]) { it / across } - middle(sharp[color]) { it / across }) < 0.25, "$name moved up or down")
            }
        }
    }

    @Test
    fun `a picture is known again by what it shows`() {
        fun sum(change: Boolean): Long {
            val picture = VideoPicture(PictureFormat.rgb(64, 64))
            Pointer(picture.addresses[0]).setMemory(0, 64 * 64 * 4L, 7)
            if (change) Pointer(picture.addresses[0]).setByte(64 * 64 * 4L - 1, 8)
            return picture.checksum().also { picture.close() }
        }
        assertEquals(sum(false), sum(false))
        assertNotEquals(sum(false), sum(true))
    }
}
