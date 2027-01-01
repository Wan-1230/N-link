package com.nikonlink.app.camera.gallery

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 进程重启后恢复未完成传输的轻量持久化存储。
 *
 * 只保存可重新从相机列表确认的照片身份和当前断点文件路径。相机句柄只是本次恢复的候选值，
 * 下次列举到相同 transferKey 后由 TransferQueueState 更新为最新句柄。
 */
internal class TransferQueueStore(context: Context) {
    private val file = File(context.filesDir, "transfer_queue.json")

    data class Entry(
        val fileName: String,
        val size: Long,
        val formatCode: Int,
        val storageId: Int,
        val format: CameraFileFormat,
        val captureTimeMillis: Long?,
        val handle: Int,
        val tempPath: String?,
        val status: TransferTaskStatus = TransferTaskStatus.PENDING,
        val failReason: String? = null
    ) {
        fun toCameraFile(): CameraFile = CameraFile(
            handle = handle,
            fileName = fileName,
            size = size,
            formatCode = formatCode,
            storageId = storageId,
            format = format,
            captureTimeMillis = captureTimeMillis
        )
    }

    @Synchronized
    fun read(): List<Entry> = runCatching {
        if (!file.isFile) return emptyList()
        val array = JSONArray(file.readText())
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val format = item.optString("format", CameraFileFormat.OTHER.name)
                    .let { runCatching { CameraFileFormat.valueOf(it) }.getOrDefault(CameraFileFormat.OTHER) }
                add(
                    Entry(
                        fileName = item.optString("fileName"),
                        size = item.optLong("size", 0L),
                        formatCode = item.optInt("formatCode", 0),
                        storageId = item.optInt("storageId", -1),
                        format = format,
                        captureTimeMillis = item.optLong("captureTimeMillis", 0L).takeIf { it > 0 },
                        handle = item.optInt("handle", 0),
                        tempPath = item.optString("tempPath").takeIf { it.isNotBlank() },
                        status = item.optString("status", TransferTaskStatus.PENDING.name)
                            .let { raw ->
                                runCatching { TransferTaskStatus.valueOf(raw) }
                                    .getOrDefault(TransferTaskStatus.PENDING)
                            },
                        failReason = item.optString("failReason").takeIf { it.isNotBlank() }
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    @Synchronized
    fun write(tasks: List<TransferTask>) {
        val pending = tasks.filter {
            it.status == TransferTaskStatus.PENDING ||
                it.status == TransferTaskStatus.DOWNLOADING ||
                it.status == TransferTaskStatus.FAILED
        }
        if (pending.isEmpty()) {
            runCatching { if (file.exists()) file.delete() }
            return
        }
        val array = JSONArray()
        pending.forEach { task ->
            val cameraFile = task.file
            array.put(
                JSONObject().apply {
                    put("fileName", cameraFile.fileName)
                    put("size", cameraFile.size)
                    put("formatCode", cameraFile.formatCode)
                    put("storageId", cameraFile.storageId)
                    put("format", cameraFile.format.name)
                    put("captureTimeMillis", cameraFile.captureTimeMillis ?: 0L)
                    put("handle", cameraFile.handle)
                    put("tempPath", task.tempFile?.absolutePath ?: "")
                    put("status", task.status.name)
                    put("failReason", task.failReason ?: "")
                }
            )
        }
        val temp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            temp.writeText(array.toString())
            if (!temp.renameTo(file)) {
                file.delete()
                check(temp.renameTo(file)) { "Cannot replace transfer queue store" }
            }
        }.onFailure { temp.delete() }
    }

    @Synchronized
    fun clear() {
        runCatching { if (file.exists()) file.delete() }
    }
}
