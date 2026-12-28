package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.Shader

/** What the numbers of a video say about brightness. All but [Usual] are HDR, whose numbers look pale and dark when shown as they are. */
internal enum class LightCurve {
    Usual,
    /** HDR10 and Dolby Vision with an HDR10 base: each number is a brightness of its own, up to 10000 nits */
    Pq,
    /** Of TV stations, relative to the brightest the screen can do */
    Hlg;

    companion object {
        /** From VLC's number for it */
        fun of(transfer: Int): LightCurve = when (transfer) {
            6 -> Pq
            8 -> Hlg
            else -> Usual
        }
    }
}

/**
 * Turns the colours of an HDR video into the ones of a normal screen, on the graphics chip.
 *
 * White (203 nits, ITU-R BT.2408) becomes the white of the screen. What is well below stays exactly as bright as it was
 * made, and what is above is pressed together with the curve of ITU-R BT.2390, which begins bending below white so bright
 * places keep some detail. Next to it, the curve of Hable was tried: it makes everything darker, faces too, and HDR
 * looking dark is what this is for. VLC 3 does not pass on how bright a video gets, so [PEAK] is what most are made for.
 *
 * The curve is used in both usual ways, half each: on each colour alone bright colours turn into another hue and white, on
 * the brightest one only they stay as colourful as neon.
 */
internal object HdrShader {
    /** Nits. Brighter places are white. */
    const val PEAK = 1000.0
    /** Nits */
    const val WHITE = 203.0

    private const val M1 = 2610.0 / 16384
    private const val M2 = 2523.0 / 32
    private const val C1 = 3424.0 / 4096
    private const val C2 = 2413.0 / 128
    private const val C3 = 2392.0 / 128

    /** The number HDR10 has for a brightness */
    fun pq(nits: Double): Double {
        val y = Math.pow(nits / 10_000, M1)
        return Math.pow((C1 + C2 * y) / (1 + C3 * y), M2)
    }

    private fun code(curve: LightCurve) = """
        uniform shader picture;
        uniform float3 bend;
        uniform float dither;

        // Between the numbers of HDR10 and light, where 1 is 10000 nits
        float4 light(float4 number) {
            float4 p = pow(max(number, 0.0), float4(${1 / M2}));
            return pow(max(p - $C1, 0.0) / ($C2 - $C3 * p), float4(${1 / M1}));
        }
        float3 number(float3 light) {
            float3 y = pow(max(light, 0.0), float3($M1));
            return pow(($C1 + $C2 * y) / (1.0 + $C3 * y), float3($M2));
        }

        half4 main(float2 place) {
            float3 coded = float3(picture.eval(place).rgb);
            ${if (curve == LightCurve.Hlg) """
            // To the light of a screen of 1000 nits, which has a curve for the whole picture on top
            float3 scene = mix(coded * coded / 3.0, (exp((coded - 0.55991073) / 0.17883277) + 0.28466892) / 12.0, step(0.5, coded));
            float3 shown = 0.1 * scene * pow(max(dot(scene, float3(0.2627, 0.678, 0.0593)), 0.000001), 0.2);
            coded = number(shown);
            """ else "float3 shown = light(float4(coded, 0.0)).rgb;"}
            // x is the peak, y where the curve begins and z where it ends
            float4 part = min(float4(coded, max(coded.r, max(coded.g, coded.b))) / bend.x, 1.0);
            float4 t = max(part - bend.y, 0.0) / (1.0 - bend.y);
            float4 bent = (2.0 * t * t * t - 3.0 * t * t + 1.0) * bend.y + (t * t * t - 2.0 * t * t + t) * (1.0 - bend.y) + (3.0 * t * t - 2.0 * t * t * t) * bend.z;
            float4 pressed = light(mix(part, bent, step(bend.y, part)) * bend.x);
            float brightest = max(shown.r, max(shown.g, shown.b));
            float3 rgb = 0.5 * (pressed.rgb + shown * (pressed.a / max(brightest, 0.0000001))) * ${10_000 / WHITE};
            // From the colours of BT.2020 to those of BT.709
            rgb = float3(
                dot(rgb, float3(1.660491, -0.587641, -0.072850)),
                dot(rgb, float3(-0.124550, 1.132900, -0.008349)),
                dot(rgb, float3(-0.018151, -0.100579, 1.118730)));
            rgb = pow(clamp(rgb, 0.0, 1.0), float3(${1 / 2.2}));
            rgb += dither * (fract(52.9829189 * fract(dot(place, float2(0.06711056, 0.00583715)))) - 0.5);
            return half4(half3(clamp(rgb, 0.0, 1.0)), 1);
        }
    """

    private val effects: Map<LightCurve, RuntimeEffect?> by lazy {
        listOf(LightCurve.Pq, LightCurve.Hlg).associateWith { curve ->
            try {
                RuntimeEffect.makeForShader(code(curve))
            } catch (t: Throwable) {
                logError(t)
                null
            }
        }
    }

    /** Where the curve begins and ends, both as a part of the number for the peak */
    private val end = pq(WHITE) / pq(PEAK)
    private val begin = 1.5 * end - 0.5

    /** [picture] in the colours of the screen, itself when it has them already or Skia does not take the code. Closes [picture]. */
    fun of(picture: Shader, curve: LightCurve): Shader {
        val effect = effects.takeIf { curve != LightCurve.Usual }?.get(curve) ?: return picture
        return picture.use {
            RuntimeShaderBuilder(effect).use { builder ->
                builder.child("picture", picture)
                builder.uniform("bend", pq(PEAK).toFloat(), begin.toFloat(), end.toFloat())
                builder.uniform("dither", 1f / 255)
                builder.makeShader()
            }
        }
    }
}
