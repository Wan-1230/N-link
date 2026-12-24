package com.nikonlink.app.camera.gallery.export

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 裁剪 / 直线校正的纯几何（PRD v4.1 FR-62）。
 *
 * 只做归一化矩形与角度运算，不碰 Bitmap，可 JVM 单测。
 * 坐标统一用**归一化 0..1**（相对源图），与 UI 拖拽、导出裁剪同一口径。
 */
object CropMath {

    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val isValid: Boolean get() = width > 1e-4f && height > 1e-4f
    }

    enum class Aspect(val ratio: Float?, val label: String) {
        FREE(null, "自由"),
        R4_3(4f / 3f, "4:3"),
        R3_2(3f / 2f, "3:2"),
        R1_1(1f, "1:1"),
        R16_9(16f / 9f, "16:9")
    }

    val FULL = Rect(0f, 0f, 1f, 1f)

    /**
     * 把任意输入夹到 [0,1] 并保证 left<right / top<bottom；退化时回退整幅。
     * 同时支持「反向拖拽」（left>right）：先排序再判退化，否则正常的反向输入会被误判成退化。
     */
    fun sanitize(r: Rect): Rect {
        val a = r.left.coerceIn(0f, 1f)
        val b = r.right.coerceIn(0f, 1f)
        val c = r.top.coerceIn(0f, 1f)
        val d = r.bottom.coerceIn(0f, 1f)
        val l = min(a, b)
        val rr = max(a, b)
        val t = min(c, d)
        val bb = max(c, d)
        if (rr - l <= 1e-4f || bb - t <= 1e-4f) return FULL
        return Rect(l, t, rr, bb)
    }

    /**
     * 按目标宽高比（像素层面）修正矩形：保持中心，把短边撑到比例。
     * [srcW]/[srcH] 是源图像素尺寸——比例是像素比例，不是归一化比例。
     */
    fun applyAspect(r: Rect, aspect: Aspect, srcW: Int, srcH: Int): Rect {
        val ratio = aspect.ratio ?: return sanitize(r)
        if (srcW <= 0 || srcH <= 0) return sanitize(r)
        val base = sanitize(r)
        val cx = (base.left + base.right) / 2f
        val cy = (base.top + base.bottom) / 2f
        // 归一化宽高对应的实际像素
        var pw = base.width * srcW
        var ph = base.height * srcH
        if (pw / ph > ratio) {
            ph = pw / ratio
        } else {
            pw = ph * ratio
        }
        // 超出画布时按画布反解
        if (pw > srcW) {
            pw = srcW.toFloat()
            ph = pw / ratio
        }
        if (ph > srcH) {
            ph = srcH.toFloat()
            pw = ph * ratio
        }
        val nw = pw / srcW
        val nh = ph / srcH
        var l = cx - nw / 2f
        var t = cy - nh / 2f
        l = l.coerceIn(0f, (1f - nw).coerceAtLeast(0f))
        t = t.coerceIn(0f, (1f - nh).coerceAtLeast(0f))
        return sanitize(Rect(l, t, l + nw, t + nh))
    }

    /** 归一化矩形 → 像素整数矩形（右/下取整并夹到图内，保证不越界）。 */
    fun toPixels(r: Rect, srcW: Int, srcH: Int): IntArray {
        val s = sanitize(r)
        val x = (s.left * srcW).roundToInt().coerceIn(0, max(0, srcW - 1))
        val y = (s.top * srcH).roundToInt().coerceIn(0, max(0, srcH - 1))
        val w = (s.width * srcW).roundToInt().coerceIn(1, srcW - x)
        val h = (s.height * srcH).roundToInt().coerceIn(1, srcH - y)
        return intArrayOf(x, y, w, h)
    }

    /**
     * 直线校正后的最大内接矩形（归一化）。
     *
     * 旋转 θ（度数）后，为了不出现空白角，需要按 |cos|/|sin| 收缩：
     * `scale = 1 / (|cosθ| + |sinθ| * srcH/srcW)`（对宽），高同理取两者较小。
     */
    fun maxInnerRectForStraighten(degrees: Float, srcW: Int, srcH: Int): Rect {
        val d = ((degrees % 360f) + 360f) % 360f
        val t = min(d, 360f - d) * (Math.PI.toFloat() / 180f)
        if (t < 1e-4f || srcW <= 0 || srcH <= 0) return FULL
        val c = kotlin.math.abs(kotlin.math.cos(t))
        val s = kotlin.math.abs(kotlin.math.sin(t))
        val wRatio = c - s * (srcH.toFloat() / srcW)
        val hRatio = c - s * (srcW.toFloat() / srcH)
        val scale = min(wRatio, hRatio).coerceIn(0.05f, 1f)
        val nw = scale
        val nh = scale
        val l = (1f - nw) / 2f
        val t2 = (1f - nh) / 2f
        return Rect(l, t2, l + nw, t2 + nh)
    }

    /**
     * 需要无损（DCT 域）还是必须重编码。
     *
     * 90° 整数倍 + 整块对齐（8/16 像素）可走 jpegtran 语义；任意角度必须重编码。
     * 本实现（无 NDK）一律走重编码，此判定用于 UI 文案与未来的无损路径开关。
     */
    fun requiresReencode(degrees: Float, rect: Rect, srcW: Int, srcH: Int): Boolean {
        val d = ((degrees % 360f) + 360f) % 360f
        val rightAngle = d < 1e-3f || kotlin.math.abs(d - 90f) < 1e-3f ||
            kotlin.math.abs(d - 180f) < 1e-3f || kotlin.math.abs(d - 270f) < 1e-3f
        if (!rightAngle) return true
        val px = toPixels(rect, srcW, srcH)
        return px[0] % 16 != 0 || px[1] % 16 != 0 || px[2] % 16 != 0 || px[3] % 16 != 0
    }

    fun describe(rect: Rect, degrees: Float): String {
        val pct = (rect.width * rect.height * 100f).roundToInt()
        val deg = if (degrees == 0f) "" else " · 校正 ${degrees.roundToInt()}°"
        return "保留 $pct% 画面$deg"
    }
}
