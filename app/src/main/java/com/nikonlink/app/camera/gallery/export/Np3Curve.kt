package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap

/**
 * NP3 色调曲线的像素级应用（PRD v4.1 FR-64a）。
 *
 * NP3 里唯一被验证可用的是 256 点单调曲线（见 [Np3.parseCurveBlock]）。
 * 它等价于一条 8→8bit 查找表，**只映射亮度**（保留色相/饱和度），
 * 与相机「优化校准」只改影调不改色彩矩阵的行为一致。
 *
 * 纯像素运算，可 Robolectric 单测；强度沿用 LUT 的口径（0 = 旁路，1 = 全量）。
 */
object Np3Curve {

    /** 单像素亮度查找（BT.601 权重，与 GrainRenderer / PseudoColorLut 同一口径）。 */
    fun applyToPixels(pixels: IntArray, curve: IntArray, strength: Float = 1f): IntArray {
        if (curve.size != 256) return pixels.copyOf()
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0f) return pixels.copyOf()
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val luma = (r * 299 + g * 587 + b * 114) / 1000
            val mapped = curve[luma.coerceIn(0, 255)]
            val target = if (s >= 1f) mapped else (luma + (mapped - luma) * s).toInt()
            // 按亮度比缩放 RGB（保持色相），亮度相等时不动
            val nr: Int
            val ng: Int
            val nb: Int
            if (luma <= 0) {
                nr = target; ng = target; nb = target
            } else {
                val k = target.toFloat() / luma
                nr = (r * k).toInt().coerceIn(0, 255)
                ng = (g * k).toInt().coerceIn(0, 255)
                nb = (b * k).toInt().coerceIn(0, 255)
            }
            out[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
        }
        return out
    }

    fun apply(src: Bitmap, curve: IntArray, strength: Float = 1f): Bitmap {
        if (curve.size != 256 || strength <= 0f) return src
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = applyToPixels(px, curve, strength)
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(out, 0, w, 0, 0, w, h)
        return dst
    }

    /** 曲线是否「接近恒等」（用于 UI 提示"该预设不改影调"）。 */
    fun isIdentity(curve: IntArray): Boolean {
        if (curve.size != 256) return true
        for (i in 0 until 256) if (kotlin.math.abs(curve[i] - i) > 2) return false
        return true
    }
}
