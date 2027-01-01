package com.nikonlink.app.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.liveview.LiveViewState
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.capture.ShootingState
import com.nikonlink.app.shared.common.AppSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShootSheet(
    current: ShootPanel,
    session: ShootSession,
    live: LiveViewViewModel,
    params: CameraParamsViewModel,
    remote: RemoteShootingViewModel,
    state: ShootingState,
    feed: ShootFeed,
    title: String,
    open: (ShootPanel) -> Unit,
    close: () -> Unit,
    device: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val parent = when (current) {
        ShootPanel.Status, ShootPanel.Monitor, ShootPanel.Capture, ShootPanel.Parameters -> null
        ShootPanel.Look -> ShootPanel.Monitor
        else -> ShootPanel.Parameters
    }
    val idle = state == ShootingState.IDLE && !session.intervalActive && !session.busy
    ModalBottomSheet(
        onDismissRequest = close, sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = if (parent == null) 20.dp else 8.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (parent != null) ShootIcon(Icons.Outlined.ChevronLeft, "返回${parent.title}", { open(parent) })
                Text(current.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                ShootIcon(Icons.Outlined.Close, "关闭", close)
            }
            if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ShootNotice(session, Modifier.align(Alignment.CenterHorizontally))
            key(current) {
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (current) {
                        ShootPanel.Status -> ShootStatus(title, live, remote, params, session, feed, idle, device)
                        ShootPanel.Capture -> CaptureSettings(session, idle, close)
                        ShootPanel.Monitor -> MonitorSettings(session, live, open)
                        ShootPanel.Look -> LookSettings(session, open)
                        else -> ShootParameters(current, params, session, idle, open, close)
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
internal fun ShootOption(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    choose: () -> Unit,
) {
    val palette = MaterialTheme.colorScheme
    Surface(
        onClick = choose, enabled = enabled, shape = RoundedCornerShape(14.dp),
        color = if (selected) palette.primaryContainer else palette.surfaceContainer,
        contentColor = if (!enabled) palette.onSurface.copy(0.46f)
        else if (selected) palette.onPrimaryContainer else palette.onSurface,
        modifier = Modifier.heightIn(min = 48.dp)
    ) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun ShootHint(message: String) {
    Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun ShootChoices(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

@Composable
private fun ShootStatus(
    title: String,
    live: LiveViewViewModel,
    remote: RemoteShootingViewModel,
    params: CameraParamsViewModel,
    session: ShootSession,
    feed: ShootFeed,
    idle: Boolean,
    device: () -> Unit,
) {
    val info by params.cameraInfo.collectAsStateWithLifecycle()
    val shots by remote.shotCount.collectAsStateWithLifecycle()
    val battery by remote.batteryLevel.collectAsStateWithLifecycle()
    val remaining by remote.remainingShots.collectAsStateWithLifecycle()
    val streaming by live.liveViewState.collectAsStateWithLifecycle()
    Text(title, style = MaterialTheme.typography.titleMedium)
    val values = buildList {
        add(session.link.label)
        val level = info.batteryLevel.takeIf { it in 0..100 } ?: battery
        if (level in 0..100) add("电量 $level%")
        if (remaining >= 0) add("可拍 $remaining 张")
        if (info.storageFreeMb >= 0) add("可用 ${info.storageFreeMb} MB")
    }
    ShootHint(values.joinToString("  ·  "))
    if (info.lensName.isNotBlank()) ShootHint(info.lensName)
    if (streaming == LiveViewState.RUNNING) {
        val size by live.frameSize.collectAsStateWithLifecycle()
        val fps by live.fps.collectAsStateWithLifecycle()
        val latency by live.latency.collectAsStateWithLifecycle()
        val tier by live.lvTier.collectAsStateWithLifecycle()
        val stats = buildList {
            if (size.first > 0 && size.second > 0) add("${size.first} × ${size.second}")
            if (fps > 0) add("$fps 帧/秒")
            if (latency > 0) add("$latency 毫秒")
            if (tier >= 0) add("取景档位 $tier")
            if (feed.degraded) add("已降低解码分辨率")
        }
        if (stats.isNotEmpty()) Text(stats.joinToString("  ·  "), fontFamily = FontFamily.Monospace)
    }
    ShootChoices {
        ShootOption("刷新数据", false, idle, session::refresh)
        ShootOption("计数清零（$shots）", false, idle && shots > 0, remote::resetCount)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Text("机身屏幕", style = MaterialTheme.typography.titleMedium)
    ShootChoices {
        ShootOption("联动画面", session.linked, idle) { session.displayMode(useLinked = true) }
        ShootOption("遥控画面", !session.linked, idle) { session.displayMode(useLinked = false) }
    }
    ShootHint("联动时相机屏幕同步显示，部分机型录像时会暂停传回画面。遥控时机身屏幕可能熄灭。")
    ShootHint("点按画面对焦，双指缩放后可拖动画面，双击复位。照片模式长按快门对焦，松手拍摄，滑出取消。")
    OutlinedButton(onClick = device, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("管理设备")
    }
}

private fun CapturePlan.summary(mode: CaptureMode) = when (mode) {
    CaptureMode.Timer -> "$delaySeconds 秒"
    CaptureMode.Interval -> "$intervalSeconds 秒 · $count 张"
    CaptureMode.Bulb -> if (timedBulb) "$bulbSeconds 秒" else "手动收门"
    else -> ""
}

@Composable
internal fun ModeButton(session: ShootSession, idle: Boolean, open: (ShootPanel) -> Unit) {
    TextButton(onClick = { session.selectMode(session.mode, open) }, enabled = idle, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(session.mode.title, color = Color.White)
        Icon(Icons.Outlined.ExpandMore, "拍摄方式", tint = Color.White)
    }
}

@Composable
internal fun ShootModeBar(session: ShootSession, idle: Boolean, open: (ShootPanel) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            for (mode in CaptureMode.entries) {
                val selected = session.mode == mode
                Box(
                    Modifier.heightIn(min = 48.dp).widthIn(min = 52.dp).clip(CircleShape)
                        .clickable(enabled = idle) { session.selectMode(mode, open) }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        mode.title, style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) Color.White else Color(0xFFA0A6B2)
                    )
                    if (selected) {
                        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                            .size(width = 14.dp, height = 3.dp).background(ShootBlue, CircleShape))
                    }
                }
            }
        }
        val summary = session.plan.summary(session.mode)
        if (summary.isNotEmpty() && idle) {
            TextButton(onClick = { session.selectMode(session.mode, open) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(summary, color = Color(0xFFAEC6FF), fontFamily = FontFamily.Monospace)
                Icon(Icons.Outlined.ExpandMore, "调整拍摄计划", tint = Color(0xFFAEC6FF))
            }
        }
    }
}

@Composable
private fun CaptureSettings(session: ShootSession, idle: Boolean, close: () -> Unit) {
    val plan = session.plan
    var mode by rememberSaveable { mutableStateOf(session.editingMode) }
    var timer by rememberSaveable { mutableStateOf(plan.delaySeconds.toString()) }
    var interval by rememberSaveable { mutableStateOf(plan.intervalSeconds.toString()) }
    var count by rememberSaveable { mutableStateOf(plan.count.toString()) }
    var bulb by rememberSaveable { mutableStateOf(plan.bulbSeconds.toString()) }
    var timed by rememberSaveable { mutableStateOf(plan.timedBulb) }
    ShootChoices {
        CaptureMode.entries.forEach { value ->
            ShootOption(value.title, mode == value, idle) { mode = value }
        }
    }
    val valid = when (mode) {
        CaptureMode.Photo -> {
            ShootHint("点按快门自动对焦后拍摄。长按对焦，松手拍摄，滑出取消。")
            true
        }
        CaptureMode.Video -> {
            ShootHint("点击红色快门开始机身录像，再点一次停止。")
            true
        }
        CaptureMode.Timer -> {
            ShootChoices {
                for (seconds in listOf(2, 5, 10)) {
                    ShootOption("$seconds 秒", timer == seconds.toString(), idle) { timer = seconds.toString() }
                }
            }
            SecondsField("倒计时（秒）", timer) { timer = it }
            timer.positive()
        }
        CaptureMode.Interval -> {
            SecondsField("每张拍完后的等待时间（秒）", interval) { interval = it }
            SecondsField("拍摄张数", count) { count = it }
            ShootHint("首张立即拍摄。拍摄期间可随时点击停止，切换页面后任务继续。")
            interval.positive() && count.positive()
        }
        CaptureMode.Bulb -> {
            ShootChoices {
                ShootOption("手动收门", !timed, idle) { timed = false }
                ShootOption("定时收门", timed, idle) { timed = true }
            }
            if (timed) SecondsField("曝光时长（秒）", bulb) { bulb = it }
            ShootHint("建议将机身拨盘切至 M 或 S 档。曝光期间点击停止可提前收门。")
            !timed || bulb.positive()
        }
    }
    Button(
        onClick = {
            session.mode = mode
            session.plan = when (mode) {
                CaptureMode.Timer -> plan.copy(delaySeconds = timer.toInt())
                CaptureMode.Interval -> {
                    session.settings.remoteActionMode = AppSettings.ACTION_INTERVAL
                    plan.copy(intervalSeconds = interval.toInt(), count = count.toInt())
                }
                CaptureMode.Bulb -> {
                    session.settings.remoteActionMode = AppSettings.ACTION_BULB
                    if (timed) session.settings.bulbDurationSeconds = bulb.toInt()
                    plan.copy(timedBulb = timed, bulbSeconds = if (timed) bulb.toInt() else plan.bulbSeconds)
                }
                else -> plan
            }
            close()
        },
        enabled = idle && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text("确认拍摄方式") }
}

private fun String.positive() = (toIntOrNull() ?: 0) > 0

@Composable
private fun SecondsField(label: String, input: String, change: (String) -> Unit) {
    OutlinedTextField(
        value = input,
        onValueChange = { text -> if (text.all { it in '0'..'9' }) change(text) },
        label = { Text(label) },
        isError = !input.positive(),
        supportingText = if (input.positive()) null else ({ Text("请输入有效的正整数") }),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
}
