package com.nikonlink.app.camera.gallery.export

/**
 * EXIF 槽位文本规范化（PRD v4.1 FR-61 的纯逻辑部分）。
 *
 * 抽成独立对象的原因和 `LvFrameDecodeOptions` 一样：`ExportFrame` 引用了
 * `android.graphics.*`，在 Robolectric 之外加载不了；而「EXIF 日期怎么变成
 * 一行能画在模板上的字」是个纯字符串问题，必须能单测 ——
 * 相机的日期形态并不统一（`2026:12:25 14:03:11` / `2026-12-25T14:03:11` / 只有日期），
 * 每种形态画错都是用户能直接看到的错。
 *
 * 纯 JVM，无 Android 依赖。
 */
object ExifText {

    /**
     * EXIF 日期 → `yyyy-MM-dd`。
     *
     * EXIF 规范的标准形态是 `"2026:12:25 14:03:11"`（**日期用冒号**、时间用空格）。
     * 直接原样画出来会被误读成时间码；只取日期段并把冒号换成短横。
     *
     * 三种退化路径：
     * 1. 含 `T`（ISO 8601）→ 取 `T` 前半段；
     * 2. 含空格 → 取空格前半段；
     * 3. 都不含 → 取前 10 字符。
     *
     * 拿不到有效日期返回 `null`（模板不画这一行，而不是画一个空占位）。
     */
    fun date(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (s.equals("null", ignoreCase = true)) return null
        val head = when {
            s.contains('T') -> s.substringBefore('T')
            s.contains(' ') -> s.substringBefore(' ')
            else -> s
        }.trim()
        if (head.isEmpty()) return null
        val normalized = head.replace(':', '-')
        // 至少要有 yyyy-MM-dd 的长度才算可用；短于 8 位多半是脏数据，不画
        if (normalized.length < 8) return null
        return normalized.take(10)
    }

    /** EXIF 数值清理：空串与字面量 "null" 都视为「没有」。 */
    fun clean(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        return s.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    /**
     * 页脚行拼装（日期 / 胶片编号）。
     *
     * 两者都没有时返回**空串**而不是 `null`：调用方用 `isBlank()` 一个判断就够，
     * 不用同时处理 null 与空串两种"没有"。
     */
    fun footLine(date: String?, filmNo: String?): String =
        listOfNotNull(clean(date), clean(filmNo)).joinToString("  ")
}
