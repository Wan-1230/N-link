package com.nikonlink.app.studio

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.liveview.AfEcho
import com.nikonlink.app.camera.liveview.GridOverlay
import com.nikonlink.app.camera.liveview.LiveViewState
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.liveview.SafeArea
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/** 所有坐标以实际画面矩形为基准。机身 AF 回显已按帧头方向转换，触摸再逆转回 JPEG 坐标。 */
private class ShootViewport(
    val area: Size,
    source: ShootImage,
    val rotation: Int,
    val zoom: Float,
    pan: Offset,
) {
    val swapped = rotation == 90 || rotation == 270
    private val width = if (swapped) source.image.height else source.image.width
    private val height = if (swapped) source.image.width else source.image.height
    private val fit = min(area.width / width, area.height / height)
    private val center = Offset(area.width / 2, area.height / 2)
    val shift = bound(pan, zoom)
    val rect = Rect(
        center + shift - Offset(width * fit * zoom / 2, height * fit * zoom / 2),
        Size(width * fit * zoom, height * fit * zoom)
    )

    private fun bound(point: Offset, level: Float): Offset {
        val dx = ((width * fit * level - area.width) / 2).coerceAtLeast(0f)
        val dy = ((height * fit * level - area.height) / 2).coerceAtLeast(0f)
        return Offset(point.x.coerceIn(-dx, dx), point.y.coerceIn(-dy, dy))
    }

    fun move(anchor: Offset, drag: Offset, level: Float): Offset {
        val local = anchor - center
        return bound(local + drag - (local - shift) * (level / zoom), level)
    }

    fun normalize(tap: Offset): Offset? {
        if (!rect.contains(tap) || rect.isEmpty) return null
        val x = (tap.x - rect.left) / rect.width
        val y = (tap.y - rect.top) / rect.height
        return when (rotation) {
            90 -> Offset(y, 1f - x)
            180 -> Offset(1f - x, 1f - y)
            270 -> Offset(1f - y, x)
            else -> Offset(x, y)
        }
    }
}

@Composable
internal fun ShootViewfinder(
    live: LiveViewViewModel,
    session: ShootSession,
    feed: ShootFeed,
    state: LiveViewState,
    canFocus: Boolean,
    fullscreen: Boolean,
    modifier: Modifier = Modifier,
) {
    val error by live.errorMessage.collectAsStateWithLifecycle()
    val ready by remember(feed) { derivedStateOf { feed.frame != null } }
    var waiting by remember(feed) { mutableStateOf(false) }
    LaunchedEffect(feed, ready) {
        if (!ready) {
            delay(6000)
            waiting = true
        }
    }
    Box(modifier.background(Color.Black).clipToBounds(), contentAlignment = Alignment.Center) {
        if (state == LiveViewState.RUNNING && ready && !feed.decodeFailure) {
            FrameCanvas(live, session, feed, canFocus, fullscreen)
            if (!fullscreen) {
                ShootZoom(live, session, Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
            }
        } else {
            val pending = state == LiveViewState.STARTING ||
                (state == LiveViewState.RUNNING && !waiting && !feed.decodeFailure)
            val text = when {
                state == LiveViewState.ERROR -> error ?: "实时取景已中断"
                state == LiveViewState.STOPPED -> "取景已暂停"
                pending -> "正在接收相机画面"
                feed.decodeFailure -> "取景帧解码失败"
                else -> "等待相机恢复画面"
            }
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (pending) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp)
                Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                if (!pending && !session.busy) {
                    Button(
                        onClick = {
                            if (state == LiveViewState.RUNNING) session.pauseStream()
                            session.startStream()
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(if (state == LiveViewState.STOPPED) "开启取景" else "重新取景")
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShootZoom(live: LiveViewViewModel, session: ShootSession, modifier: Modifier = Modifier) {
    val zoom by live.zoomLevel.collectAsStateWithLifecycle()
    Row(
        modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (session.followFocus) {
            for (direction in listOf(-1, 1)) {
                TextButton(
                    onClick = { session.drive(direction, session.focusSpeed) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text(if (direction == -1) "近" else "远", color = Color.White) }
            }
            ShootIcon(Icons.Outlined.Close, "结束手动跟焦", { session.followFocus = false })
        } else {
            ShootIcon(Icons.Outlined.Remove, "缩小取景", live::zoomOut, zoom > 1f)
            TextButton(onClick = live::resetZoom, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(
                    String.format(Locale.US, "%.1f×", zoom),
                    color = Color.White, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.semantics { contentDescription = "复位取景缩放" }
                )
            }
            ShootIcon(Icons.Outlined.Add, "放大取景", live::zoomIn, zoom < 5f)
        }
    }
}

@Composable
private fun FrameCanvas(
    live: LiveViewViewModel,
    session: ShootSession,
    feed: ShootFeed,
    canFocus: Boolean,
    fullscreen: Boolean,
) {
    val zoom by live.zoomLevel.collectAsStateWithLifecycle()
    val grid = live.gridOverlay.collectAsStateWithLifecycle()
    val boxes = live.cameraAfBoxes.collectAsStateWithLifecycle()
    val focusEnabled by rememberUpdatedState(canFocus)
    val rotation = feed.rotation
    var pan by remember(feed, rotation) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var marker by remember(feed) { mutableStateOf<Offset?>(null) }
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(marker) {
        if (marker != null) {
            pulse.snapTo(1f)
            delay(500)
            pulse.animateTo(0f, tween(250))
            marker = null
        }
    }
    SideEffect {
        feed.resize(viewportSize, zoom)
        if (zoom <= 1f && pan != Offset.Zero) pan = Offset.Zero
    }
    Canvas(
        Modifier.fillMaxSize()
            .semantics { contentDescription = "实时取景，点按对焦，双指缩放，双击复位" }
            .onSizeChanged {
                viewportSize = it
                pan = Offset.Zero
                marker = null
            }
            .pointerInput(feed, rotation) {
                detectTransformGestures { centroid, delta, factor, _ ->
                    val frame = feed.frame ?: return@detectTransformGestures
                    val current = live.zoomLevel.value
                    val next = (current * factor).coerceIn(1f, 5f)
                    val view = ShootViewport(size.toSize(), frame, rotation, current, pan)
                    pan = view.move(centroid, delta, next)
                    session.zoom(next)
                    marker = null
                }
            }
            .pointerInput(feed, rotation) {
                detectTapGestures(
                    onDoubleTap = {
                        marker = null
                        pan = Offset.Zero
                        live.resetZoom()
                    },
                    onTap = { position ->
                        if (!focusEnabled || session.busy || session.followFocus) return@detectTapGestures
                        val frame = feed.frame ?: return@detectTapGestures
                        val view = ShootViewport(size.toSize(), frame, rotation, live.zoomLevel.value, pan)
                        val point = view.normalize(position) ?: return@detectTapGestures
                        if (feed.focusArea.tappable) {
                            marker = position
                            live.touchFocus(point.x, point.y)
                        } else {
                            session.notice = "主体检测由机身选择对焦区域"
                        }
                    }
                )
            }
    ) {
        val current = feed.frame ?: return@Canvas
        val view = ShootViewport(size, current, rotation, zoom, pan)
        val rect = view.rect
        val width = if (view.swapped) rect.height else rect.width
        val height = if (view.swapped) rect.width else rect.height
        rotate(rotation.toFloat(), rect.center) {
            drawImage(
                image = current.image,
                dstOffset = IntOffset((rect.center.x - width / 2).roundToInt(), (rect.center.y - height / 2).roundToInt()),
                dstSize = IntSize(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1))
            )
        }
        drawGuides(rect, grid.value, session.monitor.safeArea)
        val active = when (feed.focusState) {
            AfEcho.FocusUi.FOCUSED -> Color(0xFF5EFDA7)
            AfEcho.FocusUi.FAILED -> Color(0xFFFF574E)
            AfEcho.FocusUi.DRIVING -> Color(0xFFFFD15B)
            AfEcho.FocusUi.IDLE -> Color.White
        }
        for (box in boxes.value) {
            drawRect(
                color = if (box.selected || box.kind == AfEcho.Kind.PRIMARY) active else Color.White.copy(0.62f),
                topLeft = Offset(rect.left + box.left * rect.width, rect.top + box.top * rect.height),
                size = Size(box.width * rect.width, box.height * rect.height),
                style = Stroke(if (box.selected) 2.dp.toPx() else 1.dp.toPx())
            )
        }
        marker?.let { drawCircle(Color(0xFFFFD15B).copy(pulse.value), 22.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
        drawScopes(current, fullscreen)
    }
}

private fun DrawScope.drawGuides(rect: Rect, grid: GridOverlay, safe: Boolean) {
    val line = Color.White.copy(alpha = 0.48f)
    val stroke = 0.75.dp.toPx()
    fun cross(fraction: Float) {
        val x = rect.left + rect.width * fraction
        val y = rect.top + rect.height * fraction
        drawLine(line, Offset(x, rect.top), Offset(x, rect.bottom), stroke)
        drawLine(line, Offset(rect.left, y), Offset(rect.right, y), stroke)
    }
    when (grid) {
        GridOverlay.NONE -> Unit
        GridOverlay.DIAGONAL -> {
            drawLine(line, rect.topLeft, rect.bottomRight, stroke)
            drawLine(line, rect.bottomLeft, rect.topRight, stroke)
        }
        GridOverlay.THIRDS -> {
            cross(1f / 3f)
            cross(2f / 3f)
        }
        GridOverlay.GOLDEN_RATIO -> {
            cross(0.382f)
            cross(0.618f)
        }
        GridOverlay.GRID_4X4 -> for (i in 1..3) cross(i / 4f)
    }
    if (safe) {
        fun guides(ratio: Float) {
            val inset = Offset(SafeArea.inset(rect.width, ratio), SafeArea.inset(rect.height, ratio))
            drawRect(line, rect.topLeft + inset, Size(rect.width * ratio, rect.height * ratio), style = Stroke(stroke))
        }
        guides(SafeArea.ACTION_SAFE)
        guides(SafeArea.TITLE_SAFE)
    }
}

private fun DrawScope.drawScopes(frame: ShootImage, fullscreen: Boolean) {
    val margin = 8.dp.toPx()
    val top = if (fullscreen) 76.dp.toPx() else margin
    val width = min(size.width * 0.38f, 128.dp.toPx())
    val height = min(size.height * 0.22f, width * 0.56f)
    val backing = Color.Black.copy(0.62f)
    frame.histogram?.let { bins ->
        val peak = (bins.maxOrNull() ?: 1).coerceAtLeast(1)
        val step = width / bins.size
        drawRect(backing, Offset(margin, top), Size(width, height))
        for (index in bins.indices) {
            val h = height * bins[index] / peak
            drawRect(Color.White.copy(0.88f), Offset(margin + index * step, top + height - h), Size(step, h))
        }
    }
    frame.waveform?.let { waveform ->
        val x = size.width - width - margin
        drawRect(backing, Offset(x, top), Size(width, height))
        drawImage(
            waveform, dstOffset = IntOffset(x.roundToInt(), top.roundToInt()),
            dstSize = IntSize(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1))
        )
    }
}
