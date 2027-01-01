package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.min

/**
 * 内置滤镜规范 2.21 内置滤镜的像素渲染链，逐式移植自样本解析 `C0854Ql0.d()/e()/g()` 的
 * `C4266vf0`（Np3PhotoFilterParameters）分支：HSL 空间八段色彩混合器 + 饱和度 +
 * 影调曲线（有独立曲线时走亮度曲线，否则由对比度/高光/阴影/白/黑合成）+ 强度线性混合。
 *
 * 纯像素运算，与 [Np3Curve] 同一用法：数组入口可 JVM 单测，Bitmap 入口供出片调用。
 */
object CuratedFilterRenderer {

    /** 8 个色相段中心（度），对应样本解析 `AbstractC0335Gl0.d`。 */
    private val HUE_BOUNDS = floatArrayOf(0f, 30f, 60f, 120f, 180f, 240f, 280f, 320f)

    private class Compiled(
        val strength: Float,
        val saturation: Float,
        val hue: IntArray,
        val chroma: IntArray,
        val brightness: IntArray,
        /** 有独立曲线时作用在 HSL 亮度上（样本解析 `C4266vf0.p`）。 */
        val toneCurveOnLightness: FloatArray?,
        /** 无独立曲线时由六个整数合成的 257 点影调曲线（样本解析 `C2701k1`）。 */
        val toneControls: FloatArray?
    )

    /**
     * 应用内置滤镜。强度 0 返回原样副本；1..100 与样本解析 `AbstractC0335Gl0.c` 相同口径
     * （夹到 2..100 并取偶数档）。[preserveAlpha] 对应样本解析 `bitmap.hasAlpha()`：
     * 为 true 时保留源 alpha 并跳过全透明像素，为 false 时输出强制不透明。
     */
    fun applyToPixels(
        pixels: IntArray,
        filter: CuratedFilter,
        strengthPercent: Int = 100,
        preserveAlpha: Boolean = true
    ): IntArray {
        if (strengthPercent <= 0) return pixels.copyOf()
        val compiled = compile(filter, strengthPercent)
        val out = IntArray(pixels.size)
        for (i in pixels.indices) out[i] = renderPixel(pixels[i], compiled, preserveAlpha)
        return out
    }

    fun apply(src: Bitmap, filter: CuratedFilter, strengthPercent: Int = 100): Bitmap {
        if (strengthPercent <= 0) return src
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = applyToPixels(px, filter, strengthPercent, src.hasAlpha())
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(out, 0, w, 0, 0, w, h)
        return dst
    }

    private fun compile(filter: CuratedFilter, strengthPercent: Int): Compiled {
        val even = (((strengthPercent.coerceIn(2, 100) + 1) / 2) * 2).coerceAtMost(100)
        val curve = filter.toneCurve
        val onLightness: FloatArray?
        val controls: FloatArray?
        if (curve != null) {
            onLightness = FloatArray(257) { curve[it] / 32767f }
            controls = null
        } else {
            onLightness = null
            controls = buildToneControls(
                filter.contrast, filter.highlights, filter.shadows, filter.whites, filter.blacks
            )
        }
        return Compiled(
            strength = even / 100f,
            saturation = filter.saturation / 100f,
            hue = filter.hue,
            chroma = filter.chroma,
            brightness = filter.brightness,
            toneCurveOnLightness = onLightness,
            toneControls = controls
        )
    }

    /** 样本解析 `C0854Ql0.d()` 中 C4266vf0 分支里 `iArr3` 曲线合成公式。 */
    private fun buildToneControls(
        contrast: Int, highlights: Int, shadows: Int, whites: Int, blacks: Int
    ): FloatArray {
        val c = contrast / 100f
        val sh = shadows / 100f
        val hi = highlights / 100f
        val bl = blacks / 100f
        val wh = whites / 100f
        return FloatArray(257) { i ->
            val x = i / 256f
            val t = (x * 2f) - 1f
            val t2 = t * t
            val p1 = ((1f - (t2 * t2)) * (x - 0.5f) * c * 0.25f) + x
            val q1 = 1f - p1
            val nHi = -hi
            val p1c = 1f - q1
            val p2 = (((((if (sh >= 0f) 0.16f else p1 * 0.25f) * sh) * q1) * q1) + p1) -
                (((nHi * (if (nHi < 0f) q1 * 0.25f else 0.16f)) * p1c) * p1c)
            val q2 = 1f - p2
            val nWh = -wh
            val p2c = 1f - q2
            clamp(
                ((((((if (bl >= 0f) 0.28f else p2 * 0.95f) * bl) * q2) * q2) * q2) + p2) -
                    ((((nWh * (if (nWh >= 0f) 0.28f else q2 * 0.95f)) * p2c) * p2c) * p2c),
                0f, 1f
            )
        }
    }

    private fun renderPixel(argb: Int, c: Compiled, preserveAlpha: Boolean): Int {
        val alpha = if (preserveAlpha) (argb ushr 24) and 0xFF else 255
        if (alpha == 0) return argb
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val delta = max - minC
        var l = (minC + max) / 2f
        val srcRange = 1f - abs((l * 2f) - 1f)
        val srcChroma = delta / maxOf(srcRange, 1.0E-4f)
        var hue = if (delta == 0f) {
            0f
        } else {
            val raw = when (max) {
                r -> (g - b) / delta
                g -> ((b - r) / delta) + 2f
                else -> ((r - g) / delta) + 4f
            }
            wrapHue(raw * 60f)
        }
        val bandBase = smoothstep(0.015686275f, 0.1254902f, delta)

        val band = when {
            hue < 30f -> 0
            hue < 60f -> 1
            hue < 120f -> 2
            hue < 180f -> 3
            hue < 240f -> 4
            hue < 280f -> 5
            hue < 320f -> 6
            else -> 7
        }
        val next = if (band != 7) band + 1 else 0
        val center = HUE_BOUNDS[band]
        val edge = if (next != 0) HUE_BOUNDS[next] else 360f
        val w = clamp((hue - center) / (edge - center), 0f, 1f)
        val iw = 1f - w
        val hueShift = ((c.hue[next] * w + c.hue[band] * iw) / 100f) * 30f
        val chromaAdj = c.chroma[next] * w + c.chroma[band] * iw
        val brightAdj = c.brightness[next] * w + c.brightness[band] * iw
        hue = wrapHue(hueShift * bandBase + hue)
        var sat = ((chromaAdj / 100f) * bandBase + 1f) * srcChroma
        val sAdjust = c.saturation
        if (sAdjust != 0f) {
            val eff = if (sAdjust > 0f) sAdjust * bandBase else sAdjust
            sat = (eff + 1f) * sat
        }
        l += (1f - l) * 4f * l * (brightAdj / 100f) * 0.2f * smoothstep(0.015686275f, 0.2509804f, delta)
        c.toneCurveOnLightness?.let { l = curveLookup(l, it) }

        val lightness = clamp(l, 0f, 1f)
        val maxChroma = 1f - abs((lightness * 2f) - 1f)
        // 样本解析 C0491Jl0.n 对 NP3 滤镜恒为 true：色度上限同时受源色度余量与目标亮度的约束。
        val minRange = min(srcRange, maxChroma)
        if (sat > srcChroma) {
            sat /= (((srcChroma + 2f) * (sat - srcChroma)) / 3f) + 1f
        }
        var outChroma = minRange * sat
        outChroma = clamp(outChroma, 0f, maxChroma)

        val h6 = hue / 60f
        val sector = h6.toInt()
        var t = h6 - sector
        if ((sector and 1) != 0) t = 1f - t
        val x = outChroma * t
        var rr: Float
        var gg: Float
        var bb: Float
        when (sector) {
            0 -> { rr = outChroma; gg = x; bb = 0f }
            1 -> { rr = x; gg = outChroma; bb = 0f }
            2 -> { rr = 0f; gg = outChroma; bb = x }
            3 -> { rr = 0f; gg = x; bb = outChroma }
            4 -> { rr = x; gg = 0f; bb = outChroma }
            else -> { rr = outChroma; gg = 0f; bb = x }
        }
        val add = lightness - (outChroma / 2f)
        rr += add
        gg += add
        bb += add
        c.toneControls?.let { curve ->
            rr = curveLookup(rr, curve)
            gg = curveLookup(gg, curve)
            bb = curveLookup(bb, curve)
        }

        val origR = (argb ushr 16) and 0xFF
        val origG = (argb ushr 8) and 0xFF
        val origB = argb and 0xFF
        val nr = blend(origR, rr, c.strength)
        val ng = blend(origG, gg, c.strength)
        val nb = blend(origB, bb, c.strength)
        return (alpha shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    /** 样本解析 `C0854Ql0.g()`：`round(clamp((target*255 - src) * strength + src, 0, 255))`。 */
    private fun blend(orig: Int, target: Float, strength: Float): Int {
        val v = ((target * 255f) - orig) * strength + orig
        return java.lang.Math.round(v).coerceIn(0, 255)
    }

    /** 样本解析 `AbstractC0335Gl0.b()`：0..1 域 257 点曲线的线性插值查表。 */
    private fun curveLookup(f: Float, curve: FloatArray): Float {
        val scaled = clamp(f, 0f, 1f) * 256f
        val i = clamp(scaled.toInt(), 0, 256)
        val next = min(i + 1, 256)
        val frac = scaled - i
        val v0 = curve[i]
        val v1 = curve[next]
        return clamp((v1 - v0) * frac + v0, 0f, 1f)
    }

    /** 样本解析 `C0854Ql0.l()`：smoothstep(edge0, edge1, x)。 */
    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = clamp((x - edge0) / (edge1 - edge0), 0f, 1f)
        return (3f - t * 2f) * t * t
    }

    /** 样本解析 `C0854Ql0.h()`：色相环绕到 [0, 360)。 */
    private fun wrapHue(f: Float): Float = when {
        f < 0f -> f + 360f
        f >= 360f -> f - 360f
        else -> f
    }

    private fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v

    private fun clamp(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v
}
