package com.nikonlink.app.studio

import android.net.Uri
import android.content.Intent
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camerakit.api.CameraState
import com.nikonlink.app.camera.gallery.TransferQueueSummary
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.params.*
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.model.FirmwareCatalog
import com.nikonlink.app.shared.privacy.KnownHandoffs

@Composable
internal fun CameraScreen(
    dashboard: DashboardViewModel,
    transfer: TransferViewModel,
    params: CameraParamsViewModel,
    onBack: () -> Unit,
) {
    val link = rememberCameraLink(dashboard, transfer)
    val camera by params.cameraInfo.collectAsStateWithLifecycle()
    val metrics by dashboard.metrics.collectAsStateWithLifecycle()
    val cable by dashboard.usbDeviceInfo.collectAsStateWithLifecycle()
    val ap by dashboard.apState.collectAsStateWithLifecycle()
    val queue by transfer.queue.collectAsStateWithLifecycle()
    val active = TransferQueueSummary.of(queue).active
    val context = LocalContext.current
    var confirmDisconnect by remember { mutableStateOf(false) }
    var register by remember { mutableStateOf(false) }
    val hotspot = (ap as? CameraState.Connected)?.deviceInfo
    val reported = hotspot?.model ?: cable?.cameraModel ?: dashboard.sessionCameraModel() ?: camera.modelName
    val model = CameraModelCatalog.official(reported) ?: reported.ifBlank { "Nikon Z" }
    val firmware = camera.firmwareVersion.ifBlank { hotspot?.deviceVersion.orEmpty() }
    val serial = camera.serialNumber.ifBlank { hotspot?.serialNumber ?: cable?.serialNumber.orEmpty() }
    LaunchedEffect(link.online, link.method) {
        if (link.online) params.readAll()
    }
    Column(
        Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 660.dp).fillMaxWidth(),
    ) {
        BackHeader("相机详情", onBack)
        if (!link.online) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                StudioEmpty(Icons.Outlined.LinkOff, link.label, link.advice ?: "请检查相机电源与网络。", "返回设备", onBack)
                if (link.busy) OutlinedButton(onClick = dashboard::cancelConnect) { Text("取消连接") }
            }
            return@Column
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(model, style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(8.dp))
            SheetHelp(listOfNotNull(
                link.label,
                metrics.wifiFrequencyMhz.takeIf { it > 0 && link.method != LinkMethod.Cable }?.let { "$it MHz" },
                metrics.connectionDuration.takeIf { it > 0 }?.let { "已连接 ${it / 60000} 分钟" },
            ).joinToString(" · "))
            SectionLabel("机身与镜头")
            StudioGroup {
                StudioRow(Icons.Outlined.BatteryStd, "电量", camera.batteryLevel.takeIf { it in 0..100 }?.let { "$it%" } ?: "等待读取")
                StudioRow(Icons.Outlined.SdCard, camera.storageDescription.ifBlank { "存储卡" }, storageText(camera))
                StudioRow(Icons.Outlined.Camera, "镜头", camera.lensName.ifBlank { "未读取到镜头信息" })
                StudioRow(Icons.Outlined.Tag, "序列号", serial.ifBlank { "当前通道未返回" })
                StudioRow(Icons.Outlined.SystemUpdate, "固件与官方下载", firmwareText(reported, firmware), {
                    context.openSystemPage(Intent.ACTION_VIEW, Uri.parse(FirmwareCatalog.OFFICIAL_URL))
                })
            }
            SectionLabel("快门记录")
            ShutterInfo(camera, params)
            if (hotspot != null) {
                SectionLabel("相机热点")
                StudioGroup {
                    StudioRow(Icons.Outlined.Computer, "注册为主机", "需要相机端确认", onClick = { register = true })
                }
            }
            Spacer(Modifier.height(20.dp))
            OutlinedButton(
                onClick = params::readAll, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("刷新相机信息") }
            TextButton(
                onClick = { confirmDisconnect = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("断开连接", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (register) {
        AlertDialog(
            onDismissRequest = { register = false },
            title = { Text("注册当前手机？") },
            text = { Text("相机会记录这台主机。请在机身上确认注册，过程中保持连接。") },
            confirmButton = {
                TextButton(onClick = { register = false; dashboard.pairAp() }) { Text("开始注册") }
            },
            dismissButton = { TextButton(onClick = { register = false }) { Text("取消") } },
        )
    }
    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text("断开与 $model 的连接？") },
            text = { Text(if (active > 0) "队列里还有 $active 项待传输。断开会暂停这些任务。" else "再次使用时可以从设备页重新连接。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisconnect = false
                    if (active > 0) transfer.pauseTransfer()
                    when (link.method) {
                        LinkMethod.Cable -> dashboard.disconnectUsb()
                        LinkMethod.Hotspot -> dashboard.disconnectAp()
                        else -> dashboard.disconnect()
                    }
                    onBack()
                }) { Text("断开", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("保持连接") } },
        )
    }
}

@Composable
private fun storageText(camera: CameraInfo): String {
    val context = LocalContext.current
    if (camera.storageFreeMb < 0 || camera.storageTotalMb <= 0) return "未读取到容量"
    fun format(value: Long) = Formatter.formatShortFileSize(context, value * 1024 * 1024)
    return "可用 ${format(camera.storageFreeMb)} / ${format(camera.storageTotalMb)}"
}

private fun firmwareText(model: String, version: String): String {
    val label = when (val check = FirmwareCatalog.check(model, version)) {
        is FirmwareCatalog.Result.UpdateAvailable -> "当前 $version · 清单有新版 ${check.entry.latestVersion}"
        is FirmwareCatalog.Result.NotOlderThanCatalog -> "当前 $version · 清单 ${check.entry.latestVersion}"
        is FirmwareCatalog.Result.UnknownModel -> "当前 $version · 机型未收录"
        is FirmwareCatalog.Result.NoVersion -> "未读取到固件版本"
    }
    return "$label\n${FirmwareCatalog.NOTE}"
}

@Composable
private fun ShutterInfo(camera: CameraInfo, params: CameraParamsViewModel) {
    var consent by remember { mutableStateOf(false) }
    val consentRequired = camera.shutterFailReason == ShutterFailReason.CONSENT_REQUIRED
    val detail = when {
        camera.shutterQueryState == ShutterCountState.QUERYING -> "正在读取样张"
        camera.shutterCount >= 0 -> {
            val count = camera.shutterCountRange?.let { "${it.first}–${it.last}" } ?: camera.shutterCount.toString()
            val origin = if (camera.shutterCountSource == ShutterCountSource.CLOUD) "云端解析" else "本机解析"
            val verified = if (camera.shutterVerified) "已校验" else "仅供参考"
            "$count 次 · $origin · $verified"
        }
        consentRequired -> "本机解析失败，可选择云端解析"
        camera.shutterFailReason == ShutterFailReason.NO_MEDIA -> "请先在相机中拍摄一张照片"
        camera.shutterFailReason == ShutterFailReason.READ_FAILED -> "读取失败，请检查连接"
        camera.shutterFailReason == ShutterFailReason.PARSE_FAILED -> "样张未能解析"
        else -> "等待查询"
    }
    StudioGroup {
        StudioRow(Icons.Outlined.ShutterSpeed, "累计快门次数", detail)
        if (camera.shutterMechanicalCount >= 0) StudioRow(Icons.Outlined.Camera, "机械快门", "${camera.shutterMechanicalCount} 次")
        if (camera.shutterQueryState != ShutterCountState.QUERYING) {
            Row(Modifier.padding(horizontal = 10.dp)) {
                TextButton(onClick = params::retryShutterCountQuery) { Text("重新查询") }
                if (consentRequired) TextButton(onClick = { consent = true }) { Text("了解云端解析") }
            }
        }
    }
    if (consent) {
        val handoff = KnownHandoffs.ShutterCloudAnalysis
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("允许云端解析快门次数？") },
            text = { Text("本机解析失败时，会向${handoff.recipient}上传${handoff.payload}。每次查询最多一份，授权后可在设置中关闭。") },
            confirmButton = { TextButton(onClick = { consent = false; params.grantShutterCloudConsentAndRetry() }) { Text("允许并查询") } },
            dismissButton = { TextButton(onClick = { consent = false }) { Text("仅本机解析") } },
        )
    }
}
