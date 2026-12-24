package com.nikonlink.app.camera.gallery.export

import java.util.Locale

/**
 * 批量出片队列模型（PRD v4.1 FR-76/FR-78）。
 *
 * 纯 JVM：状态机 + 摘要文案 + 失败分类（沿用 FR-50 四类）。
 * UI（`ExportQueueSheet`）与导出循环（`ShareActivity`）共用同一模型，
 * 保证「已出 N/M」、暂停于当前项、重试失败的口径只有一份。
 */
class ExportQueue(val names: List<String>) {

    enum class State { QUEUED, RUNNING, DONE, FAILED, SKIPPED }

    data class Task(val index: Int, val name: String, var state: State = State.QUEUED, var error: String? = null)

    enum class FailKind { TEMPLATE_MISSING, SOURCE_DECODE, WRITE_DENIED, BATCH_ABORT, UNKNOWN }

    private val tasks: MutableList<Task> = names.mapIndexed { i, n -> Task(i, n) }.toMutableList()

    /** 首张定风格：整批共用，单张可在导出前覆盖（当前实现仅整批）。 */
    var pauseAfterCurrent: Boolean = false
        private set

    var cancelled: Boolean = false
        private set

    fun snapshot(): List<Task> = tasks.map { it.copy() }

    fun start(index: Int) {
        tasks.getOrNull(index)?.state = State.RUNNING
    }

    fun finish(index: Int, ok: Boolean, error: String? = null) {
        val t = tasks.getOrNull(index) ?: return
        t.state = if (ok) State.DONE else State.FAILED
        t.error = error
    }

    fun skip(index: Int, reason: String? = null) {
        val t = tasks.getOrNull(index) ?: return
        t.state = State.SKIPPED
        t.error = reason
    }

    /** 请求在当前项结束后暂停（幂等）。返回是否已生效。 */
    fun requestPause(): Boolean {
        if (cancelled) return false
        pauseAfterCurrent = true
        return true
    }

    fun clearPause() {
        pauseAfterCurrent = false
    }

    /** 当前项跑完后是否应该停。 */
    fun shouldStop(): Boolean = cancelled || pauseAfterCurrent

    fun cancel() {
        cancelled = true
    }

    fun reset() {
        cancelled = false
        pauseAfterCurrent = false
    }

    fun doneCount(): Int = tasks.count { it.state == State.DONE }
    fun failedCount(): Int = tasks.count { it.state == State.FAILED }
    fun skippedCount(): Int = tasks.count { it.state == State.SKIPPED }
    fun activeCount(): Int = tasks.count { it.state == State.QUEUED || it.state == State.RUNNING }
    fun total(): Int = tasks.size

    /** 1-based 的「已出 N/M」文案（不含成功率，失败单独报）。 */
    fun progressText(): String {
        val n = doneCount()
        val m = total()
        val base = "已出 $n/$m"
        return if (failedCount() > 0) "$base · 失败 ${failedCount()}" else base
    }

    /** 首个失败的原因（UI 摘要用）。 */
    fun firstFailure(): String? = tasks.firstOrNull { it.state == State.FAILED }?.let { t ->
        val e = t.error?.takeIf { it.isNotBlank() }
        if (e != null) "${t.name}：$e（可跳过）" else "${t.name} 失败（可跳过）"
    }

    /** 失败项重新排队（重试失败）。 */
    fun retryFailed(): Int {
        var n = 0
        for (t in tasks) {
            if (t.state == State.FAILED) {
                t.state = State.QUEUED
                t.error = null
                n++
            }
        }
        if (n > 0) cancelled = false
        return n
    }

    companion object {
        /** 把异常消息/类别归到四类失败（FR-50 语义），未知归 UNKNOWN。 */
        fun classify(message: String?): FailKind {
            val m = message.orEmpty().lowercase(Locale.ROOT)
            return when {
                m.contains("template") || m.contains("模板") -> FailKind.TEMPLATE_MISSING
                m.contains("decode") || m.contains("解码") || m.contains("源图") -> FailKind.SOURCE_DECODE
                m.contains("permission") || m.contains("denied") || m.contains("写入") -> FailKind.WRITE_DENIED
                m.contains("cancel") || m.contains("取消") -> FailKind.BATCH_ABORT
                else -> FailKind.UNKNOWN
            }
        }

        fun kindLabel(kind: FailKind): String = when (kind) {
            FailKind.TEMPLATE_MISSING -> "模板缺失"
            FailKind.SOURCE_DECODE -> "源图解码失败"
            FailKind.WRITE_DENIED -> "写入相册被拒"
            FailKind.BATCH_ABORT -> "批量中断"
            FailKind.UNKNOWN -> "未知错误"
        }
    }
}
