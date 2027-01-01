package com.nikonlink.app.studio

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.ftp.FtpPushServer
import com.nikonlink.app.shared.common.AppSettings

@Composable
internal fun FtpControls(dashboard: DashboardViewModel) {
    val state by dashboard.ftpState.collectAsStateWithLifecycle()
    val received by dashboard.ftpReceived.collectAsStateWithLifecycle()
    val clients by dashboard.ftpClients.collectAsStateWithLifecycle()
    var showPassword by remember { mutableStateOf(false) }
    var stopDialog by remember { mutableStateOf(false) }
    val listening = state as? FtpPushServer.State.Listening
    if (listening != null) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (clients == 0) "正在等待相机推送" else "已连接 $clients 台设备", style = MaterialTheme.typography.titleMedium)
                SelectionContainer {
                    Column {
                        Text("${listening.host}:${listening.port}", fontFamily = FontFamily.Monospace)
                        Text("用户名  ${listening.user}")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (showPassword) "密码  ${listening.pass}" else "密码  ••••••", Modifier.weight(1f))
                    StudioIcon(
                        if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        if (showPassword) "隐藏密码" else "查看密码",
                        { showPassword = !showPassword },
                    )
                }
            }
        }
        SheetAction("停止接收", {
            if (clients > 0) stopDialog = true else dashboard.stopFtpServer()
        })
    } else {
        (state as? FtpPushServer.State.Failed)?.let { Text(it.message, color = MaterialTheme.colorScheme.error) }
        SheetHelp("FTP 使用明文传输。关闭面板后仍会接收，完成后可在这里停止。")
        SheetAction("开启接收", {
            showPassword = false
            dashboard.settings.staArchitecture = AppSettings.STA_ARCH_FTP
            dashboard.startFtpServer()
        })
    }
    if (received.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最近收到", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = dashboard::clearFtpHistory) { Text("清空记录") }
        }
        received.forEach { file ->
            StudioRow(
                if (file.savedPath != null) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                file.name,
                listOf(dashboard.formatFtpTime(file.at), dashboard.formatFtpBytes(file.bytes), file.savedPath ?: "保存失败").joinToString(" · "),
            )
        }
    }
    if (stopDialog) {
        AlertDialog(
            onDismissRequest = { stopDialog = false },
            title = { Text("停止接收？") },
            text = { Text("当前有 $clients 台设备连接，正在接收的文件可能中断。") },
            confirmButton = {
                TextButton(onClick = { dashboard.stopFtpServer(); stopDialog = false }) { Text("停止") }
            },
            dismissButton = { TextButton(onClick = { stopDialog = false }) { Text("继续接收") } },
        )
    }
}
