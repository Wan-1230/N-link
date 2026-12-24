package com.nikonlink.app.camera.gallery.export

import kotlin.math.abs

/**
 * FR-62：判断一次「裁剪 + 直线校正」请求能否走 JPEG 无损路径，并算出给 libjpeg-turbo
 * （transupp / jpegtran 语义）的像素参数。
 *
 * 纯 JVM、无 Android 依赖 —— 因为「能不能无损」是纯几何判定，必须可单测：
 * 16 像素对齐、90° 整数倍、裁剪坐标相对**旋转后**的图像（与 `CropRenderer` 的
 * 「先旋转再裁」一致，也与 transupp 的「crop 在 transform 之后」一致）。
 *
 * 任何一条不满足就返回 null → 调用方走 `CropRenderer` 重编码路径（不是失败，是降级）。
 */
object LosslessCropPlan {

    /** 无损变换参数。`x/y/w/h` 相对**变换后**的图像像素坐标，全部 16 对齐。 */
    data class Plan(val x: Int, val y: Int, val w: Int, val h: Int, val rotate: Int)

    /** 归一化角度到最接近的 90° 整数倍；不是 90° 整数倍返回 null。 */
    fun rightAngle(degrees: Float): Int? {
        val d = ((degrees % 360f) + 360f) % 360f
        return when {
            d < 1e-3f || abs(d - 360f) < 1e-3f -> 0
            abs(d - 90f) < 1e-3f -> 90
            abs(d - 180f) < 1e-3f -> 180
            abs(d - 270f) < 1e-3f -> 270
            else -> null
        }
    }

    /**
     * @param rect 归一化裁剪矩形（null = 整幅）
     * @param degrees 直线校正角度（顺时针为正，与 `CropRenderer` / Matrix 一致）
     * @param srcW/srcH 源图尺寸
     * @return 可无损时的像素参数；否则 null（需要重编码）
     */
    fun plan(rect: CropMath.Rect?, degrees: Float, srcW: Int, srcH: Int): Plan? {
        if (srcW <= 0 || srcH <= 0) return null
        val rotate = rightAngle(degrees) ?: return null
        // 旋转 90/270 先交换宽高 —— 裁剪矩形是相对变换后的图像量的
        val rotatedW = if (rotate == 90 || rotate == 270) srcH else srcW
        val rotatedH = if (rotate == 90 || rotate == 270) srcW else srcH
        val px = CropMath.toPixels(rect ?: CropMath.FULL, rotatedW, rotatedH)
        // transupp 要求裁剪块落在 iMCU（4:2:0 典型 16px）边界上；对齐就保证无损
        if (px[0] % 16 != 0 || px[1] % 16 != 0 || px[2] % 16 != 0 || px[3] % 16 != 0) return null
        if (px[2] <= 0 || px[3] <= 0) return null
        return Plan(px[0], px[1], px[2], px[3], rotate)
    }
}
