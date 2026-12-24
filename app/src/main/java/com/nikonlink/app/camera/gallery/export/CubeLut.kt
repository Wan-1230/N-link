package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * `.cube` 3D LUT 的最小解析与 CPU 应用（PRD v4.0 FR-51 / v4.1 FR-60）。
 *
 * 边界：
 * - 只支持 `LUT_3D_SIZE`（常见 17/33/65）与默认 `DOMAIN_MIN 0 0 0` / `DOMAIN_MAX 1 1 1`；
 *   1D LUT、非默认 domain 一律返回 null —— 宁可拒绝，也不悄悄算错颜色。
 * - 只做 CPU 三线性插值：预览档长边 ≤2048，4M 像素约 0.5–2s，已在 IO 线程调用；
 *   不引第三方图像库，不碰 GPU（避免与监看渲染链抢资源）。
 * - 不写文件、不改 EXIF；调用方拿到新 Bitmap 后自行回收源图。
 * - v4.1 FR-60 新增**强度**（0..1）：`out = lerp(src, lut(src), strength)`，
 *   与导出/预览同一口径；`strength <= 0` 直接返回源（旁路等价）。
 */
class CubeLut private constructor(
    val size: Int,
    private val data: FloatArray
) {

    /** 0..1 的强度线性插值；`out = src + (lut(src) - src) * strength`。 */
    fun applyPixels(pixels: IntArray, strength: Float = 1f): IntArray {
        val out = IntArray(pixels.size)
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0f) {
            System.arraycopy(pixels, 0, out, 0, pixels.size)
            return out
        }
        val n = size - 1
        val nf = n.toFloat()
        val d = data
        val grid = size
        val invS = 1f - s

        for (i in pixels.indices) {
            val c = pixels[i]
            val rf = ((c ushr 16) and 0xFF) / 255f * nf
            val gf = ((c ushr 8) and 0xFF) / 255f * nf
            val bf = (c and 0xFF) / 255f * nf

            val r0 = floor(rf).toInt().coerceIn(0, n)
            val g0 = floor(gf).toInt().coerceIn(0, n)
            val b0 = floor(bf).toInt().coerceIn(0, n)
            val r1 = min(r0 + 1, n)
            val g1 = min(g0 + 1, n)
            val b1 = min(b0 + 1, n)
            val fr = rf - r0
            val fg = gf - g0
            val fb = bf - b0

            val w000 = (1 - fr) * (1 - fg) * (1 - fb)
            val w100 = fr * (1 - fg) * (1 - fb)
            val w010 = (1 - fr) * fg * (1 - fb)
            val w110 = fr * fg * (1 - fb)
            val w001 = (1 - fr) * (1 - fg) * fb
            val w101 = fr * (1 - fg) * fb
            val w011 = (1 - fr) * fg * fb
            val w111 = fr * fg * fb

            val i000 = ((b0 * grid + g0) * grid + r0) * 3
            val i100 = ((b0 * grid + g0) * grid + r1) * 3
            val i010 = ((b0 * grid + g1) * grid + r0) * 3
            val i110 = ((b0 * grid + g1) * grid + r1) * 3
            val i001 = ((b1 * grid + g0) * grid + r0) * 3
            val i101 = ((b1 * grid + g0) * grid + r1) * 3
            val i011 = ((b1 * grid + g1) * grid + r0) * 3
            val i111 = ((b1 * grid + g1) * grid + r1) * 3

            val ri = d[i000] * w000 + d[i100] * w100 + d[i010] * w010 + d[i110] * w110 +
                d[i001] * w001 + d[i101] * w101 + d[i011] * w011 + d[i111] * w111
            val gi = d[i000 + 1] * w000 + d[i100 + 1] * w100 + d[i010 + 1] * w010 + d[i110 + 1] * w110 +
                d[i001 + 1] * w001 + d[i101 + 1] * w101 + d[i011 + 1] * w011 + d[i111 + 1] * w111
            val bi = d[i000 + 2] * w000 + d[i100 + 2] * w100 + d[i010 + 2] * w010 + d[i110 + 2] * w110 +
                d[i001 + 2] * w001 + d[i101 + 2] * w101 + d[i011 + 2] * w011 + d[i111 + 2] * w111

            val rr = lerpChannel((c ushr 16) and 0xFF, ri, s, invS)
            val gg = lerpChannel((c ushr 8) and 0xFF, gi, s, invS)
            val bb = lerpChannel(c and 0xFF, bi, s, invS)
            out[i] = (c and 0xFF000000.toInt()) or (rr shl 16) or (gg shl 8) or bb
        }
        return out
    }

    private fun lerpChannel(src: Int, lutValue: Float, s: Float, invS: Float): Int {
        val lut = (lutValue.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val v = if (s >= 1f) lut else (src * invS + lut * s + 0.5f).toInt()
        return v.coerceIn(0, 255)
    }

    /**
     * 单点查询：给定 0..255 的 rgb，返回打包的 0x00RRGGBB。
     *
     * 用途是给**实时监看**烘焙查找表（`LvLutPreview.bake`）：监看每帧都要处理
     * 271k 像素，逐像素跑三线性太贵，改成「用本函数烘 4096 项表 → 每帧只查表」。
     * 与 [applyPixels] 同一套三线性与索引顺序，所以烘出来的表与逐像素结果一致
     * （仅在 4 位量化步内不同，见 `LvLutPreviewTest` 的容差断言）。
     */
    fun mapRgb(r: Int, g: Int, b: Int): Int {
        val n = size - 1
        val nf = n.toFloat()
        val d = data
        val grid = size

        val rf = (r and 0xFF) / 255f * nf
        val gf = (g and 0xFF) / 255f * nf
        val bf = (b and 0xFF) / 255f * nf

        val r0 = floor(rf).toInt().coerceIn(0, n)
        val g0 = floor(gf).toInt().coerceIn(0, n)
        val b0 = floor(bf).toInt().coerceIn(0, n)
        val r1 = min(r0 + 1, n)
        val g1 = min(g0 + 1, n)
        val b1 = min(b0 + 1, n)
        val fr = rf - r0
        val fg = gf - g0
        val fb = bf - b0

        val w000 = (1 - fr) * (1 - fg) * (1 - fb)
        val w100 = fr * (1 - fg) * (1 - fb)
        val w010 = (1 - fr) * fg * (1 - fb)
        val w110 = fr * fg * (1 - fb)
        val w001 = (1 - fr) * (1 - fg) * fb
        val w101 = fr * (1 - fg) * fb
        val w011 = (1 - fr) * fg * fb
        val w111 = fr * fg * fb

        val i000 = ((b0 * grid + g0) * grid + r0) * 3
        val i100 = ((b0 * grid + g0) * grid + r1) * 3
        val i010 = ((b0 * grid + g1) * grid + r0) * 3
        val i110 = ((b0 * grid + g1) * grid + r1) * 3
        val i001 = ((b1 * grid + g0) * grid + r0) * 3
        val i101 = ((b1 * grid + g0) * grid + r1) * 3
        val i011 = ((b1 * grid + g1) * grid + r0) * 3
        val i111 = ((b1 * grid + g1) * grid + r1) * 3

        val ri = d[i000] * w000 + d[i100] * w100 + d[i010] * w010 + d[i110] * w110 +
            d[i001] * w001 + d[i101] * w101 + d[i011] * w011 + d[i111] * w111
        val gi = d[i000 + 1] * w000 + d[i100 + 1] * w100 + d[i010 + 1] * w010 + d[i110 + 1] * w110 +
            d[i001 + 1] * w001 + d[i101 + 1] * w101 + d[i011 + 1] * w011 + d[i111 + 1] * w111
        val bi = d[i000 + 2] * w000 + d[i100 + 2] * w100 + d[i010 + 2] * w010 + d[i110 + 2] * w110 +
            d[i001 + 2] * w001 + d[i101 + 2] * w101 + d[i011 + 2] * w011 + d[i111 + 2] * w111

        val rr = (ri.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gg = (gi.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bb = (bi.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (rr shl 16) or (gg shl 8) or bb
    }

    /**
     * 三线性插值 + 强度。索引顺序按 .cube 规范：R 变化最快（r + g·N + b·N²）。
     * 逐像素批量取放，避免 getPixel/setPixel 的 JNI 往返。
     */
    fun apply(src: Bitmap, strength: Float = 1f): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        if (strength <= 0f) return src

        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = applyPixels(pixels, strength)

        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        dst.setPixels(out, 0, w, 0, 0, w, h)
        return dst
    }

    companion object {
        private val SPACE = Regex("""\s+""")
        private const val EPS = 1e-6f

        /** 解析失败返回 null；调用方应回退到「不加 LUT」而不是让整次导出失败。 */
        fun parse(text: String): CubeLut? {
            var size = 0
            val values = ArrayList<Float>(64 * 64 * 64 * 3)

            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val upper = line.uppercase(Locale.US)
                when {
                    upper.startsWith("TITLE") -> continue
                    upper.startsWith("LUT_3D_SIZE") -> {
                        size = line.split(SPACE).lastOrNull()?.toIntOrNull() ?: return null
                        if (size !in 2..128) return null
                    }
                    upper.startsWith("DOMAIN_MIN") || upper.startsWith("DOMAIN_MAX") -> {
                        val expected = if (upper.startsWith("DOMAIN_MIN")) 0f else 1f
                        val parts = line.split(SPACE).drop(1).mapNotNull { it.toFloatOrNull() }
                        if (parts.size != 3 || parts.any { abs(it - expected) > EPS }) return null
                    }
                    upper.startsWith("LUT_1D_SIZE") -> return null
                    else -> {
                        val parts = line.split(SPACE)
                        if (parts.size < 3) continue
                        repeat(3) { i ->
                            values.add(parts[i].toFloatOrNull() ?: return null)
                        }
                    }
                }
            }

            if (size < 2) return null
            if (values.size != size * size * size * 3) return null
            return CubeLut(size, values.toFloatArray())
        }
    }
}
