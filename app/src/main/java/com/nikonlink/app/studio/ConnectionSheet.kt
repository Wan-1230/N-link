package com.nikonlink.app.studio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camerakit.api.CameraState
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.HostRegUiState
import com.nikonlink.app.device.ble.BleConnectionState
import com.nikonlink.app.device.connect.ConnectionHintKind
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.wifi.WifiEndpoint
import com.nikonlink.app.device.wifi_sta.WifiCameraCandidate
import com.nikonlink.app.shared.common.AppSettings

private fun linkPermissions(method: LinkMethod): Array<String> = when {
    method == LinkMethod.Cable || method == LinkMethod.Ftp -> emptyArray()
    method == LinkMethod.Bluetooth && Build.VERSION.SDK_INT >= 31 ->
        arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    method != LinkMethod.Bluetooth && Build.VERSION.SDK_INT >= 33 ->
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    else -> arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
}

internal fun Context.hasLinkPermissions(method: LinkMethod): Boolean =
    linkPermissions(method).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

internal fun Context.openSystemPage(action: String, data: Uri? = null) {
    runCatching { startActivity(Intent(action, data)) }
        .onFailure { Toast.makeText(this, "请在手机系统设置中打开此项", Toast.LENGTH_SHORT).show() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectionSheet(
    method: LinkMethod,
    dashboard: DashboardViewModel,
    link: CameraLink,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var permitted by remember { mutableStateOf(context.hasLinkPermissions(method)) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var locationReady by remember { mutableStateOf(true) }
    var wifiName by remember { mutableStateOf<String?>(null) }
    val registration by dashboard.hostReg.collectAsStateWithLifecycle()
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permitted = context.hasLinkPermissions(method)
        denied = !permitted
    }
    LifecycleResumeEffect(method, permitted) {
        permitted = context.hasLinkPermissions(method)
        locationReady = Manifest.permission.ACCESS_FINE_LOCATION !in linkPermissions(method) ||
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled != false
        if (permitted && method == LinkMethod.Hotspot) wifiName = dashboard.connectedSsid()
        onPauseOrDispose {}
    }
    DisposableEffect(method) {
        if (method != LinkMethod.Hotspot && method != LinkMethod.Ftp && dashboard.apState.value is CameraState.Failed) {
            dashboard.disconnectAp()
        }
        onDispose {
            when (method) {
                LinkMethod.Bluetooth -> runCatching { dashboard.stopScan() }
                LinkMethod.Network -> dashboard.stopWifiScan()
                else -> Unit
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface,
        contentColor = colors.onSurface,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .imePadding().navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp).animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(method.iconRes), null, tint = colors.primary)
                Text(method.label, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                StudioIcon(Icons.Outlined.Close, "关闭", onDismiss)
            }
            SheetHelp(when (method) {
                LinkMethod.Hotspot -> "在相机的网络菜单中开启 Wi-Fi 接入点，手机连接相机显示的网络。系统提示无互联网时，选择保持连接。"
                LinkMethod.Network -> "让相机和手机接入同一网络。首次使用时，在相机的「连接到计算机」中创建配置文件，停在配对界面。"
                LinkMethod.Cable -> "打开相机电源，将 USB 模式设为 MTP/PTP，再用支持数据传输的线连接手机。在系统弹窗中允许访问。"
                LinkMethod.Bluetooth -> "在相机的「连接至智能设备」菜单开启配对，保持机身亮屏。蓝牙用于配对与控制，传图需要 Wi-Fi 或 USB。"
                LinkMethod.Ftp -> "手机与相机接入同一受信网络，开启接收后，将地址、端口和登录信息填入相机的 FTP 配置。"
            })
            if (method != LinkMethod.Ftp && (link.busy || !link.advice.isNullOrBlank())) {
                ConnectionNotice(link, dashboard)
            }
            when {
                method == LinkMethod.Ftp -> FtpControls(dashboard)
                link.busy -> SheetAction("取消连接", dashboard::cancelConnect)
                !permitted -> {
                    val reason = if (Manifest.permission.ACCESS_FINE_LOCATION in linkPermissions(method)) {
                        "系统需要精确位置权限才能发现附近设备。"
                    } else "连接前，请允许访问附近的设备。"
                    SheetHelp(reason)
                    SheetAction("允许访问", { request.launch(linkPermissions(method)) })
                    if (denied) {
                        TextButton(onClick = {
                            context.openSystemPage(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                        }) { Text("前往应用权限设置") }
                    }
                }
                !locationReady -> {
                    SheetHelp("当前 Android 版本需要打开系统位置服务才能发现设备。")
                    SheetAction("打开位置设置", { context.openSystemPage(Settings.ACTION_LOCATION_SOURCE_SETTINGS) })
                }
                method == LinkMethod.Cable -> SheetAction("检测 USB 相机", dashboard::connectUsb)
                method == LinkMethod.Bluetooth -> BluetoothControls(dashboard)
                method == LinkMethod.Hotspot -> HotspotControls(dashboard, wifiName)
                else -> NetworkControls(dashboard, registration)
            }
        }
    }
}

@Composable
private fun ConnectionNotice(link: CameraLink, dashboard: DashboardViewModel) {
    val colors = MaterialTheme.colorScheme
    val hint by dashboard.connectionHint.collectAsStateWithLifecycle()
    Surface(shape = MaterialTheme.shapes.medium, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(link.label, style = MaterialTheme.typography.titleMedium)
            link.advice?.takeIf { it.isNotBlank() && it != link.label }?.let { SheetHelp(it) }
            if (link.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (hint?.kind == ConnectionHintKind.PAIRING_COMPLETE) {
                TextButton(onClick = dashboard::confirmPairingComplete) { Text("已在相机上确认") }
            }
        }
    }
}

@Composable
private fun HotspotControls(dashboard: DashboardViewModel, wifiName: String?) {
    val context = LocalContext.current
    var custom by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("192.168.1.1") }
    val endpoint = WifiEndpoint.parse(if (custom) address else "192.168.1.1")
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("相机热点连接", style = MaterialTheme.typography.titleMedium)
            Text("1. 在相机网络菜单开启 Wi-Fi 接入点。", style = MaterialTheme.typography.bodyMedium)
            Text("2. 在手机 Wi-Fi 设置中连接相机显示的网络。", style = MaterialTheme.typography.bodyMedium)
            Text("3. 系统提示无互联网时，选择保持连接，再回到这里连接相机。", style = MaterialTheme.typography.bodyMedium)
        }
    }
    OutlinedButton(
        onClick = { context.openSystemPage(Settings.ACTION_WIFI_SETTINGS) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
    ) {
        Icon(Icons.Outlined.Wifi, null, Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (wifiName.isNullOrBlank() || wifiName.contains("unknown ssid", true)) "打开手机 Wi-Fi 设置" else "当前网络 · $wifiName")
    }
    AnimatedVisibility(custom) { AddressField(address, endpoint != null) { address = it } }
    SheetAction("连接相机", { endpoint?.let { dashboard.connectAp(it.host, it.port) } }, endpoint != null)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { custom = !custom }) { Text(if (custom) "使用默认地址" else "手动地址") }
    }
}

@Composable
private fun AddressField(value: String, valid: Boolean, update: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = { update(it.trim()) },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        label = { Text("相机 IP 地址") },
        placeholder = { Text("192.168.1.1:15740") },
        isError = !valid && value.isNotBlank(),
        supportingText = { Text(if (valid || value.isBlank()) "端口留空时使用 15740" else "请输入有效的 IPv4 地址和端口") },
    )
}

@Composable
private fun NetworkControls(dashboard: DashboardViewModel, registration: HostRegUiState?) {
    val scanning by dashboard.isWifiScanning.collectAsStateWithLifecycle()
    val cameras by dashboard.wifiDeviceList.collectAsStateWithLifecycle()
    val error by dashboard.wifiScanError.collectAsStateWithLifecycle()
    val stats by dashboard.wifiScanStats.collectAsStateWithLifecycle()
    val needed by dashboard.staRegisterNeeded.collectAsStateWithLifecycle()
    val registered by dashboard.staHostRegistered.collectAsStateWithLifecycle()
    var phoneHotspot by rememberSaveable { mutableStateOf(dashboard.settings.staSubMode == AppSettings.STA_MODE_PHONE_HOTSPOT) }
    var custom by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf(false) }
    val running = registration is HostRegUiState.Running
    if (running) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        SheetHelp((registration as HostRegUiState.Running).progress)
        SheetAction("取消注册", dashboard::cancelConnect)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 420.dp
        val container: @Composable (Boolean, Modifier) -> Unit = { hotspot, modifier ->
            FilterChip(
                selected = hotspot == phoneHotspot,
                enabled = !scanning,
                onClick = {
                    phoneHotspot = hotspot
                    searched = false
                    dashboard.clearHostReg()
                    dashboard.settings.staSubMode = if (hotspot) AppSettings.STA_MODE_PHONE_HOTSPOT else AppSettings.STA_MODE_SAME_WIFI
                },
                modifier = modifier,
                label = { Text(if (hotspot) "手机开热点" else "同一路由器", maxLines = 1, softWrap = false) },
            )
        }
        if (compact) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                container(false, Modifier.fillMaxWidth())
                container(true, Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                container(false, Modifier.weight(1f))
                container(true, Modifier.weight(1f))
            }
        }
    }
    if (phoneHotspot) SheetHelp("开启手机个人热点，再让相机加入这个热点。")
    when (registration) {
        is HostRegUiState.Failure -> Text(registration.message, color = MaterialTheme.colorScheme.error)
        is HostRegUiState.Success -> SheetHelp(registration.message)
        else -> Unit
    }
    if (searched) {
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (cameras.isEmpty()) {
            SheetHelp(error ?: "未发现相机。请确认网络一致，或手动填写相机显示的 IP 地址。")
            stats?.let { scan ->
                val detail = buildString {
                    append("扫描 ${scan.elapsedMs} ms · 计划 ${scan.plannedHosts} · 已探测 ${scan.probedHosts}")
                    append(" · PTP ${scan.probeOk} · TCP ${scan.probeTcpOpenNoPtp}")
                    if (scan.mdnsResponses == 0 && scan.nsdResponses == 0) append(" · 未收到发现响应")
                }
                SheetHelp(detail)
                scan.gateReason?.takeIf { it.isNotBlank() }?.let { SheetHelp("扫描停止原因 · $it") }
            }
        }
        cameras.forEach { camera ->
            StudioRow(Icons.Outlined.PhotoCamera, camera.name, "${camera.ipAddress}:${camera.port}", {
                dashboard.settings.staArchitecture = AppSettings.STA_ARCH_PTP
                dashboard.connectToWifiCamera(camera)
            })
        }
    }
    if (scanning) SheetAction("停止搜索", dashboard::stopWifiScan)
    else if (custom) {
        val endpoint = WifiEndpoint.parse(address)
        AddressField(address, endpoint != null) { address = it }
        SheetAction("连接此地址", {
            endpoint?.let {
                dashboard.settings.staArchitecture = AppSettings.STA_ARCH_PTP
                dashboard.connectToWifiCamera(WifiCameraCandidate(it.host, it.port, it.host, "manual"))
            }
        }, endpoint != null)
    } else {
        SheetAction(if (searched) "重新搜索" else "搜索相机", {
            searched = true
            dashboard.scanWifi()
        })
    }
    if (!scanning) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 420.dp
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(onClick = dashboard::registerStaHost, modifier = Modifier.fillMaxWidth()) {
                        Text(if (registered && !needed) "重新注册主机" else "首次注册主机", maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = { custom = !custom }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (custom) "自动搜索" else "手动地址", maxLines = 1, softWrap = false)
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = dashboard::registerStaHost) {
                        Text(if (registered && !needed) "重新注册主机" else "首次注册主机", maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = { custom = !custom }) { Text(if (custom) "自动搜索" else "手动地址", maxLines = 1, softWrap = false) }
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun BluetoothControls(dashboard: DashboardViewModel) {
    val context = LocalContext.current
    val state by dashboard.bluetoothState.collectAsStateWithLifecycle()
    val paired by dashboard.connectionState.collectAsStateWithLifecycle()
    val devices by dashboard.deviceList.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(false) }
    var searched by rememberSaveable { mutableStateOf(false) }
    val scanning = state == BleConnectionState.SCANNING
    LifecycleResumeEffect(Unit) {
        enabled = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)
        onPauseOrDispose {}
    }
    when {
        !enabled -> SheetAction("打开蓝牙设置", { context.openSystemPage(Settings.ACTION_BLUETOOTH_SETTINGS) })
        paired == ConnectionState.BLE_CONNECTED -> SheetAction("断开蓝牙", dashboard::disconnect)
        else -> {
            if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            devices.forEach { device ->
                StudioRow(Icons.Outlined.PhotoCamera, device.name.ifBlank { device.address }, "${device.rssi} dBm", {
                    dashboard.stopScan()
                    dashboard.connectToDevice(device.address)
                })
            }
            if (searched && !scanning && devices.isEmpty()) SheetHelp("附近没有可配对的相机。请检查配对界面并靠近机身。")
            if (scanning) SheetAction("停止搜索", dashboard::stopScan)
            else SheetAction("搜索附近相机", {
                searched = true
                dashboard.startScan()
            })
        }
    }
}

@Composable
internal fun SheetHelp(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SheetAction(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = enabled) { Text(text) }
}
