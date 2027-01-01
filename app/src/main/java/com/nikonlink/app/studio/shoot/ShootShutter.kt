package com.nikonlink.app.studio

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.capture.ShootingState
import java.util.Locale

internal val ShootGreen = Color(0xFF49F99E)
internal val ShootBlue = Color(0xFF245BFF)
private val RecordRed = Color(0xFFFF413B)

private suspend fun AwaitPointerEventScope.waitForShutterRelease(): Boolean {
    val center = Offset(size.width / 2f, size.height / 2f)
    val radius = minOf(size.width, size.height) / 2f
    while (true) {
        val touch = awaitPointerEvent().changes.singleOrNull() ?: return false
        if (touch.isConsumed || (touch.position - center).getDistance() > radius) return false
        touch.consume()
        if (!touch.pressed) return true
    }
}

@Composable
internal fun ShootShutter(
    session: ShootSession,
    remote: RemoteShootingViewModel,
    shooting: ShootingState,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val stop = session.intervalActive || shooting == ShootingState.TIMER_COUNTDOWN ||
        shooting == ShootingState.INTERVAL_SHOOTING || shooting == ShootingState.BULB_EXPOSING ||
        shooting == ShootingState.VIDEO_RECORDING
    val mode = session.mode
    val recording = mode == CaptureMode.Video || shooting == ShootingState.VIDEO_RECORDING
    val holdAllowed = !stop && mode == CaptureMode.Photo && shooting == ShootingState.IDLE
    val label = when {
        session.intervalActive || shooting == ShootingState.INTERVAL_SHOOTING -> "停止间隔拍摄"
        shooting == ShootingState.TIMER_COUNTDOWN -> "取消倒计时"
        shooting == ShootingState.BULB_EXPOSING -> "结束曝光"
        shooting == ShootingState.VIDEO_RECORDING -> "停止录像"
        else -> when (mode) {
            CaptureMode.Photo -> "拍照，长按对焦，松手拍摄，滑出取消"
            CaptureMode.Video -> "开始录像"
            CaptureMode.Timer -> "开始倒计时"
            CaptureMode.Interval -> "开始间隔拍摄"
            CaptureMode.Bulb -> "开始曝光"
        }
    }
    val haptic = LocalHapticFeedback.current
    var pressing by remember { mutableStateOf(false) }
    val interactive = enabled || session.shutterHeld
    val scale by animateFloatAsState(if (pressing) 0.88f else 1f, label = "按压快门")
    val ring by animateColorAsState(
        if (session.shutterHeld && pressing) ShootGreen else Color.White, label = "对焦提示"
    )
    val fill by animateColorAsState(if (recording || stop) RecordRed else Color.White, label = "拍摄类型")
    val fire = { session.shutter(remote) }
    Box(
        modifier.size(76.dp)
            .alpha(if (interactive) 1f else 0.48f)
            .semantics {
                role = Role.Button
                contentDescription = label
                if (!enabled) disabled()
                onClick {
                    if (enabled) fire()
                    enabled
                }
            }
            .onKeyEvent { event ->
                val activate = event.key == Key.Enter || event.key == Key.DirectionCenter || event.key == Key.Spacebar
                if (activate && enabled && event.type == KeyEventType.KeyUp) fire()
                activate
            }
            .focusable(enabled)
            .pointerInput(session, remote, mode, interactive, stop, holdAllowed) {
                if (!interactive) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val center = Offset(size.width / 2f, size.height / 2f)
                    if ((down.position - center).getDistance() > minOf(size.width, size.height) / 2f) {
                        return@awaitEachGesture
                    }
                    down.consume()
                    pressing = true
                    var held = false
                    try {
                        // 唯一的触摸触发点。任何时刻滑出、第二指按下或系统取消都作废本次手势。
                        val first = if (holdAllowed) {
                            withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                waitForShutterRelease()
                            }
                        } else waitForShutterRelease()
                        when (first) {
                            true -> fire()
                            false -> Unit
                            null -> {
                                held = true
                                session.beginHold()
                                if (session.shutterHeld) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val inside = waitForShutterRelease()
                                    session.endHold(takePhoto = inside)
                                }
                            }
                        }
                    } finally {
                        if (held) session.endHold(takePhoto = false)
                        pressing = false
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.matchParentSize().background(ring, CircleShape))
        Box(Modifier.size(69.dp).background(Color.Black, CircleShape))
        Box(
            Modifier.size(if (stop) 32.dp else 61.dp).scale(scale)
                .background(fill, if (stop) RoundedCornerShape(8.dp) else CircleShape)
        )
        if (session.busy && !session.shutterHeld) {
            CircularProgressIndicator(Modifier.size(28.dp), color = ShootBlue, strokeWidth = 2.dp)
        }
    }
}

@Composable
internal fun ShootControls(
    session: ShootSession,
    remote: RemoteShootingViewModel,
    state: ShootingState,
    canShoot: Boolean,
    openParams: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val idle = state == ShootingState.IDLE && !session.intervalActive && !session.busy
    val canStop = session.intervalActive || state == ShootingState.INTERVAL_SHOOTING ||
        state == ShootingState.TIMER_COUNTDOWN || state == ShootingState.BULB_EXPOSING ||
        state == ShootingState.VIDEO_RECORDING
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
        FilledTonalIconButton(
            onClick = session::halfPress,
            enabled = idle,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = Color.White.copy(0.13f), contentColor = Color.White,
                disabledContentColor = Color.White.copy(0.38f)
            ),
            modifier = Modifier.size(52.dp)
        ) {
            Icon(Icons.Outlined.CenterFocusStrong, "半按对焦")
        }
        ShootShutter(session, remote, state, enabled = !session.busy && (canStop || idle && canShoot))
        FilledTonalIconButton(
            onClick = openParams,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = Color.White.copy(0.13f), contentColor = Color.White
            ),
            modifier = Modifier.size(52.dp)
        ) {
            Icon(Icons.Outlined.Tune, "相机参数")
        }
    }
}

@Composable
internal fun CaptureProgress(session: ShootSession, remote: RemoteShootingViewModel, state: ShootingState) {
    val message = when {
        session.shutterHeld -> "松手拍摄 · 滑出取消"
        session.intervalActive || state == ShootingState.INTERVAL_SHOOTING -> {
            val progress by remote.intervalProgress.collectAsStateWithLifecycle()
            val failed = if (progress.failedShots > 0) " · ${progress.failedShots} 张失败" else ""
            "间隔拍摄  ${progress.completedShots} / ${progress.totalShots}$failed"
        }
        state == ShootingState.TIMER_COUNTDOWN -> {
            val seconds by remote.timerCountdown.collectAsStateWithLifecycle()
            "倒计时  $seconds 秒"
        }
        state == ShootingState.BULB_EXPOSING -> {
            val elapsed by remote.bulbExposureTime.collectAsStateWithLifecycle()
            val total by remote.bulbDurationMs.collectAsStateWithLifecycle()
            val remaining = total?.let { " / ${shootTime(it)}" }.orEmpty()
            "曝光中  ${shootTime(elapsed)}$remaining"
        }
        state == ShootingState.VIDEO_RECORDING -> "正在录像 · 点击停止"
        state == ShootingState.VIDEO_PREPARING -> "正在准备录像"
        state == ShootingState.CAPTURING -> "正在拍摄"
        else -> return
    }
    Text(
        message,
        color = if (state == ShootingState.VIDEO_RECORDING) Color(0xFFFF8079) else Color.White,
        style = MaterialTheme.typography.labelLarge,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = 340.dp)
            .background(Color.Black.copy(0.7f), CircleShape)
            .padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

private fun shootTime(ms: Long): String {
    val seconds = ms / 1000L
    return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60)
}
