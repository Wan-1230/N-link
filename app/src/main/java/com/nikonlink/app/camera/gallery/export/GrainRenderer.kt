package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 胶片颗粒（PRD v4.1 FR-63）。
 *
 * - 固定种子 → 同强度同尺寸两次导出逐像素一致（预览与导出一致）；
 * - 颗粒强度 0..100，按亮度加权（暗部重、亮部轻，模拟银盐）；
 * - 纯像素运算（不碰 Canvas），可 Robolectric 单测；
 * - 叠加在 LUT 之后、模板/水印之前。
 */
object GrainRenderer {

    const val MAX_STRENGTH = 100

    /** FR-63：粗度（颗粒块边长，1 = 逐像素、4 = 4×4 一块）。 */
    const val MIN_COARSENESS = 1
    const val MAX_COARSENESS = 4

    /** FR-63：亮部相对暗部的权重百分比（0 = 亮部与暗部同重，100 = 亮部完全无颗粒）。 */
    const val DEFAULT_HIGHLIGHT_SHARE = 35

    /**
     * 生成颗粒后的像素数组（不修改入参）。
     * [seed] 默认按 (w,h) 派生，保证同一张图**重新导出时颗粒不换样**。
     *
     * @param coarseness 粗度 1..4：>1 时噪声按块生成（块内同值），看起来颗粒更粗；
     *   默认 1 = 逐像素，与旧行为逐像素一致。
     * @param highlightShare 0..100：亮部权重百分比。默认 35 与旧行为（亮部 0.35 倍）
     *   逐像素一致；0 = 暗/亮同重；100 = 只在暗部加颗粒。
     */
    fun applyToPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        strength: Int,
        seed: Int = 0,
        coarseness: Int = 1,
        highlightShare: Int = DEFAULT_HIGHLIGHT_SHARE
    ): IntArray {
        val s = strength.coerceIn(0, MAX_STRENGTH)
        if (s <= 0) return pixels.copyOf()
        val rnd = Random(if (seed != 0) seed else width * 31 + height * 17 + 0x4E4C)
        val amp = s / MAX_STRENGTH.toFloat() * 36f
        val out = IntArray(pixels.size)
        val block = coarseness.coerceIn(MIN_COARSENESS, MAX_COARSENESS)
        val hiShare = highlightShare.coerceIn(0, 100) / 100f
        val hiSlope = 1f - hiShare
        // 块粗度 > 1 时：预生成每块的噪声，块内共用同一个值（颗粒更粗）
        val blockW = (width + block - 1) / block
        val blockNoise = if (block > 1) FloatArray(blockW * ((height + block - 1) / block)) {
            rnd.nextFloat() * 2f - 1f
        } else null
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val c = pixels[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                // 亮度权重：暗部 1.0、亮部 = highlightShare（默认 0.35）
                val luma = (r * 299 + g * 587 + b * 114) / 1000f / 255f
                val weight = 1f - hiSlope * luma
                val base = if (blockNoise != null) {
                    blockNoise[(y / block) * blockW + (x / block)]
                } else {
                    rnd.nextFloat() * 2f - 1f
                }
                val n = base * amp * weight
                val nr = (r + n).roundToInt().coerceIn(0, 255)
                val ng = (g + n).roundToInt().coerceIn(0, 255)
                val nb = (b + n).roundToInt().coerceIn(0, 255)
                out[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return out
    }

    fun apply(
        src: Bitmap,
        strength: Int,
        seed: Int = 0,
        coarseness: Int = 1,
        highlightShare: Int = DEFAULT_HIGHLIGHT_SHARE
    ): Bitmap {
        if (strength <= 0) return src
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = applyToPixels(px, w, h, strength, seed, coarseness, highlightShare)
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(out, 0, w, 0, 0, w, h)
        return dst
    }

    /** 两次同参数输出是否逐像素一致（单测/自检用）。 */
    fun deterministic(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i] != b[i]) return false
        return true
    }

    @Suppress("unused")
    private fun nonzero(x: Int) = abs(x) + 1
}
