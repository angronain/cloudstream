package com.lagradost.cloudstream4.desktop.player

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.player.picture.SharpPicture
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import java.util.zip.CRC32C
import kotlin.math.ceil

/**
 * One picture of a video. VLC writes it right into memory that belongs to Skia, which keeps it for as long as something
 * still draws it, so nothing has to be copied to be safe from the next picture.
 */
internal class VideoPicture(val format: PictureFormat) {
    private val memory = format.planes.map { Data.makeUninitialized(it.bytes) }

    /** Where VLC writes each plane */
    val addresses: LongArray = LongArray(memory.size) { memory[it].writableData() }

    private var images: List<Image>? = null

    /** The same for two pictures that look the same. Only before [finish]. */
    fun checksum(): Long = CRC32C().also { sum ->
        addresses.forEachIndexed { i, address -> sum.update(Pointer(address).getByteBuffer(0, format.planes[i].bytes.toLong())) }
    }.value

    /** VLC is done with it, it does not change from here on */
    fun finish() {
        images = memory.mapIndexed { i, data ->
            val plane = format.planes[i]
            val type = if (format.colors == null) ColorType.N32 else PlaneTypes.of(plane, format.colors.kind)!!
            Image.makeRaster(ImageInfo(plane.width, plane.height, type, if (type == ColorType.N32) ColorAlphaType.OPAQUE else ColorAlphaType.PREMUL), data, plane.pitch)
        }
        memory.forEach { it.close() }
    }

    /** Fills all there is to draw on, unless it should [keepShape] and sit in the middle of that. [sharp] when it may be drawn sharper. */
    fun draw(scope: DrawScope, keepShape: Boolean = false, sharp: SharpPicture? = null) {
        val fit = minOf(scope.size.width / format.width, scope.size.height / format.height)
        val size = if (keepShape) Size(format.width * fit, format.height * fit) else scope.size
        scope.translate((scope.size.width - size.width) / 2, (scope.size.height - size.height) / 2) {
            drawIntoCanvas {
                // Also below the sharper one, Skia leaves that out if the driver refuses it
                draw(it.nativeCanvas, size.width, size.height)
                sharp?.draw(it.nativeCanvas, this@VideoPicture, size.width, size.height)
            }
        }
    }

    /** Stretched to this size */
    fun draw(canvas: Canvas, width: Float, height: Float) {
        val images = images?.takeIf { it.isNotEmpty() } ?: return
        if (width <= 0 || height <= 0) return
        val area = Rect.makeWH(width, height)
        if (format.colors == null) {
            canvas.drawImageRect(images[0], Rect.makeWH(format.width.toFloat(), format.height.toFloat()), area, LINEAR, null, true)
            return
        }
        PictureShader.of(format.colors, images, format.width / width, format.height / height)?.let(::forScreen)?.use { shader ->
            Paint().use { paint ->
                paint.shader = shader
                canvas.drawRect(area, paint)
            }
        }
    }

    /** [colors] of this picture as the screen needs them, which only differ for HDR. Closes [colors]. */
    fun forScreen(colors: Shader): Shader = HdrShader.of(colors, format.colors?.light ?: LightCurve.Usual)

    /** Its colours as a shader with the pixels one apart, null when there is nothing to show. Still to be made fit [forScreen]. */
    fun shader(): Shader? {
        val images = images?.takeIf { it.isNotEmpty() } ?: return null
        return if (format.colors == null) images[0].makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, LINEAR) else PictureShader.of(format.colors, images, 1f, 1f)
    }

    /** Only once nothing draws it anymore. What was drawn already keeps what it needs. */
    fun close() {
        images?.forEach { it.close() } ?: memory.forEach { it.close() }
        images = emptyList()
    }

    internal companion object {
        val LINEAR = FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE)
    }
}

/**
 * What Skia should take the planes of a video for. Its Kotlin side has the names of the newer kinds in another order than
 * Skia itself, so each is found by trying which one reads a sample back right.
 */
internal object PlaneTypes {
    private val one8 = ColorType.ALPHA_8
    private val one16: ColorType? by lazy { find(byteArrayOf(0x34, 0x40)) { it[3] == 0x40 } }
    private val two8: ColorType? by lazy { find(byteArrayOf(0x40, 0x20)) { it[0] == 0x40 && it[1] == 0x20 } }

    /** Null if Skia has none for it */
    fun of(plane: PlaneSize, kind: PlaneKind): ColorType? = when {
        plane.bytesPerPixel == 1 -> one8
        plane.bytesPerPixel == 2 -> if (kind.bits > 8) one16 else two8
        else -> null
    }

    private fun find(sample: ByteArray, isIt: (List<Int>) -> Boolean): ColorType? =
        ColorType.entries.firstOrNull { type -> runCatching { isIt(read(type, sample)) }.getOrDefault(false) }

    /** A picture of one pixel, as red, green, blue and alpha */
    private fun read(type: ColorType, sample: ByteArray): List<Int> = "rgba".map { channel ->
        Image.makeRaster(ImageInfo(1, 1, type, ColorAlphaType.PREMUL), sample, sample.size).use { image ->
            val effect = RuntimeEffect.makeForShader("uniform shader image; half4 main(float2 p) { return half4(half3(image.eval(p).$channel), 1); }")
            Surface.makeRasterN32Premul(1, 1).use { surface ->
                val builder = RuntimeShaderBuilder(effect)
                builder.child("image", image.makeShader())
                Paint().use { paint ->
                    paint.shader = builder.makeShader()
                    surface.canvas.drawPaint(paint)
                }
                Bitmap().use { pixels ->
                    pixels.allocN32Pixels(1, 1, true)
                    surface.readPixels(pixels, 0, 0)
                    pixels.getColor(0, 0) and 0xff
                }
            }
        }
    }
}

/** Turns the planes of a video into red, green and blue on the graphics chip, for each pixel that is drawn */
internal object PictureShader {
    /** Pictures made smaller look at more than one place for each pixel, else fine lines flicker */
    fun taps(shrink: Float): Int = ceil(shrink / 1.5f - 0.01f).toInt().coerceIn(1, MAX_TAPS)

    private const val MAX_TAPS = 6

    private fun code(taps: Int, pairs: Boolean) = """
        uniform shader light;
        ${if (pairs) "uniform shader colors;" else "uniform shader blue; uniform shader red;"}
        uniform float2 scale;
        uniform float2 colorScale;
        uniform float2 colorShift;
        uniform float4 range;
        uniform float4 matrix;
        uniform float dither;

        half4 main(float2 place) {
            float y = 0;
            float2 c = float2(0);
            for (int i = 0; i < $taps; i++) {
                for (int j = 0; j < $taps; j++) {
                    float2 at = (place + (float2(float(i), float(j)) + 0.5) / $taps.0 - 0.5) * scale;
                    float2 colorAt = at * colorScale + colorShift;
                    y += float(light.eval(at).a);
                    c += ${if (pairs) "float2(colors.eval(colorAt).rg)" else "float2(float(blue.eval(colorAt).a), float(red.eval(colorAt).a))"};
                }
            }
            y = y / ${taps * taps}.0 * range.x + range.y;
            c = c / ${taps * taps}.0 * range.z + range.w;
            float3 rgb = y + float3(matrix.x * c.y, matrix.y * c.x + matrix.z * c.y, matrix.w * c.x);
            // Spreads what does not fit in 8 bits over the pixels around, so 10 bit videos have smooth skies
            rgb += dither * (fract(52.9829189 * fract(dot(place, float2(0.06711056, 0.00583715)))) - 0.5);
            return half4(half3(clamp(rgb, 0.0, 1.0)), 1);
        }
    """

    private val effects = HashMap<Pair<Int, Boolean>, RuntimeEffect?>()

    @Synchronized
    private fun effect(taps: Int, pairs: Boolean): RuntimeEffect? = effects.getOrPut(taps to pairs) {
        try {
            RuntimeEffect.makeForShader(code(taps, pairs))
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    /** False if this computer's Skia does not take the code, VLC makes the colours then */
    fun takes(format: PictureFormat): Boolean = format.colors?.let { colors ->
        effect(1, colors.kind.pairs) != null && format.planes.all { PlaneTypes.of(it, colors.kind) != null }
    } ?: true

    fun of(colors: PlaneColors, images: List<Image>, across: Float, down: Float) = effect(taps(maxOf(across, down)), colors.kind.pairs)?.let { effect ->
        val planes = images.map { it.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, VideoPicture.LINEAR) }
        try {
            RuntimeShaderBuilder(effect).use { builder ->
                (if (colors.kind.pairs) listOf("light", "colors") else listOf("light", "blue", "red")).forEachIndexed { i, name -> builder.child(name, planes[i]) }
                builder.uniform("scale", across, down)
                builder.uniform("colorScale", 1f / (1 shl colors.kind.halfWidth), 1f / (1 shl colors.kind.halfHeight))
                builder.uniform("colorShift", colors.chromaShift.first.toFloat(), colors.chromaShift.second.toFloat())
                builder.uniform("range", colors.luma.first.toFloat(), colors.luma.second.toFloat(), colors.chroma.first.toFloat(), colors.chroma.second.toFloat())
                builder.uniform("matrix", colors.redFromRed.toFloat(), colors.greenFromBlue.toFloat(), colors.greenFromRed.toFloat(), colors.blueFromBlue.toFloat())
                builder.uniform("dither", if (colors.kind.bits > 8 && colors.light == LightCurve.Usual) 1f / 255 else 0f)
                builder.makeShader()
            }
        } finally {
            planes.forEach { it.close() }
        }
    }
}
