package com.nikonlink.app.studio

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nikonlink.app.camera.gallery.export.ExportQueue
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import com.nikonlink.app.NLinkApp
import java.util.concurrent.TimeUnit

/** 进程重启后继续未完成的出片任务。后台恢复统一写入系统相册，避免分享面板无法恢复。 */
@HiltWorker
internal class ExportRecoveryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val store: ExportJobStore,
    private val files: PublishFiles
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val job = store.read(id) ?: return Result.success()
        try {
            setForeground(foregroundInfo(job))
            for (task in job.tasks.filter {
                it.state == ExportQueue.State.QUEUED || it.state == ExportQueue.State.RUNNING
            }) {
                val item = job.items.getOrNull(task.index) ?: continue
                try {
                    val itemEdits = job.editsFor(task.index)
                    files.output(item, itemEdits, save = job.save, directory = job.directory)
                    store.updateTask(id, task.index, ExportQueue.State.DONE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.updateTask(id, task.index, ExportQueue.State.FAILED, e.message ?: "后台出片失败")
                }
            }
            if (store.read(id)?.tasks?.none {
                    it.state == ExportQueue.State.QUEUED || it.state == ExportQueue.State.RUNNING
                } == true && store.read(id)?.tasks?.all { it.state == ExportQueue.State.DONE } == true) {
                store.remove(id)
            }
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.retry()
        }
    }

    private fun foregroundInfo(job: ExportJobStore.Job): androidx.work.ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, NLinkApp.CHANNEL_TRANSFER)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("N-Link 正在出片")
            .setContentText("正在处理 ${job.items.size} 个文件")
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(job.items.size, job.tasks.count { it.state == ExportQueue.State.DONE }, false)
            .build()
        val type = if (android.os.Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        return androidx.work.ForegroundInfo(NOTIFICATION_ID, notification, type)
    }

    companion object {
        private const val KEY_JOB_ID = "job_id"
        private const val NOTIFICATION_ID = 4201

        fun schedule(workManager: WorkManager, id: String) {
            val request = OneTimeWorkRequestBuilder<ExportRecoveryWorker>()
                .setInputData(androidx.work.Data.Builder().putString(KEY_JOB_ID, id).build())
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            workManager.enqueueUniqueWork("export_recovery_$id", ExistingWorkPolicy.REPLACE, request)
        }

        fun schedulePending(workManager: WorkManager, store: ExportJobStore) {
            store.pendingIds().forEach { id -> schedule(workManager, id) }
        }
    }
}
