package com.nikonlink.app.studio

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.gallery.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
fun QueueScreen(transfer: TransferViewModel, onBack: () -> Unit) {
    val media: AlbumMediaModel = viewModel()
    val queue by transfer.queue.collectAsStateWithLifecycle()
    val online by transfer.cameraReady.collectAsStateWithLifecycle()
    val state = transfer.transferState.collectAsStateWithLifecycle()
    val summary = remember(queue) { TransferQueueSummary.of(queue) }
    val retryable = queue.count {
        it.status == TransferTaskStatus.FAILED || it.status == TransferTaskStatus.CANCELLED
    }
    var cancel by rememberSaveable { mutableStateOf(false) }
    var clear by rememberSaveable { mutableStateOf(false) }
    var remove by remember { mutableStateOf<TransferTask?>(null) }
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StudioIcon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", onBack)
            Text("传输队列", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            if (summary.completed + retryable > 0) {
                StudioIcon(Icons.Outlined.CleaningServices, "清理已结束", { clear = true })
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (queue.isNotEmpty()) {
                item("progress") {
                    StudioGroup(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            QueueProgress(transfer, summary, state.value, online, retryable) { cancel = true }
                        }
                    }
                }
            }
            item("preferences") { QueuePreferences(transfer, state.value is TransferState.Downloading) }
            if (queue.isEmpty()) {
                item("empty") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                        StudioEmpty(Icons.Outlined.Download, "队列为空", "在相册中选择照片或视频后即可传输。")
                    }
                }
            }
            items(queue, key = { it.file.transferKey }) { task ->
                QueueFile(
                    task, transfer, media,
                    if (task.status == TransferTaskStatus.DOWNLOADING) state.value as? TransferState.Downloading else null,
                    online, onRemove = { remove = task }
                )
            }
        }
    }
    if (cancel) AlbumConfirm(
        "取消全部传输？", "队列和未完成的临时文件将被清除。已保存到手机的文件会保留。", "取消全部",
        onDismiss = { cancel = false },
        onConfirm = { transfer.cancelAll() }
    )
    if (clear) AlbumConfirm(
        "清理已结束的任务？",
        "清理 ${summary.completed} 项完成记录和 $retryable 项失败或已取消的任务，相关临时文件将被移除。",
        "清理已结束", onDismiss = { clear = false }, onConfirm = transfer::clearFinishedTransfers
    )
    remove?.let { task ->
        AlbumConfirm(
            "从队列移除？", task.file.fileName, "移除", onDismiss = { remove = null },
            onConfirm = {
                if (transfer.queue.value.any { it.file == task.file && it.status == task.status }) {
                    transfer.removeTransfer(task.file.handle)
                } else transfer.showMessage("任务状态已变化，请重新选择")
            }
        )
    }
    AlbumClearMarksPrompt(transfer)
}

@Composable
private fun QueuePreferences(transfer: TransferViewModel, downloading: Boolean) {
    val pauseAfter by transfer.pauseAfterCurrent.collectAsStateWithLifecycle()
    val manual by transfer.deferTransferStart.collectAsStateWithLifecycle()
    StudioGroup(Modifier.fillMaxWidth()) {
        StudioRow(
            Icons.Outlined.PlayCircle, "入队后手动开始", "仅本次运行生效，空闲时新任务等待手动开始",
            onClick = { transfer.setDeferTransferStart(!manual) },
            trailing = { Switch(checked = manual, onCheckedChange = null) }
        )
        if (downloading || pauseAfter) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            StudioRow(
                Icons.Outlined.PauseCircle, "传完当前项暂停",
                onClick = { transfer.setPauseAfterCurrent(!pauseAfter) },
                trailing = { Switch(checked = pauseAfter, onCheckedChange = null) }
            )
        }
    }
}

@Composable
private fun QueueProgress(
    transfer: TransferViewModel,
    summary: TransferQueueSummary,
    state: TransferState,
    online: Boolean,
    retryable: Int,
    onCancel: () -> Unit
) {
    val manual by transfer.deferTransferStart.collectAsStateWithLifecycle()
    val speed by transfer.transferSpeedBps.collectAsStateWithLifecycle()
    val current = state as? TransferState.Downloading
    val paused = state is TransferState.Paused || state is TransferState.Idle && summary.pending > 0
    val waiting = paused && manual && summary.completed == 0 && summary.downloading == 0
    val title = when {
        summary.active == 0 -> if (retryable > 0) "有 $retryable 项可重试" else "传输完成"
        !online -> "等待连接相机"
        waiting -> "等待手动开始"
        paused -> "已暂停"
        else -> "正在传输"
    }
    Text(title, style = MaterialTheme.typography.titleLarge)
    Text(
        "已完成 ${summary.completed}  ·  剩余 ${summary.active}  ·  失败 ${summary.failed}",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (summary.total > 0) {
        val fraction = current?.let { albumProgress(it.received, it.total) } ?: 0f
        LinearProgressIndicator(
            progress = { ((summary.finished + fraction) / summary.total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth()
        )
    }
    if (current != null && online) {
        Text(
            transfer.activeChannel() + if (speed > 0) "   ${albumBytes(speed)}/s" else "",
            style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace
        )
    }
    if (summary.active > 0 || retryable > 0) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (summary.active > 0) {
                Button(
                    onClick = { if (paused) transfer.resumeTransfer() else transfer.pauseTransfer() },
                    enabled = !paused || online, modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(if (paused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause, null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (waiting) "开始" else if (paused) "继续" else "暂停")
                }
            }
            if (retryable > 0) {
                OutlinedButton(transfer::retryFailedTransfers, Modifier.heightIn(min = 48.dp), enabled = online) {
                    Text("重试失败")
                }
            }
            if (summary.active > 0) {
                TextButton(onCancel, Modifier.heightIn(min = 48.dp)) {
                    Text("取消全部", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun QueueFile(
    task: TransferTask,
    transfer: TransferViewModel,
    media: AlbumMediaModel,
    progress: TransferState.Downloading?,
    online: Boolean,
    onRemove: () -> Unit
) {
    val file = task.file
    val status = task.status
    val failed = status == TransferTaskStatus.FAILED
    val current = progress?.takeIf { it.file.transferKey == file.transferKey }
    val label = when (status) {
        TransferTaskStatus.PENDING -> "排队中"
        TransferTaskStatus.DOWNLOADING -> "下载中"
        TransferTaskStatus.COMPLETED -> "已完成"
        TransferTaskStatus.FAILED -> "失败"
        TransferTaskStatus.CANCELLED -> "已取消"
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(Modifier.size(52.dp), shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                AlbumThumbnail(file, media, transfer, false, Modifier.fillMaxSize())
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(file.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(
                    "$label  ·  ${albumBytes(file.size)}", style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (failed || status == TransferTaskStatus.CANCELLED) {
                StudioIcon(Icons.Outlined.Refresh, "重试 ${file.fileName}", { media.manager.enqueue(listOf(file)) }, online)
            }
            if (status != TransferTaskStatus.DOWNLOADING && status != TransferTaskStatus.COMPLETED) {
                StudioIcon(Icons.Outlined.Close, "移除 ${file.fileName}", onRemove)
            }
            if (status == TransferTaskStatus.COMPLETED) {
                Icon(Icons.Outlined.CheckCircle, "已完成", tint = MaterialTheme.colorScheme.primary)
            }
        }
        if (current != null) {
            Spacer(Modifier.height(8.dp))
            AlbumDownloadMeter(current.received, current.total)
        }
        task.failReason?.takeIf { failed && it.isNotBlank() }?.let {
            Text(it, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun albumProgress(received: Long, total: Long): Float =
    if (total > 0) (received.toFloat() / total).coerceIn(0f, 1f) else 0f

@Composable
internal fun AlbumDownloadMeter(received: Long, total: Long) {
    if (total > 0) {
        val fraction = albumProgress(received, total)
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Text(
            "${albumBytes(received)} / ${albumBytes(total)}   ${(fraction * 100).toInt()}%",
            style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace
        )
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(albumBytes(received), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun AlbumQueueLink(transfer: TransferViewModel, openQueue: () -> Unit) {
    val tasks by transfer.queue.collectAsStateWithLifecycle()
    val summary = remember(tasks) { TransferQueueSummary.of(tasks) }
    if (summary.active == 0 && summary.failed == 0) return
    val paused by remember(transfer) {
        transfer.transferState.map { it is TransferState.Paused || it is TransferState.Idle }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val manual by transfer.deferTransferStart.collectAsStateWithLifecycle()
    val text = when {
        summary.active == 0 -> "${summary.failed} 项失败，点此重试"
        paused && manual && summary.completed == 0 -> "${summary.active} 项待开始"
        paused -> "已暂停  ·  剩余 ${summary.active} 项"
        else -> "传输中  ·  剩余 ${summary.active} 项"
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            Modifier.clickable(onClick = openQueue).heightIn(min = 48.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Outlined.Downloading, null, tint = MaterialTheme.colorScheme.primary)
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            if (!paused && summary.downloading > 0) {
                val speed by transfer.transferSpeedBps.collectAsStateWithLifecycle()
                if (speed > 0) Text("${albumBytes(speed)}/s", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
            }
            Icon(Icons.Outlined.ChevronRight, "传输队列")
        }
    }
}

@Composable
internal fun AlbumConfirm(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(message) },
        dismissButton = { TextButton(onDismiss) { Text("返回") } },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) { Text(action, color = MaterialTheme.colorScheme.error) }
        }
    )
}

@Composable
internal fun AlbumClearMarksPrompt(transfer: TransferViewModel) {
    val owner = LocalLifecycleOwner.current
    var prompt by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(owner, transfer) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            transfer.clearMarksPrompt.collect { if (it > 0) prompt = true }
        }
    }
    if (prompt) {
        val marked by transfer.markedPhotos.collectAsStateWithLifecycle()
        val saved by transfer.downloadedHandles.collectAsStateWithLifecycle()
        val count = marked.count { it.handle in saved }
        if (count > 0) AlbumConfirm(
            "清除已下载项的标记？", "会清除所有已下载文件的标记，共 $count 个。照片和视频会保留。",
            "清除标记", onDismiss = { prompt = false }, onConfirm = transfer::clearDownloadedMarks
        ) else LaunchedEffect(Unit) { prompt = false }
    }
}
