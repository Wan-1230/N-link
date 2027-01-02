package com.nikonlink.app.studio

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.camerakit.api.CameraState
import com.nikonlink.app.camera.liveview.LiveViewHostRegistry
import com.nikonlink.app.camera.liveview.LiveViewState
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.capture.ShootingState
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.usb.UsbConnectionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

internal enum class ShootPanel(val title: String) {
    Status("相机与取景"), Monitor("监看辅助"), Look("调色预览"), Capture("拍摄方式"),
    Parameters("相机参数"), Program("曝光模式"), Aperture("光圈"), Shutter("快门速度"),
    Iso("感光度"), WhiteBalance("白平衡"), Focus("对焦模式"), Metering("测光模式"),
    Presets("拍摄预设"), ManualFocus("手动跟焦")
}

@Composable
fun ShootScreen(
    live: LiveViewViewModel,
    remote: RemoteShootingViewModel,
    params: CameraParamsViewModel,
    dashboard: DashboardViewModel,
    openDevice: () -> Unit,
    fullscreen: Boolean,
    setFullscreen: (Boolean) -> Unit,
) {
    val activity = LocalContext.current.shootActivity() as? ViewModelStoreOwner
    val session = if (activity != null) viewModel<ShootSession>(activity) else viewModel<ShootSession>()
    val link = session.link
    val state by remote.shootingState.collectAsStateWithLifecycle()
    val message by remote.shootingMessage.collectAsStateWithLifecycle()
    var panel by rememberSaveable(link) { mutableStateOf<ShootPanel?>(null) }
    var activeDial by rememberSaveable(link) { mutableStateOf<ShootPanel?>(null) }
    val open: (ShootPanel) -> Unit = {
        activeDial = null
        panel = it
    }
    val openExposure: (ShootPanel) -> Unit = { target ->
        if (target == ShootPanel.Aperture || target == ShootPanel.Shutter || target == ShootPanel.Iso) {
            activeDial = if (activeDial == target) null else target
        } else {
            open(target)
        }
    }
    val device = {
        panel = null
        activeDial = null
        setFullscreen(false)
        openDevice()
    }
    BackHandler(enabled = fullscreen && panel == null && activeDial == null) { setFullscreen(false) }
    BackHandler(enabled = activeDial != null && panel == null) { activeDial = null }
    LaunchedEffect(link) {
        if (!link.ready) {
            panel = null
            activeDial = null
            if (fullscreen) setFullscreen(false)
        }
    }
    LaunchedEffect(message) {
        if (!message.isNullOrBlank()) {
            session.notice = message
            remote.consumeMessage()
        }
    }
    val notice = session.notice
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(4800)
            if (session.notice == notice) session.notice = null
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            if (link.ready) {
                ShootLifecycle(live, params, session)
                val stream by live.liveViewState.collectAsStateWithLifecycle()
                val feed = rememberShootFeed(live, session, stream == LiveViewState.RUNNING)
                val idle = !session.busy && !session.intervalActive && state == ShootingState.IDLE
                val title = shootCameraName(link, dashboard)
                val canShoot = stream != LiveViewState.STARTING
                val showParams = { open(ShootPanel.Parameters) }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 530.dp && maxWidth > maxHeight * 1.15f
                    val compact = maxHeight < 450.dp
                    val panelWidth = if (maxWidth > 760.dp) 320.dp else 252.dp
                    val settingsHeight = maxHeight * 0.32f
                    val header: @Composable () -> Unit = {
                        ShootTopBar(title, live, session, stream, idle, fullscreen, setFullscreen, open)
                    }
                    val finder: @Composable (Modifier) -> Unit = { modifier ->
                        ShootViewfinder(
                            live, session, feed, stream, idle || state == ShootingState.VIDEO_RECORDING,
                            fullscreen, modifier
                        )
                    }
                    val controls: @Composable () -> Unit = {
                        ShootControls(session, remote, state, canShoot, showParams, Modifier.fillMaxWidth())
                    }
                    val settings: @Composable () -> Unit = {
                        AnimatedVisibility(
                            visible = activeDial != null,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically(),
                        ) {
                            activeDial?.let { dialTarget ->
                                ShootInlineDetentDial(
                                    panel = dialTarget,
                                    params = params,
                                    session = session,
                                    editable = idle,
                                    onOpenFullSheet = { open(dialTarget) },
                                    onClose = { activeDial = null },
                                )
                            }
                        }
                        ShootExposureStrip(params, activeDial, openExposure)
                        ShootModeBar(session, idle, open)
                    }
                    when {
                        fullscreen -> {
                            finder(Modifier.fillMaxSize())
                            Column(
                                Modifier.align(Alignment.TopCenter).fillMaxWidth().background(
                                    Brush.verticalGradient(listOf(Color.Black.copy(0.75f), Color.Transparent))
                                ).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                            ) { header() }
                            Column(
                                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(
                                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(0.84f)))
                                ).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                                    .padding(bottom = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                CaptureProgress(session, remote, state)
                                AnimatedVisibility(
                                    visible = activeDial != null,
                                    enter = fadeIn() + expandVertically(),
                                    exit = fadeOut() + shrinkVertically(),
                                ) {
                                    activeDial?.let { dialTarget ->
                                        Box(Modifier.widthIn(max = 520.dp)) {
                                            ShootInlineDetentDial(
                                                panel = dialTarget,
                                                params = params,
                                                session = session,
                                                editable = idle,
                                                onOpenFullSheet = { open(dialTarget) },
                                                onClose = { activeDial = null },
                                            )
                                        }
                                    }
                                }
                                Box(Modifier.widthIn(max = 520.dp)) {
                                    ShootExposureStrip(params, activeDial, openExposure)
                                }
                                if (wide) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        ShootZoom(live, session)
                                        Box(Modifier.weight(1f).widthIn(max = 360.dp)) { controls() }
                                        ModeButton(session, idle, open)
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        ShootZoom(live, session)
                                        ModeButton(session, idle, open)
                                    }
                                    Box(Modifier.widthIn(max = 420.dp)) { controls() }
                                }
                            }
                        }
                        wide -> {
                            Row(Modifier.fillMaxSize()) {
                                Column(Modifier.weight(1f).fillMaxHeight()) {
                                    header()
                                    finder(Modifier.fillMaxWidth().weight(1f))
                                }
                                Column(
                                    Modifier.width(panelWidth)
                                        .fillMaxHeight().background(Color(0xFF101114)).padding(vertical = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Column(
                                        Modifier.weight(1f).verticalScroll(rememberScrollState()),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) { settings() }
                                    CaptureProgress(session, remote, state)
                                    controls()
                                }
                            }
                        }
                        else -> {
                            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                                header()
                                finder(Modifier.fillMaxWidth().weight(1f))
                                CaptureProgress(session, remote, state)
                                if (compact) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ModeButton(session, idle, open)
                                        TextButton(
                                            onClick = { open(ShootPanel.Parameters) },
                                            enabled = idle,
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Icon(Icons.Outlined.Tune, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("相机参数")
                                        }
                                    }
                                }
                                else Box(Modifier.heightIn(max = settingsHeight)) {
                                    Column(Modifier.verticalScroll(rememberScrollState())) { settings() }
                                }
                                val tabPad = ui.feice.mochi.navigation.MochiTabScaffoldDefaults.contentBottomPadding()
                                Box(Modifier.widthIn(max = 460.dp).padding(top = 4.dp, bottom = tabPad + 12.dp)) {
                                    controls()
                                }
                            }
                        }
                    }
                }
                panel?.let { current ->
                    ShootSheet(
                        current, session, live, params, remote, state, feed, title,
                        open, close = { panel = null }, device = device
                    )
                }
            } else {
                ShootOffline(dashboard, link, state, device)
            }
            if (panel == null) {
                ShootNotice(session, Modifier.align(Alignment.TopCenter).padding(top = 84.dp))
            }
        }
    }
}

private tailrec fun Context.shootActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.shootActivity()
    else -> null
}

@Composable
private fun ShootLifecycle(live: LiveViewViewModel, params: CameraParamsViewModel, session: ShootSession) {
    val owner = LocalLifecycleOwner.current
    val activity = LocalContext.current.shootActivity()
    val link = session.link
    DisposableEffect(owner, live, params, link) {
        live.attachAsHost(LiveViewHostRegistry.HOST_REMOTE)
        var attached = false
        fun stop() {
            if (!attached) return
            attached = false
            params.stopModeWatch()
            session.leave(activity?.isChangingConfigurations == true && session.link == link)
        }
        val listener = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    attached = true
                    session.enter()
                }
                Lifecycle.Event.ON_PAUSE -> session.endHold(takePhoto = false)
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(listener)
        onDispose {
            owner.lifecycle.removeObserver(listener)
            stop()
        }
    }
    LaunchedEffect(owner, live, params, link) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            live.liveViewState.first { it != LiveViewState.STARTING }
            params.startModeWatch()
            params.readAll()
        }
    }
}

@Composable
private fun shootCameraName(link: ShootLink, dashboard: DashboardViewModel): String {
    val usb by dashboard.usbDeviceInfo.collectAsStateWithLifecycle()
    val ap by dashboard.apState.collectAsStateWithLifecycle()
    return when (link) {
        ShootLink.Usb -> usb?.cameraModel
        ShootLink.AccessPoint -> (ap as? CameraState.Connected)?.deviceInfo?.model
        ShootLink.Wifi -> dashboard.sessionCameraModel()
        else -> null
    }?.takeIf { it.isNotBlank() } ?: link.label
}

@Composable
private fun ShootOffline(
    dashboard: DashboardViewModel,
    link: ShootLink,
    shooting: ShootingState,
    device: () -> Unit,
) {
    val usb by dashboard.usbState.collectAsStateWithLifecycle()
    val wireless by dashboard.connectionState.collectAsStateWithLifecycle()
    val ap by dashboard.apState.collectAsStateWithLifecycle()
    val message = when {
        shooting == ShootingState.BULB_EXPOSING -> "连接中断，请在机身结束曝光，或重连后收门。"
        shooting == ShootingState.VIDEO_RECORDING -> "连接中断，请在机身确认录像状态，或重连后停止录像。"
        link == ShootLink.Conflict -> "USB 和相机热点同时在线，请在设备页保留一个连接。"
        usb == UsbConnectionState.PERMISSION_DENIED -> "请在设备页重新连接，并允许访问 USB 相机。"
        usb == UsbConnectionState.REQUESTING_PERMISSION -> "请在系统弹窗中允许访问 USB 相机。"
        ap is CameraState.AwaitingHostConfirm -> "请在相机上确认配对，再回到设备页完成连接。"
        wireless == ConnectionState.BLE_CONNECTED -> "蓝牙已连接，请在设备页建立无线取景连接。"
        wireless == ConnectionState.WIFI_UPGRADING || ap is CameraState.Connecting ||
            usb == UsbConnectionState.CONNECTING -> "正在建立相机连接，可前往设备页查看进度。"
        else -> "在设备页完成授权，通过 USB、相机热点或局域网连接相机。"
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(54.dp), tint = Color(0xFFBBC3D5))
        Spacer(Modifier.height(20.dp))
        Text("连接相机开始拍摄", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            message, Modifier.widthIn(max = 320.dp).padding(vertical = 12.dp),
            color = Color(0xFFABB2BF), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center
        )
        Button(
            onClick = device, modifier = Modifier.padding(top = 12.dp).heightIn(min = 48.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        ) { Text("前往信息页连接") }
    }
}

@Composable
private fun ShootTopBar(
    title: String,
    live: LiveViewViewModel,
    session: ShootSession,
    stream: LiveViewState,
    idle: Boolean,
    fullscreen: Boolean,
    setFullscreen: (Boolean) -> Unit,
    open: (ShootPanel) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                .clickable { open(ShootPanel.Status) }.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.size(7.dp).background(ShootGreen, CircleShape))
            Column {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (stream == LiveViewState.RUNNING) {
                    val fps by live.fps.collectAsStateWithLifecycle()
                    if (fps > 0) Text(
                        "$fps 帧/秒", style = MaterialTheme.typography.labelSmall,
                        color = Color.LightGray, fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
        DisplayModeChip(session, idle) { session.displayMode(useLinked = it) }
        val running = stream == LiveViewState.RUNNING
        ShootIcon(
            if (running) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
            if (running) "暂停取景" else "开启取景",
            { if (running) session.pauseStream() else session.startStream() },
            enabled = idle && stream != LiveViewState.STARTING
        )
        ShootIcon(Icons.Outlined.GridOn, "监看辅助", { open(ShootPanel.Monitor) })
        ShootIcon(
            if (fullscreen) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen,
            if (fullscreen) "退出全屏" else "全屏取景", { setFullscreen(!fullscreen) }
        )
    }
}

@Composable
private fun DisplayModeChip(
    session: ShootSession,
    idle: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val linked = session.linked
    Box {
        Surface(
            onClick = { expanded = true },
            enabled = idle,
            shape = RoundedCornerShape(14.dp),
            color = Color.White.copy(alpha = 0.10f),
            contentColor = Color.White,
            modifier = Modifier.heightIn(min = 40.dp),
        ) {
            Row(
                Modifier.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    if (linked) "联动画面" else "遥控画面",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                )
                Icon(Icons.Outlined.ExpandMore, "切换监看模式", Modifier.size(16.dp))
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("联动画面（相机屏与手机同显）") },
                onClick = {
                    expanded = false
                    if (!linked) onSelect(true)
                },
                enabled = idle,
                leadingIcon = { Icon(Icons.Outlined.Devices, null) },
            )
            DropdownMenuItem(
                text = { Text("遥控画面（相机屏进入控制状态）") },
                onClick = {
                    expanded = false
                    if (linked) onSelect(false)
                },
                enabled = idle,
                leadingIcon = { Icon(Icons.Outlined.Cast, null) },
            )
        }
    }
}

@Composable
internal fun ShootNotice(session: ShootSession, modifier: Modifier = Modifier) {
    val message = session.notice
    AnimatedVisibility(visible = message != null, modifier = modifier) {
        if (message != null) {
            Surface(
                onClick = { session.notice = null },
                modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 460.dp).heightIn(min = 48.dp),
                shape = RoundedCornerShape(16.dp), color = Color(0xFF293040), contentColor = Color.White
            ) {
                Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(14.dp))
            }
        }
    }
}
