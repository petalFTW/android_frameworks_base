/*
 * Copyright (C) 2026 The petalOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.petalos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.Log
import android.view.View
import android.widget.FrameLayout

// popup bg for liquid notifs: lock wallpaper dimmed, card is a clear lens that only bends at the rim.
// same maths as the liquid depth clock, just a rounded box instead of glyphs
class PetalAodLiquidBackdrop(context: Context, private val wallpaper: Bitmap) : FrameLayout(context) {

    var lensTarget: View? = null
    var cornerRadius = 0f

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val card = RectF()
    private val matrix = Matrix()
    private val wallShader = BitmapShader(wallpaper, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
        setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
    }
    private val lens: RuntimeShader? = runCatching { RuntimeShader(AGSL) }
        .onFailure { Log.w(TAG, "lens shader wont compile, plain wallpaper it is", it) }
        .getOrNull()

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.BLACK)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // centre crop, like the keyguard does it
        val s = maxOf(w / wallpaper.width.toFloat(), h / wallpaper.height.toFloat())
        matrix.setScale(s, s)
        matrix.postTranslate((w - wallpaper.width * s) / 2f, (h - wallpaper.height * s) / 2f)
        wallShader.setLocalMatrix(matrix)
    }

    override fun onDraw(canvas: Canvas) {
        val target = lensTarget ?: return
        // wallpaper fades in with the card, black underneath till then
        val a = (targetRect(target) * 255).toInt().coerceIn(0, 255)
        if (a == 0) return
        val l = lens
        if (l != null && canvas.isHardwareAccelerated && !card.isEmpty) {
            l.setInputShader("wallpaper", wallShader)
            l.setFloatUniform("box", card.left, card.top, card.right, card.bottom)
            l.setFloatUniform("radius", cornerRadius)
            l.setFloatUniform("band", minOf(card.height() * 0.22f, 26f * density))
            l.setFloatUniform("strength", 22f * density)
            l.setFloatUniform("dim", DIM)
            paint.colorFilter = null
            paint.shader = l
        } else {
            paint.shader = wallShader
            paint.colorFilter = android.graphics.PorterDuffColorFilter(
                Color.argb(((1f - DIM) * 255).toInt(), 0, 0, 0), android.graphics.PorterDuff.Mode.SRC_ATOP)
        }
        paint.alpha = a
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)

        if (card.isEmpty) return
        // hairline rim off the clock so the edge still reads on flat bits of wallpaper
        val inset = density * 0.5f
        rimPaint.strokeWidth = density
        rimPaint.shader = LinearGradient(card.left, card.top, card.right, card.bottom,
            intArrayOf(0xF5FFFFFF.toInt(), 0x99DFFAFF.toInt(), 0x30363050, 0x99F4C9EB.toInt(), 0xDDE9FFFB.toInt()),
            null, Shader.TileMode.CLAMP)
        rimPaint.alpha = a
        card.inset(inset, inset)
        canvas.drawRoundRect(card, cornerRadius, cornerRadius, rimPaint)
    }

    // card sits a couple of parents deep, walk up to us. fade lives on the wrapper so grab alpha too
    private fun targetRect(target: View): Float {
        var x = 0f
        var y = 0f
        var alpha = 1f
        var v: View? = target
        while (v != null && v !== this) {
            x += v.left + v.translationX
            y += v.top + v.translationY
            alpha *= v.alpha
            v = v.parent as? View
        }
        card.set(x, y, x + target.width, y + target.height)
        return alpha
    }

    companion object {
        private const val TAG = "PetalAodLiquid"
        // keep white text readable without tinting the card itself
        private const val DIM = 0.6f

        private const val AGSL = """
            uniform shader wallpaper;
            uniform float4 box;
            uniform float radius;
            uniform float band;
            uniform float strength;
            uniform float dim;
            float sdf(float2 p) {
                float2 c = (box.xy + box.zw) * 0.5;
                float2 q = abs(p - c) - (box.zw - box.xy) * 0.5 + radius;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }
            half4 main(float2 p) {
                float d = sdf(p);
                if (d > 0.0) return half4(wallpaper.eval(p).rgb * dim, 1.0);
                // 1 at the rim, 0 once you're band deep. middle stays dead clear
                float edge = clamp(1.0 + d / band, 0.0, 1.0);
                float2 g = float2(sdf(p + float2(1, 0)) - sdf(p - float2(1, 0)),
                                  sdf(p + float2(0, 1)) - sdf(p - float2(0, 1)));
                float2 n = g / max(length(g), 0.0001);
                float2 bend = n * edge * edge * strength;
                float3 glass = float3(wallpaper.eval(p + bend * 1.035).r,
                                      wallpaper.eval(p + bend).g,
                                      wallpaper.eval(p + bend * 0.965).b);
                float facing = dot(n, normalize(float2(-0.6, -0.8)));
                float highlight = pow(max(facing, 0.0), 6.0) * edge;
                float shade = max(-facing, 0.0) * edge * edge;
                float3 colour = glass * dim * (1.0 - shade * 0.16) + highlight * 0.42 + edge * edge * 0.05;
                return half4(clamp(colour, 0.0, 1.0), 1.0);
            }
        """
    }
}
