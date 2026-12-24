package com.nikonlink.app.camera.gallery.export

import java.io.File

/**
 * FR-62：JPEG 无损（DCT 系数域）裁剪 / 90° 转置的 JNI 封装。
 *
 * 背后是 libjpeg-turbo 3.2.2（`app/src/main/cpp/`）+ `transupp` 的 jpegtran 语义：
 * 不解码、不重编码，只在 DCT 系数上扔掉/移动块 → 量化表、Huffman 表、EXIF、ICC、XMP 原样保留。
 *
 * 三个使用约束（调用方 [LosslessCropPlan] 已兜住前两条）：
 * 1. 裁剪矩形必须 16 像素对齐（4:2:0 的 iMCU 边界）；
 * 2. 角度只能是 0/90/180/270；
 * 3. 裁剪坐标相对**变换后**的图像（与 `CropRenderer` 的「先旋转再裁」一致，也与 transupp 一致）。
 *
 * 原生库只在 Android 上加载成功；JVM 单测里 [available] 为 false，自动走重编码回退路径。
 */
object LosslessCrop {

    /** 原生的失败码只用于日志分区，不暴露给业务（业务只看 true/false） */
    const val OK = 0

    private val loaded: Boolean = runCatching { System.loadLibrary("nlink_jpeg") }.isSuccess

    /** 原生库是否可用（模拟器/真机为 true；JVM 单测环境为 false） */
    val available: Boolean get() = loaded

    /**
     * 对 `src` 做无损裁剪（+可选转置）写到 `dst`。
     * @param x/y/w/h 相对**变换后**图像的像素矩形，须 16 像素对齐
     * @param rotate 0 / 90 / 180 / 270
     * @return true = 成功且 dst 完整；false = 不可用或失败（调用方回退重编码路径）
     */
    fun crop(src: File, dst: File, x: Int, y: Int, w: Int, h: Int, rotate: Int): Boolean {
        if (!loaded) return false
        if (x < 0 || y < 0 || w <= 0 || h <= 0) return false
        if (rotate != 0 && rotate != 90 && rotate != 180 && rotate != 270) return false
        return runCatching {
            nativeCrop(src.absolutePath, dst.absolutePath, x, y, w, h, rotate) == OK
        }.getOrDefault(false)
    }

    private external fun nativeCrop(
        srcPath: String, dstPath: String, x: Int, y: Int, w: Int, h: Int, rotate: Int
    ): Int
}
