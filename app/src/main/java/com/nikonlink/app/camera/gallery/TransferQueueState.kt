package com.nikonlink.app.camera.gallery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** 只做内存状态转换。TransferManager 在同一把锁内调用这些方法并登记下载作业。 */
internal class TransferQueueState {
    private val tasks = mutableListOf<TransferTask>()
    private val snapshot = MutableStateFlow<List<TransferTask>>(emptyList())
    val queue = snapshot.asStateFlow()
    val transferState = MutableStateFlow<TransferState>(TransferState.Idle)

    private val pauseRequested = MutableStateFlow(false)
    val pauseAfterCurrent = pauseRequested.asStateFlow()
    private val deferStart = MutableStateFlow(false)
    val deferTransferStart = deferStart.asStateFlow()

    var current: TransferTask? = null
        private set
    var isPaused = false
        private set
    private var batchStarted = false
    private var generation = 0L
    private var checking = 0

    val hasPending get() = tasks.any { it.status == TransferTaskStatus.PENDING }

    fun restore(entries: List<TransferQueueStore.Entry>) {
        if (entries.isEmpty() || tasks.isNotEmpty()) return
        entries.forEach { entry ->
            val restored = TransferTask(
                file = entry.toCameraFile(),
                status = if (entry.status == TransferTaskStatus.FAILED) {
                    TransferTaskStatus.FAILED
                } else {
                    // DOWNLOADING 代表进程被中断，恢复后必须从断点继续排队。
                    TransferTaskStatus.PENDING
                },
                tempFile = entry.tempPath?.let(::File)?.takeIf { it.isFile },
                failReason = entry.failReason
            )
            tasks += restored
        }
        if (tasks.isNotEmpty()) {
            batchStarted = true
            publish()
        }
    }

    private fun publish() {
        // 任务原地更新，旧快照必须保留原值，否则 StateFlow 会合并状态变化。
        snapshot.value = tasks.map { it.copy() }
    }

    fun setDeferTransferStart(enabled: Boolean) {
        deferStart.value = enabled
    }

    fun setPauseAfterCurrent(enabled: Boolean) {
        pauseRequested.value = enabled && current != null && !isPaused
    }

    fun pause() {
        isPaused = true
        batchStarted = false
        pauseRequested.value = false
        transferState.value = TransferState.Paused
    }

    fun resume() {
        isPaused = false
        pauseRequested.value = false
        batchStarted = current != null || hasPending || checking > 0
        if (current == null && !hasPending) transferState.value = TransferState.Idle
    }

    fun cancelAll() {
        generation++
        checking = 0
        tasks.clear()
        current = null
        resume()
        publish()
    }

    // 查库期间可能发生开始、排空或全部取消。已提交的选片仍属于原批次。
    fun beginEnqueue(): Long {
        checking++
        return generation
    }

    fun enqueue(request: Long, files: List<CameraFile>, transferred: Set<String>): Int? {
        if (request != generation) return null
        checking--
        if (current == null && !hasPending) {
            tasks.removeAll { it.status == TransferTaskStatus.COMPLETED }
        }
        val existing = tasks.associateBy { it.file.transferKey }
        val accepted = mutableListOf<TransferTask>()
        for (file in files.distinctBy { it.transferKey }) {
            if (file.transferKey in transferred) continue
            val previous = existing[file.transferKey]
            if (previous != null) {
                // 重连后同一照片可能换了句柄。排队和重试使用这次列举的地址。
                if (previous.status == TransferTaskStatus.PENDING && previous.file.handle != file.handle) {
                    tasks[tasks.indexOf(previous)] = previous.copy(file = file)
                    continue
                }
                if (!previous.canRetry()) continue
                tasks.remove(previous)
                accepted.add(previous.copy(file = file).apply { retry() })
            } else {
                accepted.add(TransferTask(file, TransferTaskStatus.PENDING))
            }
        }
        tasks.addAll(accepted)
        if (accepted.isNotEmpty()) {
            if (deferStart.value && !batchStarted) pause()
            else if (!isPaused) batchStarted = true
        } else if (current == null && !hasPending) {
            onDrained()
        }
        publish()
        return accepted.size
    }

    private fun TransferTask.canRetry() =
        status == TransferTaskStatus.FAILED || status == TransferTaskStatus.CANCELLED

    private fun TransferTask.retry() {
        status = TransferTaskStatus.PENDING
        failReason = null
    }

    fun retryFailed(): Int {
        val failed = tasks.filter { it.canRetry() }
        if (failed.isNotEmpty()) {
            failed.forEach { it.retry() }
            // 明确重试的是已有任务。已暂停的队列仍需「继续」。
            if (!isPaused) batchStarted = true
            publish()
        }
        return failed.size
    }

    fun startNext(tempDir: File): TransferTask? {
        if (isPaused || current != null) return null
        val task = tasks.firstOrNull { it.status == TransferTaskStatus.PENDING } ?: return null
        current = task
        task.status = TransferTaskStatus.DOWNLOADING
        if (task.tempFile == null) task.tempFile = task.file.transferTempFile(tempDir)
        publish()
        return task
    }

    /** null 表示执行前二次去重命中。自动重试仍属于同一次下载。 */
    fun finish(task: TransferTask, result: TransferResult?) {
        if (current !== task) return
        current = null
        task.status = when (result) {
            is TransferResult.Failed -> {
                task.failReason = result.reason
                task.tempFile = null
                TransferTaskStatus.FAILED
            }
            TransferResult.Cancelled -> TransferTaskStatus.PENDING
            is TransferResult.Success, null -> TransferTaskStatus.COMPLETED
        }
        if (pauseRequested.value && (hasPending || checking > 0)) pause()
        pauseRequested.value = false
        if (!hasPending) onDrained()
        publish()
    }

    private fun onDrained() {
        if (checking == 0) {
            batchStarted = false
            isPaused = false
        }
        transferState.value = if (isPaused) TransferState.Paused else TransferState.Idle
    }

    fun clearFinished(): List<TransferTask> {
        val done = tasks.filter { it.status == TransferTaskStatus.COMPLETED || it.canRetry() }
        tasks.removeAll(done.toSet())
        publish()
        return done
    }

    fun remove(handle: Int): TransferTask? {
        val task = tasks.singleOrNull { it.file.handle == handle } ?: return null
        return remove(task.file)
    }

    fun remove(file: CameraFile): TransferTask? {
        val task = tasks.singleOrNull { it.file.transferKey == file.transferKey && it !== current } ?: return null
        tasks.remove(task)
        if (current == null && !hasPending) onDrained()
        publish()
        return task
    }
}
