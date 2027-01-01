package com.nikonlink.app.studio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.shared.common.AppSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PublishLibrary(
    state: PublishSession,
    vm: PublishViewModel,
    importFile: () -> Unit,
    importFolder: () -> Unit,
    close: () -> Unit
) {
    var editing by remember { mutableStateOf<LutLibrary.Entry?>(null) }
    var removing by remember { mutableStateOf(false) }
    val groups = remember(state.library) { LutLibrary.byCategory(state.library) }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding()
                .padding(horizontal = 20.dp).padding(bottom = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("调色库", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                StudioIcon(Icons.Outlined.Check, "完成", close)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = importFile, enabled = !state.busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("导入文件") }
                OutlinedButton(onClick = importFolder, enabled = !state.busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("导入文件夹") }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            Text("支持 5 MB 以内的三维 .cube 文件，一级子目录用作分类。",
                Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                groups.forEach { (category, entries) ->
                    item {
                        Text(category, Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                    }
                    items(entries) { entry ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !state.busy) { vm.selectLut(entry) }.heightIn(min = 56.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${entry.size}³", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                            if (entry.id == state.edits.lutEntry?.id) {
                                Icon(Icons.Outlined.Check, "已应用", tint = MaterialTheme.colorScheme.primary)
                            }
                            StudioIcon(
                                Icons.Outlined.MoreHoriz,
                                "管理调色文件",
                                { close(); editing = entry },
                                !state.busy
                            )
                        }
                    }
                }
            }
        }
    }
    editing?.let { entry ->
        var name by remember(entry) { mutableStateOf(entry.name) }
        AlertDialog(
            onDismissRequest = { editing = null; removing = false },
            title = { Text(if (removing) "删除调色文件？" else "管理调色文件") },
            text = {
                if (removing) Text("从应用调色库移除「${entry.name}」。")
                else OutlinedTextField(name, { name = it.take(64) }, singleLine = true, label = { Text("名称") })
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.manageLut(entry, if (removing) null else name)
                    editing = null
                    removing = false
                }, enabled = removing || name.isNotBlank()) { Text(if (removing) "确认删除" else "保存") }
            },
            dismissButton = {
                Row {
                    if (!removing) TextButton(onClick = { removing = true }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { editing = null; removing = false }) { Text("取消") }
                }
            }
        )
    }
}

@Composable
internal fun PublishProgressDialog(
    progress: PublishProgress,
    keepGps: Boolean,
    vm: PublishViewModel,
    requestAccess: () -> Unit,
    share: () -> Unit
) {
    var cancel by remember { mutableStateOf(false) }
    val title = when {
        !progress.finished && progress.stopping -> "正在完成当前文件"
        !progress.finished && progress.paused -> "已暂停"
        !progress.finished && progress.pausing -> "当前文件完成后暂停"
        !progress.finished && progress.save -> "保存副本"
        !progress.finished -> "正在准备分享"
        progress.done == 0 -> "未生成文件"
        progress.save -> "已保存 ${progress.done} 个副本"
        else -> "${progress.done} 个文件可分享"
    }
    val dismiss = {
        if (progress.finished) vm.discardResults()
        else if (!progress.stopping) cancel = true
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(dismissOnClickOutside = progress.finished)) {
        StudioGroup(Modifier.fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 560.dp),
                contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { Text(title, style = MaterialTheme.typography.titleLarge) }
                item {
                    val finished = progress.done + progress.failed
                    if (!progress.finished && !progress.paused && progress.total == 1) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { finished.toFloat() / progress.total }, modifier = Modifier.fillMaxWidth())
                    }
                    Text("成功 ${progress.done} / ${progress.total}    失败 ${progress.failed}",
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    progress.active?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                if (progress.finished && progress.done > 0) {
                    item {
                        val dir = if (progress.directory == AppSettings.SAVE_PATH_DOWNLOAD) "Download" else "DCIM"
                        if (progress.save) Text("保存至 $dir/N-Link", style = MaterialTheme.typography.bodyMedium)
                        if (keepGps && progress.missing + progress.unreadable > 0) {
                            Text("未读到位置 ${progress.missing} 张，定位异常 ${progress.unreadable} 张。", style = MaterialTheme.typography.bodySmall)
                        }
                        if (progress.videoTotal > 0) {
                            Text("已优化 ${progress.optimized} 个视频，沿用原件 ${progress.videoTotal - progress.optimized} 个。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (progress.finished) {
                    if (progress.done > 0 && !progress.save) {
                        item {
                            Button(onClick = share, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text("分享已完成的文件")
                            }
                        }
                    }
                    if (progress.failed > 0) {
                        item {
                            OutlinedButton(
                                onClick = if (progress.accessFailures.isNotEmpty()) requestAccess else vm::retry,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(if (progress.accessFailures.isNotEmpty()) "授权并重试" else "重试失败项") }
                            if (progress.accessFailures.isNotEmpty()) {
                                TextButton(onClick = vm::retry, modifier = Modifier.fillMaxWidth()) { Text("直接重试失败项") }
                            }
                        }
                    }
                    item { TextButton(onClick = vm::discardResults, modifier = Modifier.fillMaxWidth()) { Text("完成") } }
                    items(progress.failures) { task ->
                        Text("${task.name}\n${task.error.orEmpty()}", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                } else if (!progress.stopping) {
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { cancel = true }) { Text("停止") }
                            if (progress.total > 1) {
                                TextButton(onClick = if (progress.paused) vm::resume else vm::pause, enabled = !progress.pausing) {
                                    Text(if (progress.paused) "继续" else "暂停")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (cancel && !progress.finished) {
        AlertDialog(
            onDismissRequest = { cancel = false },
            title = { Text("停止出片？") },
            text = { Text("保留已完成的文件，当前文件完成后停止。") },
            confirmButton = { TextButton(onClick = { vm.stop(); cancel = false }) { Text("停止") } },
            dismissButton = { TextButton(onClick = { cancel = false }) { Text("继续处理") } }
        )
    }
}
