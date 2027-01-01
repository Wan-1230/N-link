package com.nikonlink.app.studio

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.TransferQueueSummary
import com.nikonlink.app.camera.gallery.TransferState
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.ftp.FtpPushServer
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.wifi.WifiEndpoint

internal val LinkMethod.iconRes: Int get() = when (this) {
    LinkMethod.Hotspot -> R.drawable.ic_wifi_ap
    LinkMethod.Network -> R.drawable.ic_wifi_sta
    LinkMethod.Cable -> R.drawable.ic_usb
    LinkMethod.Bluetooth -> R.drawable.ic_wifi_sta
    LinkMethod.Ftp -> R.drawable.ic_download
}

@Composable
internal fun rememberCameraLink(dashboard: DashboardViewModel, transfer: TransferViewModel): CameraLink {
    val ready by transfer.cameraReady.collectAsStateWithLifecycle()
    val connection by dashboard.connectionState.collectAsStateWithLifecycle()
    val status by dashboard.statusMessage.collectAsStateWithLifecycle()
    val usb by dashboard.usbState.collectAsStateWithLifecycle()
    val usbError by dashboard.usbErrorMessage.collectAsStateWithLifecycle()
    val ap by dashboard.apState.collectAsStateWithLifecycle()
    val hint by dashboard.connectionHint.collectAsStateWithLifecycle()
    return cameraLink(ready, connection, usb, ap, status, usbError, hint?.message)
}

@Composable
internal fun DeviceScreen(
    dashboard: DashboardViewModel,
    transfer: TransferViewModel,
    params: CameraParamsViewModel,
    openAlbum: () -> Unit,
    openShoot: () -> Unit,
    openQueue: () -> Unit,
    openDetail: () -> Unit,
) {
    val context = LocalContext.current
    val link = rememberCameraLink(dashboard, transfer)
    val recent by dashboard.recentDevices.collectAsStateWithLifecycle()
    val usb by dashboard.usbDeviceInfo.collectAsStateWithLifecycle()
    val camera by params.cameraInfo.collectAsStateWithLifecycle()
    val ftp by dashboard.ftpState.collectAsStateWithLifecycle()
    val shootingName = remember(link, camera.modelName, usb) {
        val raw = when (link.method) {
            LinkMethod.Cable -> usb?.cameraModel
            LinkMethod.Hotspot -> dashboard.apCameraModel()
            else -> dashboard.sessionCameraModel()
        }
        CameraModelCatalog.official(raw) ?: raw?.takeIf { it.isNotBlank() }
            ?: CameraModelCatalog.official(camera.modelName) ?: "Nikon Z"
    }
    var sheet by rememberSaveable { mutableStateOf<LinkMethod?>(null) }
    val openMethod: (LinkMethod) -> Unit = { sheet = it }
    val connected = link.online
    LaunchedEffect(connected, link.method) {
        if (connected && sheet != LinkMethod.Ftp) sheet = null
    }

    val cameraPane = @Composable {
        MotionReveal(index = 0) {
            CameraHero(
                link, if (connected) shootingName else "Nikon Z 系列",
                onAction = when {
                    connected -> openDetail
                    link.busy -> dashboard::cancelConnect
                    else -> { { openMethod(link.method?.takeUnless { it == LinkMethod.Bluetooth } ?: LinkMethod.Hotspot) } }
                },
            )
        }
        if (!link.advice.isNullOrBlank()) {
            MotionReveal(index = 1, modifier = Modifier.padding(top = 12.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.Info, null, Modifier.size(20.dp))
                        Text(link.advice, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        if (connected) MotionReveal(index = 2) { ConnectedCameraSummary(link, camera) }
    }
    val content = @Composable {
        if (connected) {
            MotionReveal(index = 3) {
                SectionLabel("快捷操作")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CameraAction(Modifier.weight(1f), Icons.Outlined.PhotoLibrary, "查看照片", openAlbum)
                    CameraAction(Modifier.weight(1f), Icons.Outlined.CenterFocusStrong, "遥控拍摄", openShoot)
                }
            }
            Spacer(Modifier.height(16.dp))
            MotionReveal(index = 4) {
                SectionLabel("文件传输")
                StudioGroup {
                    val queue by transfer.queue.collectAsStateWithLifecycle()
                    val transferState by transfer.transferState.collectAsStateWithLifecycle()
                    val summary = remember(queue) { TransferQueueSummary.of(queue) }
                    val queueDetail = when {
                        summary.downloading > 0 -> "正在传输 · 剩余 ${summary.active} 项"
                        summary.failed > 0 -> "${summary.failed} 项失败 · 点击重试"
                        summary.active > 0 -> "${summary.active} 项待传输"
                        else -> "暂无待处理任务"
                    }
                    StudioRow(Icons.Outlined.FileDownload, "传输队列", queueDetail, openQueue)
                    DeviceDivider()
                    FtpRow(ftp, openMethod)
                }
            }
        } else {
            MotionReveal(index = 3) {
                SectionLabel("连接方式")
                StudioGroup {
                    DeviceMethodRow(LinkMethod.Hotspot, "手机加入相机创建的 Wi-Fi", openMethod)
                    DeviceDivider()
                    DeviceMethodRow(LinkMethod.Cable, "通过数据线连接，适合大文件", openMethod)
                    DeviceDivider()
                    DeviceMethodRow(LinkMethod.Network, "使用路由器或手机热点", openMethod)
                    DeviceDivider()
                    DeviceMethodRow(LinkMethod.Bluetooth, "搜索附近的相机并配对", openMethod)
                    DeviceDivider()
                    FtpRow(ftp, openMethod)
                }
            }
            if (recent.isNotEmpty()) {
                MotionReveal(index = 4) {
                    SectionLabel("最近连接")
                    StudioGroup {
                        recent.take(4).forEachIndexed { index, device ->
                            if (index > 0) DeviceDivider()
                            val network = WifiEndpoint.parse(device.address) != null
                            StudioRow(
                                if (network) Icons.Outlined.Wifi else Icons.Outlined.Bluetooth,
                                CameraModelCatalog.official(device.cameraModel) ?: device.deviceName,
                                device.address,
                                onClick = {
                                    val method = if (network) LinkMethod.Network else LinkMethod.Bluetooth
                                    if (!link.busy && context.hasLinkPermissions(method)) {
                                        if (dashboard.apState.value is com.camerakit.api.CameraState.Failed) dashboard.disconnectAp()
                                        dashboard.connectToRecentDevice(device)
                                    } else openMethod(method)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val expanded = maxWidth >= 680.dp
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = 1040.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
        ) {
            BrandBar(transfer, openQueue)
            if (expanded) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(Modifier.weight(1f)) { cameraPane() }
                    Column(Modifier.weight(1f)) { content() }
                }
            } else {
                cameraPane()
                content()
            }
        }
    }
    sheet?.let { method ->
        ConnectionSheet(method, dashboard, link, onDismiss = { sheet = null })
    }
}

@Composable
private fun BrandBar(transfer: TransferViewModel, openQueue: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 76.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = "N-Link",
            modifier = Modifier.size(31.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            "N-Link", Modifier.padding(start = 9.dp).semantics { heading() },
            style = MaterialTheme.typography.headlineMedium, letterSpacing = (-1).sp, fontWeight = FontWeight.ExtraBold,
        )
        Spacer(Modifier.weight(1f))
        QueueButton(transfer, openQueue)
    }
}

@Composable
private fun QueueButton(transfer: TransferViewModel, openQueue: () -> Unit) {
    val queue by transfer.queue.collectAsStateWithLifecycle()
    val state by transfer.transferState.collectAsStateWithLifecycle()
    val summary = TransferQueueSummary.of(queue)
    val label = summary.pillText(state is TransferState.Paused)
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = openQueue)
            .heightIn(min = 48.dp).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (label != null && !summary.allDone) {
            Text(
                label, Modifier.padding(horizontal = 8.dp), color = if (summary.failed > 0) colors.error else colors.primary,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Box(Modifier.size(40.dp).background(colors.surface, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.FileDownload, "传输队列", Modifier.size(22.dp))
            val download = state as? TransferState.Downloading
            if (download != null && download.total > 0) {
                CircularProgressIndicator(
                    progress = { (download.received.toFloat() / download.total).coerceIn(0f, 1f) },
                    modifier = Modifier.size(40.dp), strokeWidth = 2.dp,
                )
            }
        }
    }
}

@Composable
private fun CameraHero(link: CameraLink, name: String, onAction: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Color(0xFF101113)),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.66f)) {
            AsyncImage(
                model = R.drawable.studio_camera,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to Color.Black.copy(alpha = 0.25f),
                0.32f to Color.Transparent,
                0.75f to Color.Transparent,
                1f to Color(0xFF101113),
            )))
            Row(
                Modifier.padding(14.dp).background(Color(0xA613151A), CircleShape)
                    .padding(horizontal = 11.dp, vertical = 7.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (link.busy) CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp, color = Color.White)
                else MotionStatusDot(link.online, false, Modifier.size(8.dp))
                AnimatedContent(link.label, label = "连接状态") { status ->
                    Text(status, color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 4.dp, bottom = 16.dp)
        ) {
            val compact = maxWidth < 360.dp
            val actionLabel = when {
                link.online -> "相机详情"
                link.busy -> "取消连接"
                link.method == LinkMethod.Cable -> "检查 USB"
                else -> "连接相机"
            }
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(name, color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Button(
                        onClick = onAction,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (link.busy) Color(0xFF36383C) else StudioGold, contentColor = Color(0xFF2B2200)),
                        contentPadding = PaddingValues(horizontal = 17.dp, vertical = 10.dp),
                    ) {
                        Text(actionLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(6.dp))
                        Icon(if (link.busy) Icons.Outlined.Close else Icons.Outlined.ArrowOutward, null, Modifier.size(17.dp))
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Button(
                        onClick = onAction,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (link.busy) Color(0xFF36383C) else StudioGold, contentColor = Color(0xFF2B2200)),
                        contentPadding = PaddingValues(horizontal = 17.dp, vertical = 10.dp),
                    ) {
                        Text(actionLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(6.dp))
                        Icon(if (link.busy) Icons.Outlined.Close else Icons.Outlined.ArrowOutward, null, Modifier.size(17.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraAction(modifier: Modifier, icon: ImageVector, text: String, onClick: () -> Unit) {
    MotionPressSurface(modifier = modifier, onClick = onClick, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
            Text(text, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ConnectedCameraSummary(link: CameraLink, info: com.nikonlink.app.camera.params.CameraInfo) {
    val colors = MaterialTheme.colorScheme
    val method = link.method?.label ?: "相机链路"
    val battery = info.batteryLevel.takeIf { it in 0..100 }?.let { "$it%" } ?: "未知"
    val storage = when {
        info.storageFreeMb < 0L -> "未知"
        info.storageTotalMb > 0L -> "${formatStorage(info.storageFreeMb)} 可用"
        else -> formatStorage(info.storageFreeMb)
    }
    val lens = info.lensName.takeIf(String::isNotBlank) ?: "未读取镜头"
    val shutter = when {
        info.shutterQueryState == com.nikonlink.app.camera.params.ShutterCountState.QUERYING -> "读取中"
        info.shutterCount >= 0 -> {
            val count = info.shutterCountRange?.let { "${it.first}–${it.last}" } ?: info.shutterCount.toString()
            "$count 次"
        }
        info.shutterFailReason == com.nikonlink.app.camera.params.ShutterFailReason.NO_MEDIA -> "暂无样张"
        else -> "未读取"
    }
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp)
            .clip(MaterialTheme.shapes.large)
            .background(colors.surfaceContainerLow)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MotionStatusDot(online = true, busy = false, modifier = Modifier.size(8.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("当前相机", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("$method · ${link.label}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Text("已连接", style = MaterialTheme.typography.labelMedium, color = colors.tertiary)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 380.dp
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CameraInfoTile(Modifier.fillMaxWidth(), Icons.Outlined.BatteryFull, "电量", battery)
                    CameraInfoTile(Modifier.fillMaxWidth(), Icons.Outlined.SdCard, "存储", storage)
                    CameraInfoTile(Modifier.fillMaxWidth(), Icons.Outlined.LensBlur, "镜头", lens)
                    CameraInfoTile(Modifier.fillMaxWidth(), Icons.Outlined.ShutterSpeed, "快门", shutter)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CameraInfoTile(Modifier.weight(1f), Icons.Outlined.BatteryFull, "电量", battery)
                        CameraInfoTile(Modifier.weight(1f), Icons.Outlined.SdCard, "存储", storage)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CameraInfoTile(Modifier.weight(1f), Icons.Outlined.LensBlur, "镜头", lens)
                        CameraInfoTile(Modifier.weight(1f), Icons.Outlined.ShutterSpeed, "快门", shutter)
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraInfoTile(modifier: Modifier, icon: ImageVector, title: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier, color = colors.surface, shape = MaterialTheme.shapes.medium) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(icon, null, Modifier.size(19.dp), tint = colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(title, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun formatStorage(mb: Long): String = when {
    mb >= 1024L -> String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
    mb >= 0L -> "$mb MB"
    else -> "未知"
}

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text, Modifier.padding(top = 22.dp, bottom = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, fontSize = 17.sp, fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun FtpRow(state: FtpPushServer.State, select: (LinkMethod) -> Unit) {
    DeviceMethodRow(
        LinkMethod.Ftp,
        if (state is FtpPushServer.State.Listening) "接收中 · ${state.host}:${state.port}" else "由相机主动推送照片到手机",
        select,
    )
}

@Composable
private fun DeviceMethodRow(method: LinkMethod, summary: String, select: (LinkMethod) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { select(method) }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(42.dp).background(colors.surfaceContainerLow, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
            Icon(painterResource(method.iconRes), null, Modifier.size(23.dp), tint = colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(method.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.outline)
    }
}

@Composable
private fun DeviceDivider() {
    HorizontalDivider(Modifier.padding(start = 72.dp, end = 16.dp), thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
}
