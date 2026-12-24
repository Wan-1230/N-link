package com.nikonlink.app.camera.gallery

/**
 * 分段写入的偏移记账（PRD v4.1 FR-80/84 的纯逻辑部分）。
 *
 * **要解决的问题**：续传偏移如果算错，`totalReceived` 就会漂，下一次
 * `partialObject(offset=…)` 会从错误位置取数据，最终拼出一个"大小对但内容
 * 中间被重复/丢掉一段"的 JPEG —— 这种文件大小正常、能打开、局部花屏，
 * 是最难定位的一类 bug。
 *
 * 三个坑，本类逐个堵住：
 *
 * 1. **不能用 `File.length()`**：写盘走 `BufferedOutputStream(1MB)`，
 *    未 flush 的字节还在用户态缓冲里，`length()` 会少算，偏移就落后了。
 *    唯一可信的是 `FileChannel.size()`（flush 之后它包含所有已提交字节）。
 * 2. **失败的块可能已经写了半截**：命令失败不代表没写数据。
 *    必须把文件截回本块起点，否则"半块内容 + 下一次从头写"会拼出重复。
 * 3. **相机返回 OK 但 0 字节**：这不是错误，是文件尾。判成错误会无限重试。
 *
 * 纯 JVM：只做算术与判定，真正的 I/O 由调用方按结论执行。
 */
object ChunkLedger {

    /** 一块的处理结论。 */
    enum class Outcome {
        /** 正常写入，`written` 字节，继续下一块 */
        WRITTEN,
        /** 相机返回 OK 但没写任何字节 → 文件尾 */
        END_OF_FILE,
        /** 命令失败但已落了半块 → 已截回起点，应重试同一起点 */
        TRUNCATED_RETRY,
        /** 命令失败且没写任何字节 → 直接重试同一起点 */
        FAILED_NO_WRITE
    }

    data class Result(
        val outcome: Outcome,
        /** 本块实际写入的字节数（`TRUNCATED_RETRY` 时为截断前的增量，仅供参考） */
        val written: Long,
        /** 下一块应使用的偏移（= 截断/写入后的权威长度） */
        val nextOffset: Long
    )

    /**
     * 结算一块。
     *
     * @param offsetBefore 本块开始前 `channel.size()`
     * @param offsetAfter 本块结束后 `channel.size()`（已 flush）
     * @param commandOk 相机是否返回 OK（`false` = 命令失败）
     */
    fun settle(offsetBefore: Long, offsetAfter: Long, commandOk: Boolean): Result {
        // 时钟/文件系统异常导致的倒退一律按"没写"处理：宁可重试，不要算出负增量
        val delta = (offsetAfter - offsetBefore).coerceAtLeast(0L)
        if (!commandOk) {
            return if (delta > 0L) {
                // 落了半块 → 调用方必须 truncate(offsetBefore)，偏移回退到起点
                Result(Outcome.TRUNCATED_RETRY, delta, offsetBefore)
            } else {
                Result(Outcome.FAILED_NO_WRITE, 0L, offsetBefore)
            }
        }
        if (delta == 0L) {
            // 相机说 OK 但没有新数据 = 尾
            return Result(Outcome.END_OF_FILE, 0L, offsetBefore)
        }
        return Result(Outcome.WRITTEN, delta, offsetAfter)
    }

    /**
     * 是否已经取完。
     *
     * 用 `>=` 而不是 `==`：相机有时会在末尾多回几个填充字节（或声明的 size
     * 比实际数据少），用等号判会永远取不完、无限重试。
     */
    fun isComplete(currentOffset: Long, expectedSize: Long): Boolean =
        expectedSize > 0 && currentOffset >= expectedSize
}
