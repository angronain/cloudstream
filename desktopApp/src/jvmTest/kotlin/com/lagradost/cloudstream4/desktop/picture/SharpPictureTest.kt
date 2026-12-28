package com.lagradost.cloudstream4.desktop.picture

import com.lagradost.cloudstream4.desktop.player.picture.PictureWatch
import com.lagradost.cloudstream4.desktop.player.picture.PowerSource
import com.lagradost.cloudstream4.desktop.player.picture.SharpRules
import com.lagradost.cloudstream4.desktop.player.picture.SharpShader
import com.lagradost.cloudstream4.desktop.player.picture.TooMuch
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SharpPictureTest {
    @Test
    fun `only pictures smaller than their place are sharpened`() {
        assertTrue(SharpRules.enlarges(1920, 1080, 3024f, 1701f))
        assertTrue(SharpRules.enlarges(1280, 720, 1920f, 1080f))
        assertFalse(SharpRules.enlarges(1920, 1080, 1920f, 1080f))
        assertFalse(SharpRules.enlarges(1920, 1080, 480f, 270f))
        assertFalse(SharpRules.enlarges(3840, 2160, 3024f, 1701f))
        assertFalse(SharpRules.enlarges(0, 0, 3024f, 1701f))
    }

    /** Plays at [perSecond] pictures, fewer while sharpened if [whenSharp] says so. Returns how many seconds were sharp. */
    private class Player(val watch: PictureWatch, var nowMs: Double = 0.0) {
        fun play(seconds: Double, perSecond: Double, whenSharp: Double = perSecond, pixels: Long = 5_000_000): Double {
            val end = nowMs + seconds * 1000
            var sharpMs = 0.0
            var sharp = false
            while (nowMs < end) {
                val step = 1000 / if (sharp) whenSharp else perSecond
                nowMs += step
                if (sharp) sharpMs += step
                sharp = watch.next(nowMs.toLong(), pixels)
            }
            return sharpMs / 1000
        }
    }

    @Test
    fun `a computer that keeps up sharpens after the first moment`() {
        for (rate in listOf(23.976, 25.0, 60.0)) {
            val sharp = Player(PictureWatch(TooMuch())).play(60.0, rate)
            assertTrue(sharp in 58.0..59.0, "$rate: $sharp")
        }
    }

    @Test
    fun `late pictures turn it off, for the next video too but not in a small window`() {
        val tooMuch = TooMuch()
        val first = Player(PictureWatch(tooMuch))
        assertTrue(first.play(60.0, 60.0, whenSharp = 40.0) < 3)
        assertEquals(0.0, Player(PictureWatch(tooMuch), first.nowMs).play(60.0, 60.0, whenSharp = 40.0))
        assertTrue(Player(PictureWatch(tooMuch), first.nowMs).play(10.0, 60.0, pixels = 1_000_000) > 8)
        // Fewer pictures are less work as well
        assertTrue(Player(PictureWatch(tooMuch), first.nowMs).play(10.0, 24.0) > 8)
        assertTrue(Player(PictureWatch(tooMuch), first.nowMs + 31 * 60_000).play(10.0, 60.0) > 8)
    }

    @Test
    fun `a video that gets slower by itself stays sharp`() {
        val player = Player(PictureWatch(TooMuch()))
        player.play(10.0, 50.0)
        // Half the speed, or a bad connection
        assertTrue(player.play(60.0, 25.0) > 57)
        player.play(20.0, 50.0)
        assertTrue(player.play(20.0, 50.0) > 19)
    }

    @Test
    fun `pauses are not late pictures`() {
        val player = Player(PictureWatch(TooMuch()))
        player.play(5.0, 24.0)
        repeat(20) {
            player.nowMs += 5_000
            assertTrue(player.play(3.0, 24.0) > 2.9)
        }
    }

    @Test
    fun `the battery is recognized`() {
        assertTrue(PowerSource.ofPmset("Now drawing from 'Battery Power'\n -InternalBattery-0 (id=1)\t80%; discharging; 3:10 remaining present: true"))
        assertFalse(PowerSource.ofPmset("Now drawing from 'AC Power'\n -InternalBattery-0 (id=1)\t100%; charged; 0:00 remaining present: true"))
        assertFalse(PowerSource.ofPmset(""))

        val folder = Files.createTempDirectory("power").toFile()
        fun supply(name: String, vararg values: Pair<String, String>) = values.forEach { (key, value) ->
            File(folder, name).mkdirs()
            File(folder, "$name/$key").writeText("$value\n")
        }
        try {
            assertFalse(PowerSource.ofFolder(File(folder, "missing")))
            supply("mouse", "type" to "Battery", "scope" to "Device", "status" to "Discharging")
            assertFalse(PowerSource.ofFolder(folder))
            supply("BAT0", "type" to "Battery", "status" to "Discharging")
            supply("AC", "type" to "Mains", "online" to "0")
            assertTrue(PowerSource.ofFolder(folder))
            supply("AC", "online" to "1")
            assertFalse(PowerSource.ofFolder(folder))
        } finally {
            folder.deleteRecursively()
        }
    }

    /** The middle row of a picture with [shades] from left to right, three times as large. Drawn by the processor. */
    private fun enlarged(shades: List<Int>): List<Int> {
        val info = ImageInfo.makeN32(shades.size, 8, ColorAlphaType.OPAQUE)
        val bytes = ByteArray(shades.size * 8 * 4) { if (it % 4 == 3) -1 else shades[it / 4 % shades.size].toByte() }
        val surface = Surface.makeRasterN32Premul(shades.size * 3, 24)
        Image.makeRaster(info, bytes, shades.size * 4).use { image ->
            val pixels = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, FilterMipmap(FilterMode.NEAREST, MipmapMode.NONE))
            surface.canvas.drawRect(Rect.makeWH(shades.size * 3f, 24f), Paint().apply { shader = SharpShader.of(pixels, 1 / 3f, 1 / 3f)!! })
        }
        val result = Bitmap().apply { allocN32Pixels(shades.size * 3, 24) }
        surface.readPixels(result, 0, 0)
        return List(shades.size * 3) { result.getColor(it, 12) and 0xff }
    }

    @Test
    fun `an edge gets steep without a halo`() {
        val row = enlarged(List(8) { 40 } + 120 + List(8) { 200 })
        assertTrue(row.all { it in 40..200 }, "$row")
        assertEquals(row.sorted(), row)
        // Drawn as usual it takes six pixels from one shade to the other
        assertTrue(row.count { it in 48..192 } <= 5, "$row")
    }

    @Test
    fun `flat parts keep their color and faint noise is not made stronger`() {
        assertEquals(setOf(90), enlarged(List(12) { 90 }).toSet())
        val noise = List(16) { if (it % 4 < 2) 100 else 103 }
        assertTrue(enlarged(noise).all { it in 100..103 })
    }
}
