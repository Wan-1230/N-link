package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import android.graphics.Matrix

/**
 * 裁剪 + 直线校正渲染（PRD v4.1 FR-62）。
 *
 * - 无 NDK：全部走 `Bitmap` + `Matrix` 重编码（质量参数在调用方）；
 *   [CropMath.requiresReencode] 只用于 UI 提示「无损 / 需重编码」。
 * - 顺序固定：先校正（旋转）→ 再按校正后的内接矩形裁剪。
 *   反过来先裁再转会切掉画面内容并露黑边。
 */
object CropRenderer {

    data class Result(val bitmap: Bitmap, val reencoded: Boolean)

    fun apply(src: Bitmap, rect: CropMath.Rect, degrees: Float): Result {
        val reencode = CropMath.requiresReencode(degrees, rect, src.width, src.height)
        var current = src
        val d = ((degrees % 360f) + 360f) % 360f

        if (d > 1e-3f) {
            val m = Matrix().apply { postRotate(d) }
            val rotated = runCatching {
                Bitmap.createBitmap(current, 0, 0, current.width, current.height, m, true)
            }.getOrNull()
            if (rotated != null && rotated !== current) {
                if (current !== src) current.recycle()
                current = rotated
            }
        }

        val px = CropMath.toPixels(rect, current.width, current.height)
        if (px[0] == 0 && px[1] == 0 && px[2] == current.width && px[3] == current.height) {
            return Result(current, reencode)
        }
        val cropped = runCatching {
            Bitmap.createBitmap(current, px[0], px[1], px[2], px[3])
        }.getOrNull() ?: return Result(current, reencode)
        if (cropped !== current) {
            if (current !== src) current.recycle()
        }
        return Result(cropped, reencode)
    }
}
