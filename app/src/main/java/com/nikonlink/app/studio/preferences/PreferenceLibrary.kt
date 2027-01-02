package com.nikonlink.app.studio

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.metrics.PackageSelfCheck

@Composable
internal fun PreferenceLibrary(values: PreferenceSnapshot, settings: AppSettings) {
    val model: StudioColorStore = viewModel()
    val entries by model.entries.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val groups = remember(entries) { LutLibrary.byCategory(entries) }
    val total = remember(entries) { PackageSelfCheck.formatBytes(entries.sumOf { it.bytes.toLong() }) }
    val revision = rememberPrefResume()
    LaunchedEffect(revision) { model.refresh() }

    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.importFiles(uris)
    }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.importTree(uri)
    }
    val curve = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importNp3(uri)
    }
    fun pick(launch: () -> Unit) {
        runCatching(launch).onFailure { context.prefNotice("系统文件选择器不可用") }
    }
    var removeCurve by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf<LutLibrary.Entry?>(null) }
    var remove by remember { mutableStateOf<LutLibrary.Entry?>(null) }
    var filterPreviewOpen by remember { mutableStateOf(false) }
    val bottomClearance = ui.feice.mochi.navigation.MochiTabScaffoldDefaults.contentBottomPadding()
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottomClearance + 24.dp)
    ) {
        item("builtinFilter") {
            val selected = CuratedFilters.byId(values.filterId)
            PrefSection("内置滤镜") {
                PrefLine(
                    Icons.Outlined.Tune,
                    "风格滤镜",
                    selected?.let { "${it.name} · ${values.filterStrength}% · 预览 4 张样片" }
                        ?: "未应用 · 预览 4 张样片",
                ) { filterPreviewOpen = true }
            }
        }
        item("imports") {
            PrefSection {
                if (busy) {
                    PrefLine(Icons.Outlined.HourglassEmpty, "正在处理调色文件…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    PrefLine(Icons.Outlined.NoteAdd, "导入 LUT", "支持多选 3D .cube，单个文件最大 5 MB") {
                        pick { files.launch(arrayOf("*/*")) }
                    }
                    PrefDivider()
                    PrefLine(Icons.Outlined.CreateNewFolder, "从文件夹导入", "按一级子目录分类，内容相同的文件合并") {
                        pick { tree.launch(null) }
                    }
                    PrefDivider()
                    PrefLine(Icons.Outlined.ShowChart, "导入尼康 NP3", "提取色调曲线，替换当前本地曲线") {
                        pick { curve.launch(arrayOf("*/*")) }
                    }
                }
            }
        }
        if (values.lutId != null || values.lutName != null) {
            item("activeLut") {
                val active = entries.firstOrNull { it.id == values.lutId }
                PrefSection("当前 LUT") {
                    PrefLine(
                        Icons.Outlined.Palette, values.lutName ?: "当前调色",
                        if (active == null && !busy) "文件缺失，请重新导入或取消选择" else null,
                        trailing = { StudioIcon(Icons.Outlined.Close, "取消选择 LUT", { model.choose(null) }, !busy) }
                    )
                    if (active != null) {
                        PrefSlider("LUT 强度", values.lutStrength) { settings.exportLutStrength = it }
                    }
                }
            }
        }
        if (values.np3Name != null) {
            item("currentCurve") {
                PrefSection("尼康 NP3") {
                    PrefLine(
                        Icons.Outlined.ShowChart, values.np3Name, "本地出片仅应用色调曲线",
                        trailing = { StudioIcon(Icons.Outlined.DeleteOutline, "移除 NP3", { removeCurve = true }, !busy) }
                    )
                    PrefSlider("曲线强度", values.np3Strength) { settings.exportNp3Strength = it }
                    PreferenceCameraPreset(values.np3Name, busy)
                }
            }
        }
        if (entries.isNotEmpty()) {
            item("summary") {
                Text(
                    "LUT · " + entries.size + " 项 · " + total, Modifier.padding(start = 4.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        } else if (!busy) {
            item("empty") {
                Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                    StudioEmpty(Icons.Outlined.Palette, "还没有 LUT", "导入调色文件后，点按名称即可用于出片。")
                }
            }
        }
        groups.forEach { (category, group) ->
            item("category:$category") {
                Text(
                    category, Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge
                )
            }
            itemsIndexed(group, key = { _, entry -> entry.id }) { index, entry ->
                val top = if (index == 0) 20.dp else 0.dp
                val bottom = if (index == group.lastIndex) 20.dp else 0.dp
                val selected = values.lutId == entry.id
                Surface(
                    shape = RoundedCornerShape(top, top, bottom, bottom),
                    color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.09f) else MaterialTheme.colorScheme.surface
                ) {
                    Column {
                        if (index > 0) PrefDivider()
                        PrefLine(
                            if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.Layers,
                            entry.name, entry.size.toString() + "³ · " + PackageSelfCheck.formatBytes(entry.bytes.toLong()) +
                                if (selected) " · 已选中" else "",
                            trailing = {
                                StudioIcon(Icons.Outlined.MoreVert, "管理 " + entry.name, { rename = entry }, !busy)
                            },
                            onClick = if (busy) null else { { model.choose(if (selected) null else entry) } }
                        )
                    }
                }
            }
        }
    }
    rename?.let { entry ->
        LutActions(entry, close = { rename = null }, rename = { model.rename(entry, it) }, remove = { remove = entry })
    }
    remove?.let { entry ->
        PrefConfirm(
            "移除 LUT？", "将移除本地调色库中的「" + entry.name + "」。源文件会保留。",
            "移除", { remove = null }, destructive = true
        ) { model.delete(entry) }
    }
    if (removeCurve) {
        PrefConfirm("移除 NP3？", "将清除本机导入的预设和出片曲线。", "移除", { removeCurve = false }, destructive = true) {
            model.removeNp3()
        }
    }
    if (filterPreviewOpen) {
        PreferenceFilterPreview(
            currentId = values.filterId,
            currentStrength = values.filterStrength,
            onDismiss = { filterPreviewOpen = false },
            onApply = { id, strength ->
                settings.exportFilterId = id
                settings.exportFilterStrength = if (id == null) 0 else strength.coerceIn(0, 100)
                filterPreviewOpen = false
                context.prefNotice(if (id == null) "已关闭风格滤镜" else "已应用 ${CuratedFilters.byId(id)?.name ?: "风格滤镜"}")
            },
        )
    }
}

@Composable
private fun LutActions(entry: LutLibrary.Entry, close: () -> Unit, rename: (String) -> Unit, remove: () -> Unit) {
    var edit by remember { mutableStateOf(false) }
    if (edit) {
        PrefTextEditor("重命名 LUT", entry.name, close, save = rename)
    } else {
        AlertDialog(
            onDismissRequest = close,
            title = { Text(entry.name, maxLines = 2) },
            text = {
                Column {
                    PrefLine(Icons.Outlined.Edit, "重命名") { edit = true }
                    PrefLine(Icons.Outlined.DeleteOutline, "移除") { close(); remove() }
                }
            },
            confirmButton = { TextButton(close, Modifier.heightIn(min = 48.dp)) { Text("取消") } }
        )
    }
}
