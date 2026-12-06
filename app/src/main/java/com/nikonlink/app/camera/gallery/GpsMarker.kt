package com.nikonlink.app.camera.gallery

import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence

/**
 * FR-08b：源图位置信息三态判定（纯函数，JVM 可测）。
 *
 * 三种结果不能混：
 * - 两个 GPS 标签都没有 → [GpsPresence.MISSING]（相机就没写，可以提示补写）；
 * - 有标签且能解析出坐标 → [GpsPresence.EXISTING]（不要重复写）；
 * - 有标签但解析失败 → [GpsPresence.UNREADABLE]（EXIF 异常；**不能**当成缺失去重复写）。
 */
object GpsMarker {

    fun classify(hasLatitude: Boolean, hasLongitude: Boolean, parsed: Boolean): GpsPresence = when {
        !hasLatitude && !hasLongitude -> GpsPresence.MISSING
        parsed -> GpsPresence.EXISTING
        else -> GpsPresence.UNREADABLE
    }
}
