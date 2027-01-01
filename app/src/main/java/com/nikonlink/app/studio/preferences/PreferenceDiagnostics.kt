package com.nikonlink.app.studio

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.device.connect.PreflightGate
import com.nikonlink.app.shared.common.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PreferenceDiagnostics(services: StudioPreferenceServices, values: PreferenceSnapshot) {
    val context = LocalContext.current
    val revision = rememberPrefResume()
    val saving by services.saving.collectAsStateWithLifecycle()
    var channel by rememberSaveable { mutableStateOf(PreflightGate.CHANNEL_WIFI) }
    var inspect by rememberSaveable { mutableStateOf<PreferenceReport?>(null) }
    var confirm by rememberSaveable { mutableStateOf<PreferenceReport?>(null) }
    var pending by rememberSaveable { mutableStateOf<PreferenceReport?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var checks by remember { mutableStateOf<List<PreflightGate.Item>?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val report = pending
        pending = null
        if (uri != null && report != null) services.saveReport(report, uri)
    }
    LaunchedEffect(revision, channel, values.network, refresh) {
        checks = null
        checks = withContext(Dispatchers.IO) {
            runCatching {
                services.preflight.checkAll(
                    channel, hotspotMode = channel == PreflightGate.CHANNEL_WIFI && values.network == AppSettings.STA_MODE_PHONE_HOTSPOT
                )
            }.getOrDefault(emptyList())
        }
    }
    PrefSection("连接自检") {
        PrefChoice(
            Icons.Outlined.Cable, "检查通道", channel,
            listOf(PreflightGate.CHANNEL_WIFI to "无线网络", PreflightGate.CHANNEL_USB to "USB", PreflightGate.CHANNEL_BLE to "蓝牙")
        ) { channel = it }
        PrefDivider()
        when {
            checks == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
            checks.isNullOrEmpty() -> PrefLine(Icons.Outlined.Refresh, "读取状态失败，点按重试") { refresh++ }
            else -> {
                val items = checks.orEmpty()
                val issues = items.filter { !it.ok }
                PrefLine(
                    Icons.Outlined.Refresh, "重新检查",
                    "通过 " + items.count { it.ok } + " 项 · 需处理 " + issues.count { it.blocking } + " 项 · 提醒 " + issues.count { !it.blocking } + " 项"
                ) { refresh++ }
                issues.forEach { item ->
                    PrefDivider()
                    val action: (() -> Unit)? = item.settingsIntent?.let { intent ->
                        { context.prefLaunch(intent); Unit }
                    }
                    PrefLine(
                        if (item.blocking) Icons.Outlined.ErrorOutline else Icons.Outlined.Info,
                        if (item.blocking) "需处理" else "提醒",
                        item.surfaceText(), onClick = action
                    )
                }
            }
        }
    }
    PrefSection("本地诊断") {
        PrefLine(Icons.Outlined.Troubleshoot, "诊断摘要", "从本机事件记录分析连接与传输问题") { inspect = PreferenceReport.SUMMARY }
        PrefDivider()
        PrefLine(Icons.Outlined.QueryStats, "运行指标", "本次启动以来的连接、传输与监看统计") { inspect = PreferenceReport.METRICS }
        PrefDivider()
        PrefLine(Icons.Outlined.CenterFocusStrong, "监看与对焦记录") { inspect = PreferenceReport.EVIDENCE }
    }
    PrefSection("日志导出") {
        if (saving) {
            PrefLine(Icons.Outlined.Save, "正在保存…")
        } else {
            PrefLine(Icons.Outlined.Description, "保存完整诊断日志", "含局域网地址、媒体文件名及保存路径") { confirm = PreferenceReport.LOGS }
        }
    }
    inspect?.let { type ->
        var report by remember(type) { mutableStateOf<String?>(null) }
        LaunchedEffect(type, services) {
            report = runCatching { services.report(type) }.getOrNull().orEmpty()
        }
        AlertDialog(
            onDismissRequest = { inspect = null },
            title = { Text(type.title) },
            text = {
                SelectionContainer {
                    Text(
                        report?.ifBlank { "当前没有可展示的记录" } ?: "正在整理记录…",
                        modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            dismissButton = { TextButton({ inspect = null }, Modifier.heightIn(min = 48.dp)) { Text("关闭") } },
            confirmButton = {
                TextButton(
                    onClick = { inspect = null; confirm = type }, enabled = !saving && !report.isNullOrBlank(),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("保存到文件") }
            }
        )
    }
    confirm?.let { type ->
        val message = if (type == PreferenceReport.LOGS) {
            "请选择可信位置保存。选择云盘会将文件交给相应服务。\n\n" + services.disclosure()
        } else "将导出「" + type.title + "」到你指定的位置。选择云盘会将记录交给相应服务。"
        PrefConfirm("确认导出？", message, "选择保存位置", { confirm = null }) {
            pending = type
            runCatching { save.launch("N-Link_" + type.title + ".txt") }.onFailure {
                pending = null
                context.prefNotice("系统文件选择器不可用")
            }
        }
    }
}
