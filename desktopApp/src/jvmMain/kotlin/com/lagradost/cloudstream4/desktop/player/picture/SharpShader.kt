package com.lagradost.cloudstream4.desktop.player.picture

import com.lagradost.cloudstream3.mvvm.logError
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.Shader

/**
 * Enlarges a picture on the graphics chip along its edges instead of across them, so lines stay clean and thin, and makes
 * them steeper. A color never goes past the four pixels around it, so there are no halos, and where hardly anything
 * changes nothing is made steeper, so neither is the noise of a compressed video.
 *
 * The enlarging is EASU of AMD's FidelityFX Super Resolution 1.0, written anew for Skia. The rest is not part of it.
 * FidelityFX Super Resolution has this licence (MIT):
 *
 * Copyright (c) 2021 Advanced Micro Devices, Inc. All rights reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy,
 * modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
 * Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
 * WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE,
 * ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
internal object SharpShader {
    private val code = """
        uniform shader picture;
        uniform float2 scale;

        // How strongly the picture changes around c, and which way
        void look(inout half2 way, inout half edge, half share, half a, half b, half c, half d, half e) {
            half2 change = half2(d - b, e - a);
            half2 most = max(half2(abs(d - c), abs(e - c)), half2(abs(c - b), abs(c - a)));
            half2 part = saturate(abs(change) / max(most, half2(0.001)));
            way += change * share;
            edge += dot(part, part) * share;
        }

        // Of a pixel this far away, less than nothing for some, which is what keeps edges steep
        half weight(float2 off, half2 way, half2 shape, half2 lobe) {
            half2 o = half2(off);
            half2 v = half2(dot(o, way), dot(o, half2(-way.y, way.x))) * shape;
            half far = min(dot(v, v), lobe.y);
            half base = 0.4 * far - 1;
            half window = lobe.x * far - 1;
            return (1.5625 * base * base - 0.5625) * window * window;
        }

        half4 main(float2 at) {
            float2 place = at * scale - 0.5;
            float2 whole = floor(place);
            float2 p = place - whole;
            whole += 0.5;
            // The pixels around, the place is between f, g, j and k
            //   b c
            // e f g h
            // i j k l
            //   n o
            half3 b = picture.eval(whole + float2(0, -1)).rgb, c = picture.eval(whole + float2(1, -1)).rgb;
            half3 e = picture.eval(whole + float2(-1, 0)).rgb, f = picture.eval(whole).rgb;
            half3 g = picture.eval(whole + float2(1, 0)).rgb, h = picture.eval(whole + float2(2, 0)).rgb;
            half3 i = picture.eval(whole + float2(-1, 1)).rgb, j = picture.eval(whole + float2(0, 1)).rgb;
            half3 k = picture.eval(whole + float2(1, 1)).rgb, l = picture.eval(whole + float2(2, 1)).rgb;
            half3 n = picture.eval(whole + float2(0, 2)).rgb, o = picture.eval(whole + float2(1, 2)).rgb;

            const half3 LIGHT = half3(0.25, 0.5, 0.25);
            half4 top = half4(dot(b, LIGHT), dot(c, LIGHT), dot(n, LIGHT), dot(o, LIGHT));
            half4 upper = half4(dot(e, LIGHT), dot(f, LIGHT), dot(g, LIGHT), dot(h, LIGHT));
            half4 lower = half4(dot(i, LIGHT), dot(j, LIGHT), dot(k, LIGHT), dot(l, LIGHT));

            half2 way = half2(0);
            half edge = 0;
            half2 q = half2(p);
            look(way, edge, (1 - q.x) * (1 - q.y), top.x, upper.x, upper.y, upper.z, lower.y);
            look(way, edge, q.x * (1 - q.y), top.y, upper.y, upper.z, upper.w, lower.z);
            look(way, edge, (1 - q.x) * q.y, upper.y, lower.x, lower.y, lower.z, top.z);
            look(way, edge, q.x * q.y, upper.z, lower.y, lower.z, lower.w, top.w);
            half size = length(way);
            // A narrow kernel along a clear edge, a round one elsewhere
            way = size < 0.003 ? half2(1, 0) : way / size;
            edge = edge * edge * 0.25;
            half2 shape = half2(1 + (1 / max(abs(way.x), abs(way.y)) - 1) * edge, 1 - 0.5 * edge);
            half2 lobe = half2(0.5 - 0.29 * edge, 1 / (0.5 - 0.29 * edge));

            half4 w1 = half4(weight(float2(0, -1) - p, way, shape, lobe), weight(float2(1, -1) - p, way, shape, lobe),
                weight(float2(0, 2) - p, way, shape, lobe), weight(float2(1, 2) - p, way, shape, lobe));
            half4 w2 = half4(weight(float2(-1, 0) - p, way, shape, lobe), weight(-p, way, shape, lobe),
                weight(float2(1, 0) - p, way, shape, lobe), weight(float2(2, 0) - p, way, shape, lobe));
            half4 w3 = half4(weight(float2(-1, 1) - p, way, shape, lobe), weight(float2(0, 1) - p, way, shape, lobe),
                weight(float2(1, 1) - p, way, shape, lobe), weight(float2(2, 1) - p, way, shape, lobe));
            half3 sum = b * w1.x + c * w1.y + n * w1.z + o * w1.w + e * w2.x + f * w2.y + g * w2.z + h * w2.w + i * w3.x + j * w3.y + k * w3.z + l * w3.w;
            half total = dot(w1 + w2 + w3, half4(1));
            half3 color = sum / total;

            // How the pixels around would look out of focus, what differs from that is detail
            half4 dx = half4(-1, 0, 1, 2) - q.x;
            half4 dy = half4(-1, 0, 1, 2) - q.y;
            half4 bx = exp(-0.5 * dx * dx);
            half4 by = exp(-0.5 * dy * dy);
            half soft = dot(top, half4(bx.yz * by.x, bx.yz * by.w)) + dot(upper, bx) * by.y + dot(lower, bx) * by.z;
            half all = (bx.y + bx.z) * (by.x + by.w) + (bx.x + bx.y + bx.z + bx.w) * (by.y + by.z);
            half4 most = max(max(top, upper), lower);
            half4 least = min(min(top, upper), lower);
            half range = max(max(most.x, most.y), max(most.z, most.w)) - min(min(least.x, least.y), min(least.z, least.w));
            half detail = dot(color, LIGHT) - soft / all;
            // Not below changes that are likely only noise
            color += 0.6 * smoothstep(0.04, 0.15, range) * detail;
            return half4(clamp(color, min(min(f, g), min(j, k)), max(max(f, g), max(j, k))), 1);
        }
    """

    private val effect: RuntimeEffect? by lazy {
        try {
            RuntimeEffect.makeForShader(code)
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    /**
     * [picture] enlarged, null if Skia does not take the code. Its pixels are one apart and it is only asked for their
     * middles, any shader will do. [across] and [down] are how many of them there are for one that is drawn.
     */
    fun of(picture: Shader, across: Float, down: Float): Shader? = effect?.let { effect ->
        RuntimeShaderBuilder(effect).use { builder ->
            builder.child("picture", picture)
            builder.uniform("scale", across, down)
            builder.makeShader()
        }
    }
}
