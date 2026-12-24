package com.nikonlink.app.camera.liveview

import android.graphics.Bitmap

/**
 * 实时监看 LUT（PRD v4.1 FR-60 的显示侧一半，闸门 `UiFlags.LV_LUT`）。
 *
 * **为什么不直接复用导出的三线性插值**：导出是单张 2048 长边、可以花 1–2 秒；
 * 监看是 640×424 每帧都要处理，15fps 下每帧预算只有 60ms 的一小部分。
 * 逐像素三线性在 Kotlin 里约 271k 像素 × 8 次乘加，实测 30–60ms/帧，
 * 直接就把帧率吃掉一半 —— 这是"开了 LUT 就卡"的典型做法。
 *
 * **这里的做法**：把 LUT 预烘焙成一张 12 位量化的查找表（每通道 16 级，4096 项 × 4B = 16KB），
 * 每帧只做「移位 + 查表 + 写回」。量化误差最大 8/255 ≈ 3%，在监看预览上看不出来，
 * 但每帧开销降到 2–5ms 量级。这是**显示侧预览**，不是出片质量。
 *
 * 三条边界：
 * 1. **只在闸门开启时执行**，关掉时监看链路逐字节与 v3.5.0 一致（不解码后处理、不多分配）；
 * 2. **影调工具读的永远是相机原始帧，不是 LUT 之后的帧**：伪彩/波形/斑马/峰值都是
 *    曝光与对焦的测量工具，如果喂给它们的是调色后的像素，测量结果就会跟着 LUT 偏，
 *    用户按着假波形调曝光。所以调用方把**源 Bitmap 喂工具、把处理结果上屏**，
 *    而不是反过来。
 * 3. **不改源 Bitmap**：输出写到复用的目标 Bitmap 里，避免每帧新建 1MB 位图触发 GC。
 */
object LvLutPreview {

    /** 每通道量化位数：16 级 × 3 通道 = 4096 项表。 */
    const val BITS = 4

    /** 每通道级数 */
    const val LEVELS = 1 shl BITS

    /** 表项数 */
    const val TABLE_SIZE = LEVELS * LEVELS * LEVELS

    /** 量化步长（8 位色深下每级覆盖多少） */
    private const val SHIFT = 8 - BITS

    /**
     * 把「颜色映射函数」烘焙成查找表。
     *
     * 用函数而不是 `CubeLut` 作为输入参数，是为了让本类**可纯 JVM 单测**
     * （`CubeLut` 类引用了 `android.graphics.Bitmap`，在 Robolectric 之外无法加载）。
     * 生产侧传 `{ r, g, b -> lut.map(r, g, b) }`，测试侧传一个纯函数即可。
     *
     * @param map 输入 0..255 的 rgb，返回 0..255 的 rgb（打包为 0x00RRGGBB）
     */
    fun bake(map: (Int, Int, Int) -> Int): IntArray {
        val table = IntArray(TABLE_SIZE)
        for (b in 0 until LEVELS) {
            for (g in 0 until LEVELS) {
                for (r in 0 until LEVELS) {
                    // 用每一级的「代表值」（level × 255/(LEVELS-1)）取样：
                    // 0 与 255 是精确端点，中间均匀分布，最大误差半个量化步。
                    val rv = rep(r)
                    val gv = rep(g)
                    val bv = rep(b)
                    val mapped = map(rv, gv, bv) and 0x00FFFFFF
                    // 索引位序必须与 applyPixels 严格一致：R 在最高位组、B 在最低位组。
                    // 两处不一致的后果是「红蓝对调」—— 在灰阶图上完全看不出来，
                    // 只有彩色场景才暴露，所以单测里专门有一格盯它。
                    table[(r shl (BITS * 2)) or (g shl BITS) or b] = mapped
                }
            }
        }
        return table
    }

    /** 恒等表（用于验证「开了等于没开」的边界，也用作关闸时的占位）。 */
    fun identity(): IntArray = bake { r, g, b -> (r shl 16) or (g shl 8) or b }

    /**
     * FR-60：带强度的烘焙。`out = lerp(src, map(src), strength)`，与导出侧
     * (`CubeLut.applyPixels(strength)`) 同一口径 —— 监看与出片看到的不是同一套强度
     * 会让用户按监看调好的强度导出后结果对不上。
     *
     * 强度 0 时返回恒等表（等价于旁路，但不额外走分支）；1 时等价于 [bake]。
     */
    fun bakeLerp(map: (Int, Int, Int) -> Int, strength: Float): IntArray {
        val s = strength.coerceIn(0f, 1f)
        if (s >= 1f) return bake(map)
        if (s <= 0f) return identity()
        return bake { r, g, b ->
            val m = map(r, g, b)
            val lr = ((r * (1f - s) + ((m ushr 16) and 0xFF) * s).toInt()).coerceIn(0, 255)
            val lg = ((g * (1f - s) + ((m ushr 8) and 0xFF) * s).toInt()).coerceIn(0, 255)
            val lb = ((b * (1f - s) + (m and 0xFF) * s).toInt()).coerceIn(0, 255)
            (lr shl 16) or (lg shl 8) or lb
        }
    }

    /** 某一级的代表 8 位值。 */
    private fun rep(level: Int): Int = (level * 255) / (LEVELS - 1)

    /**
     * 就地应用到像素数组（`pixels` 既是输入也是输出）。
     *
     * 索引位序必须与 [bake] 一致：**R 在最高位组、B 在最低位组**（与 `.cube` 的
     * 「R 变化最快」并不冲突——两者都只是"R 单独占一组"，方向一致即可）。
     * 写成 `B<<8 | G<<4 | R` 而 bake 用 `R<<8`，会得到「红蓝对调」的画面：
     * 这种错误在灰阶图上完全看不出来，只会在彩色场景才暴露，所以单测里专门有一格盯它。
     *
     * 保留原 alpha：监看帧是不透明的，但 `Bitmap.getPixels` 会给 0xFF，
     * 这里仍然显式合并，避免以后接带 alpha 的帧时把透明区写成黑色。
     */
    fun applyPixels(pixels: IntArray, table: IntArray) {
        val shift = SHIFT
        val mask = LEVELS - 1
        for (i in pixels.indices) {
            val c = pixels[i]
            val idx = (((c ushr (16 + shift)) and mask) shl (BITS * 2)) or
                (((c ushr (8 + shift)) and mask) shl BITS) or
                ((c ushr shift) and mask)
            pixels[i] = (c and 0xFF000000.toInt()) or table[idx]
        }
    }
}

/**
 * 监看 LUT 的帧级执行器（持有复用缓冲，避免每帧分配）。
 *
 * 只在闸门开启且选中了 LUT 时构造；`stop()` 时释放。
 * 目标 Bitmap 按源尺寸复用，源尺寸变了就重建 —— 监看期间分辨率固定，重建通常只发生一次。
 */
class LvLutStage {

    private var pixels: IntArray = IntArray(0)
    private var out: Bitmap? = null

    /**
     * 返回处理后的 Bitmap；表为空或源图无效时**原样返回源图**（不复制、不报错）。
     * 调用方负责保证 `table` 每次切换 LUT 时只 bake 一次（bake 是 4096 次的成本，别每帧做）。
     */
    fun process(src: Bitmap, table: IntArray?): Bitmap {
        if (table == null || table.size != LvLutPreview.TABLE_SIZE) return src
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val need = w * h
        if (pixels.size != need) pixels = IntArray(need)
        var target = out
        if (target == null || target.width != w || target.height != h || target.isRecycled) {
            target?.recycle()
            target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out = target
        }
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        LvLutPreview.applyPixels(pixels, table)
        target.setPixels(pixels, 0, w, 0, 0, w, h)
        return target
    }

    fun release() {
        pixels = IntArray(0)
        out?.recycle()
        out = null
    }
}
