package com.nikonlink.app.studio

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.share.ShareDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
internal fun PublishPreview(
    draft: ShareDraft,
    index: Int,
    edits: PublishEdits,
    vm: PublishViewModel,
    connected: Boolean,
    cropping: Boolean,
    exporting: Boolean,
    refresh: Int,
    onSelect: (Int) -> Unit,
    onAccess: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier
) {
    val item = draft.items[index]
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = lifecycle.isAtLeast(Lifecycle.State.STARTED) && !exporting
    val needsOriginal = edits.original || edits.lossless
    var photo by remember(draft, index, refresh, needsOriginal) { mutableStateOf<PublishPhoto?>(null) }
    var error by remember(index, refresh, needsOriginal) { mutableStateOf<String?>(null) }
    var permission by remember(index, refresh) { mutableStateOf(false) }
    var result by remember(photo) { mutableStateOf<Bitmap?>(null) }
    var processing by remember(photo) { mutableStateOf(false) }
    var renderError by remember(photo) { mutableStateOf<String?>(null) }
    var compare by remember(index, cropping, edits) { mutableStateOf(false) }
    var fullscreen by remember(index) { mutableStateOf(false) }
    val mutex = remember { Mutex() }
    val latestPhoto by rememberUpdatedState(photo)
    val latestResult by rememberUpdatedState(result)
    val editPhoto = item.editable && !edits.original
    val picking = editPhoto && cropping

    LaunchedEffect(draft, index, active, connected, refresh, needsOriginal) {
        if (!active || photo != null) return@LaunchedEffect
        error = null
        permission = false
        try {
            photo = mutex.withLock { vm.preview(item, needsOriginal) }
        } catch (e: Throwable) {
            error = publishError(e)
            permission = e is SecurityException
        }
    }
    val previewEdits = if (picking) edits.copy(
        crop = PublishCrop(angle = edits.crop.angle, turns = edits.crop.turns)
    ) else edits
    LaunchedEffect(photo, previewEdits, active, picking, editPhoto) {
        val input = photo ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        renderError = null
        if (!editPhoto) {
            result?.takeIf { it !== input.bitmap }?.recycle()
            result = input.bitmap
            return@LaunchedEffect
        }
        processing = true
        result?.takeIf { it !== input.bitmap }?.recycle()
        result = null
        try {
            delay(110)
            val rendered = mutex.withLock {
                withContext(Dispatchers.Default) { PublishRenderer.render(input, previewEdits, context.resources, picking) }
            }
            result = rendered
        } catch (e: Throwable) {
            renderError = publishError(e)
        } finally {
            processing = false
        }
    }
    DisposableEffect(draft, index, refresh, needsOriginal) {
        onDispose {
            val source = latestPhoto?.bitmap
            val rendered = latestResult
            if (rendered != null && rendered !== source) rendered.recycle()
            source?.recycle()
        }
    }

    val display = if (compare || renderError != null) photo?.bitmap else result ?: photo?.bitmap
    val gps = photo?.gps
    val gpsLabel = when (gps) {
        GpsPresence.EXISTING -> "原片有定位"
        GpsPresence.MISSING -> "未读到定位"
        GpsPresence.UNREADABLE -> "定位异常"
        null -> null
    }
    val brandId = if (editPhoto && !edits.lossless && !picking && !compare) edits.options.brandLogoId else ""
    val detail = remember(item, photo, brandId) {
        buildList {
            if (brandId == BrandLogos.AUTO && photo != null) {
                val match = BrandLogos.resolve(brandId, requireNotNull(photo).exif, dark = false)
                add(match?.let { "自动 · ${it.brand}" } ?: "未识别品牌，将跳过 Logo")
            } else {
                BrandLogos.selected(brandId)?.let { add(it.label) }
            }
            add(item.formatLabel)
            if (gpsLabel != null) add(gpsLabel)
            if (item.size > 0) add(Formatter.formatShortFileSize(context, item.size))
            if (photo?.thumbnail == true) add("缩略预览")
        }.joinToString("  ·  ")
    }
    Column(modifier) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF08090B)),
            contentAlignment = Alignment.Center
        ) {
            when {
                display != null -> {
                    if (picking && !compare) {
                        CropCanvas(display, edits.crop) { vm.edit(edits.copy(crop = it)) }
                    } else {
                        Image(
                            display.asImageBitmap(), item.fileName,
                            Modifier.fillMaxSize().clickable(onClickLabel = "全屏预览") { fullscreen = true },
                            contentScale = ContentScale.Fit
                        )
                    }
                    if (!picking) {
                        CompositionLocalProvider(LocalContentColor provides Color.White) {
                            Row(
                                Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                    .clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = .53f)),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (editPhoto) {
                                    if (compare) Text("原片", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelMedium)
                                    StudioIcon(Icons.Outlined.Compare, if (compare) "查看效果" else "对比原片", { compare = !compare })
                                }
                                StudioIcon(Icons.Outlined.Fullscreen, "全屏预览", { fullscreen = true })
                            }
                        }
                    }
                    if (processing) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter))
                    renderError?.let {
                        Text(it, Modifier.align(Alignment.TopCenter).background(Color.Black.copy(.72f)).padding(8.dp),
                            color = Color.White, style = MaterialTheme.typography.bodySmall)
                    }
                }
                error != null -> {
                    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Outlined.ImageNotSupported, null, tint = Color.LightGray)
                        Text(error.orEmpty(), Modifier.padding(vertical = 8.dp), color = Color.White,
                            style = MaterialTheme.typography.bodySmall)
                        FilledTonalButton(onClick = if (permission) onAccess else onRefresh, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(Icons.Outlined.Refresh, null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (permission) "授权读取" else "重新载入")
                        }
                    }
                }
                else -> CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 2.dp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (draft.count > 1) StudioIcon(Icons.Outlined.ChevronLeft, "上一项", { onSelect(index - 1) }, index > 0)
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(item.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (gps != null) {
                val color by animateColorAsState(
                    if (gps == GpsPresence.EXISTING && (!editPhoto || edits.keepGps)) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant, label = "定位"
                )
                Icon(if (gps == GpsPresence.EXISTING) Icons.Outlined.LocationOn else Icons.Outlined.LocationOff,
                    null, Modifier.size(18.dp), tint = color)
            }
            if (draft.count > 1) {
                Text("${index + 1}/${draft.count}", Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                StudioIcon(Icons.Outlined.ChevronRight, "下一项", { onSelect(index + 1) }, index < draft.count - 1)
            }
        }
    }
    if (fullscreen && display != null) {
        Dialog(onDismissRequest = { fullscreen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            var scale by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            Box(Modifier.fillMaxSize().background(Color.Black).clickable { fullscreen = false }) {
                Image(display.asImageBitmap(), item.fileName, Modifier.fillMaxSize().pointerInput(display) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        val dx = (scale - 1) * size.width / 2f
                        val dy = (scale - 1) * size.height / 2f
                        offset = Offset((offset.x + pan.x).coerceIn(-dx, dx), (offset.y + pan.y).coerceIn(-dy, dy))
                    }
                }.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                })
                TextButton(onClick = { fullscreen = false }, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                    Text("关闭", color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun CropCanvas(photo: Bitmap, crop: PublishCrop, onCrop: (PublishCrop) -> Unit) {
    val latest by rememberUpdatedState(crop)
    val change by rememberUpdatedState(onCrop)
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val ratio = photo.width.toFloat() / photo.height
        val width = minOf(maxWidth, maxHeight * ratio)
        Box(Modifier.size(width, width / ratio)) {
            Image(photo.asImageBitmap(), "裁剪取景", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            Canvas(Modifier.fillMaxSize().pointerInput(photo) {
                var corner = false
                var previous = Offset.Zero
                var initial = latest
                detectDragGestures(
                    onDragStart = { start ->
                        initial = latest
                        previous = Offset.Zero
                        val rect = initial.selection(photo.width, photo.height)
                        corner = abs(start.x - rect.right * size.width) < 32.dp.toPx() &&
                            abs(start.y - rect.bottom * size.height) < 32.dp.toPx()
                    }
                ) { event, drag ->
                    event.consume()
                    previous += drag
                    val rect = initial.selection(photo.width, photo.height)
                    val dx = previous.x / size.width
                    val dy = previous.y / size.height
                    if (corner) {
                        val free = initial.aspect == CropMath.Aspect.FREE
                        val widthDelta = if (free || abs(dx) >= abs(dy)) dx / rect.width else dy / rect.height
                        val w = (initial.width * (1 + widthDelta)).coerceIn(.1f, 1f)
                        val h = if (free) (initial.height + dy).coerceIn(.1f, 1f) else w
                        val newRect = initial.copy(width = w, height = h).selection(photo.width, photo.height)
                        change(initial.copy(
                            width = w, height = h,
                            x = (rect.left / (1 - newRect.width).coerceAtLeast(.001f)).coerceIn(0f, 1f),
                            y = (rect.top / (1 - newRect.height).coerceAtLeast(.001f)).coerceIn(0f, 1f)
                        ))
                    } else {
                        change(initial.copy(
                            x = (initial.x + dx / (1 - rect.width).coerceAtLeast(.001f)).coerceIn(0f, 1f),
                            y = (initial.y + dy / (1 - rect.height).coerceAtLeast(.001f)).coerceIn(0f, 1f)
                        ))
                    }
                }
            }) {
                val rect = crop.selection(photo.width, photo.height)
                val l = rect.left * size.width
                val r = rect.right * size.width
                val t = rect.top * size.height
                val b = rect.bottom * size.height
                val mask = Color.Black.copy(alpha = .56f)
                drawRect(mask, size = Size(size.width, t))
                drawRect(mask, Offset(0f, b), Size(size.width, (size.height - b).coerceAtLeast(0f)))
                drawRect(mask, Offset(0f, t), Size(l, b - t))
                drawRect(mask, Offset(r, t), Size((size.width - r).coerceAtLeast(0f), b - t))
                drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(1.dp.toPx()))
                for (i in 1..2) {
                    val x = l + (r - l) * i / 3
                    val y = t + (b - t) * i / 3
                    drawLine(Color.White.copy(.52f), Offset(x, t), Offset(x, b))
                    drawLine(Color.White.copy(.52f), Offset(l, y), Offset(r, y))
                }
                drawCircle(Color.White, 7.dp.toPx(), Offset(r, b))
            }
        }
    }
}
