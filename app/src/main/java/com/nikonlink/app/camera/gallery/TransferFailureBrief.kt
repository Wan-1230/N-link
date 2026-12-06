package com.nikonlink.app.camera.gallery

import java.util.Locale

/**
 * FR-50 失败态分类的用户文案（纯函数，JVM 可测）。
 *
 * 只做「怎么说」，不改下载逻辑与判定：`ResumePolicy` 已经区分了「32 位续传范围之外」
 * 与「链路断了」，但旧文案只有裸字节数，用户看不出「已经出了多少、还能不能续」。
 *
 * 两条硬规则：
 * 1. 协议上限（>2GB）与链路中断必须说成两件事 —— 前者重试一万次也不会好；
 * 2. 只要保留半成品，就明确写「可续传」，避免用户直接删掉重下。
 */
object TransferFailureBrief {

    fun text(outcome: DownloadOutcome, received: Long, total: Long): String = when (outcome) {
        DownloadOutcome.Complete -> "已完成"

        DownloadOutcome.BeyondResumeRange ->
            "这份文件超过 2GB，机身不支持从中间接着传（已出 ${bytes(received)} / ${bytes(total)}，" +
                "${pct(received, total)}）；已重试整份仍未完成，请靠近路由器或改用数据线后重试"

        DownloadOutcome.LinkBroken ->
            "传输中断（已出 ${bytes(received)} / ${bytes(total)}，${pct(received, total)}）；" +
                "已保留已下载部分，可续传，请检查连接后重试"
    }

    private fun pct(received: Long, total: Long): String =
        if (total <= 0L) "—" else String.format(Locale.US, "%.0f%%", received * 100.0 / total)

    private fun bytes(v: Long): String {
        if (v < 1024) return "$v B"
        val kb = v / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}
