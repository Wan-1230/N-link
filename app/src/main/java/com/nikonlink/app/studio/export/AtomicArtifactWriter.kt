package com.nikonlink.app.studio

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 文件型出片的统一提交协议。
 * 生成过程写入同目录的 partial 文件，成功后再替换最终文件名。
 */
internal object AtomicArtifactWriter {
    fun partialFor(target: File): File = File(target.parentFile, "${target.name}.partial")

    fun commit(partial: File, target: File) {
        require(partial.isFile && partial.length() > 0L) { "出片文件为空" }
        target.parentFile?.mkdirs()
        try {
            Files.move(
                partial.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                partial.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}
