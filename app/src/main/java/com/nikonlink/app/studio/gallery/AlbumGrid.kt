@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.nikonlink.app.studio

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.nikonlink.app.camera.gallery.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal sealed interface AlbumCell {
    data class Group(val name: String, val handles: List<Int>, val burst: Boolean = false) : AlbumCell
    data class Photo(val file: CameraFile, val index: Int) : AlbumCell
}

internal class AlbumGridData(
    allFiles: List<CameraFile>,
    source: AlbumSource,
    sort: AlbumSort,
    day: Long? = null,
    groupBursts: Boolean = false
) {
    val days: Map<Long, Int>
    val files: List<CameraFile>
    val cells: List<AlbumCell>
    val gridIndices: IntArray
    val byHandle: Map<Int, CameraFile>
    val latest: Int

    init {
        val zone = ZoneId.systemDefault()
        val counts = sortedMapOf<Long, Int>(reverseOrder())
        val visible = mutableListOf<CameraFile>()
        val labels = HashMap<Long, String>()
        val formatter = DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日")
        fun captureDay(file: CameraFile) = file.captureTimeMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toEpochDay() }
        for (file in allFiles) {
            val date = captureDay(file)
            if (date != null) counts[date] = (counts[date] ?: 0) + 1
            if (day == null || date == day) visible.add(file)
        }
        files = visible
        byHandle = visible.associateBy { it.handle }
        days = counts
        latest = visible.indices.filter { visible[it].isPhoto && visible[it].captureTimeMillis != null }
            .maxWithOrNull(compareBy({ visible[it].captureTimeMillis }, { visible[it].fileName }, { visible[it].handle })) ?: -1
        gridIndices = IntArray(files.size)
        val rows = ArrayList<AlbumCell>()
        var group: String? = null
        var handles = mutableListOf<Int>()
        var burstEnd = -1
        files.forEachIndexed { index, file ->
            val label = when {
                source == AlbumSource.MARKED -> "按标记时间"
                sort.dimension == AlbumSortDimension.FILE_TYPE ->
                    file.fileName.substringAfterLast('.', "").uppercase().ifBlank { "其他" }
                else -> captureDay(file)?.let { labels.getOrPut(it) { LocalDate.ofEpochDay(it).format(formatter) } } ?: "日期未知"
            }
            if (group != label) {
                handles = mutableListOf()
                rows.add(AlbumCell.Group(label, handles))
                group = label
            }
            handles.add(file.handle)
            if (groupBursts && source == AlbumSource.CAMERA && sort.dimension == AlbumSortDimension.CAPTURE_TIME &&
                index > burstEnd && file.isPhoto && file.captureTimeMillis != null
            ) {
                burstEnd = index
                while (burstEnd < files.lastIndex && successiveFrames(files[burstEnd], files[burstEnd + 1])) burstEnd++
                if (burstEnd > index) {
                    val sequence = files.subList(index, burstEnd + 1).map { it.handle }
                    rows.add(AlbumCell.Group("疑似连拍", sequence, burst = true))
                }
            }
            rows.add(AlbumCell.Photo(file, index))
        }
        cells = rows
        cells.forEachIndexed { itemIndex, cell ->
            if (cell is AlbumCell.Photo) gridIndices[cell.index] = itemIndex + 1 // 工具栏占首行
        }
    }
}

// 机身没有提供连拍 ID。只归组同秒、同卡、同格式、同前缀且编号连续的画面。
private val frameName = Regex("""^(.*?)([0-9]+)\.[^.]+$""")

private fun successiveFrames(first: CameraFile, next: CameraFile): Boolean {
    if (first.storageId != next.storageId || first.format != next.format ||
        first.captureTimeMillis?.div(1000) != next.captureTimeMillis?.div(1000)
    ) return false
    val a = frameName.matchEntire(first.fileName)?.groupValues ?: return false
    val b = frameName.matchEntire(next.fileName)?.groupValues ?: return false
    val from = a[2].toLongOrNull() ?: return false
    val to = b[2].toLongOrNull() ?: return false
    return a[1] == b[1] && abs(from - to) == 1L
}

@Composable
internal fun AlbumGrid(
    data: AlbumGridData,
    state: LazyGridState,
    transfer: TransferViewModel,
    media: AlbumMediaModel,
    source: AlbumSource,
    online: Boolean,
    selecting: Boolean,
    selection: Set<Int>,
    marked: Set<Int>,
    downloaded: Set<Int>,
    transition: SharedTransitionScope,
    visibility: AnimatedVisibilityScope,
    extraBottomClearance: androidx.compose.ui.unit.Dp = 16.dp,
    onSelect: () -> Unit,
    onOpen: (Int) -> Unit,
    toolbar: @Composable () -> Unit,
    empty: @Composable () -> Unit
) {
    val owner = LocalLifecycleOwner.current
    val local = source == AlbumSource.LOCAL
    LaunchedEffect(state, data, owner, online, source) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                var previous = emptySet<Int>()
                snapshotFlow {
                    if (state.isScrollInProgress) null
                    else state.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Int }
                }.collect { visible ->
                    transfer.setFastScrolling(visible == null)
                    if (visible == null) return@collect
                    transfer.notifyVisibleThumbWindow(visible)
                    if (local || online) {
                        visible.forEach { handle ->
                            if (handle !in previous || !media.cache.hasInMemory(handle)) {
                                transfer.requestThumbnail(handle)
                            }
                        }
                    }
                    previous = visible.toSet()
                }
            } finally {
                transfer.setFastScrolling(false)
            }
        }
    }

    val bottomClearance = ui.feice.mochi.navigation.MochiTabScaffoldDefaults.contentBottomPadding()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        state = state,
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp).albumDrag(state, data, transfer, onSelect),
        contentPadding = PaddingValues(bottom = bottomClearance + extraBottomClearance),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        item(key = "tools", span = { GridItemSpan(maxLineSpan) }) { toolbar() }
        if (data.files.isEmpty()) {
            item(key = "empty", span = { GridItemSpan(maxLineSpan) }) { empty() }
        }
        items(
            items = data.cells,
            key = { cell ->
                when (cell) {
                    is AlbumCell.Group -> "group-${cell.burst}-${cell.handles.first()}"
                    is AlbumCell.Photo -> cell.file.handle
                }
            },
            contentType = { it is AlbumCell.Group },
            span = { GridItemSpan(if (it is AlbumCell.Group) maxLineSpan else 1) }
        ) { cell ->
            when (cell) {
                is AlbumCell.Group -> {
                    val checked = selecting && cell.handles.all { it in selection }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        if (cell.burst) {
                            Icon(Icons.Outlined.BurstMode, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(cell.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(
                            cell.handles.size.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace
                        )
                        StudioIcon(
                            if (checked) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                            if (checked) "取消选择本组" else "选择本组",
                            {
                                onSelect()
                                transfer.toggleGroupSelection(cell.handles)
                            }
                        )
                    }
                }
                is AlbumCell.Photo -> {
                    val file = cell.file
                    val handle = file.handle
                    val selected = handle in selection
                    val scale by animateFloatAsState(if (selected) .89f else 1f, label = "选片")
                    Box(
                        Modifier.aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                            .semantics {
                                if (selecting) this.selected = selected
                                onLongClick("选择照片") {
                                    onSelect()
                                    transfer.toggleSelection(handle)
                                    true
                                }
                            }
                            .clickable {
                                if (selecting) transfer.toggleSelection(handle) else onOpen(cell.index)
                            }
                    ) {
                        val photo = with(transition) {
                            Modifier.fillMaxSize().sharedElement(rememberSharedContentState(file.albumKey()), visibility)
                        }
                        AlbumThumbnail(
                            file, media, transfer, preview = false,
                            modifier = photo.graphicsLayer { scaleX = scale; scaleY = scale }.clip(RoundedCornerShape(6.dp))
                        )
                        AlbumBadges(file, selecting, selected, !local && handle in marked, !local && handle in downloaded)
                    }
                }
            }
        }
    }
}

@Composable
internal fun AlbumThumbnail(
    file: CameraFile,
    media: AlbumMediaModel,
    transfer: TransferViewModel,
    preview: Boolean,
    modifier: Modifier,
    onRatio: (Float) -> Unit = {}
) {
    val handle = file.handle
    key(file.albumKey(), preview) {
        // 先订阅再读缓存，防止读取磁盘期间错过高清回填。每格只处理自己的事件。
        val arrivals = remember(transfer, media) {
            transfer.thumbArrivals.onSubscription { emit(handle) }.filter { it == handle }.map {
                if (preview) media.cache.get(handle)
                else media.cache.fromMemory(handle) ?: media.cache.get(handle, media.cache.tileMaxEdgePx)
            }
        }
        val bitmap by arrivals.collectAsStateWithLifecycle(initialValue = media.cache.fromMemory(handle))
        val image = bitmap
        if (image != null) {
            if (preview) LaunchedEffect(image) { onRatio(image.width.toFloat() / image.height) }
            Image(
                image.asImageBitmap(), file.fileName, modifier,
                contentScale = if (preview) ContentScale.Fit else ContentScale.Crop
            )
        } else {
            Box(modifier, contentAlignment = Alignment.Center) {
                Icon(
                    if (file.format == CameraFileFormat.VIDEO) Icons.Outlined.Videocam else Icons.Outlined.Image,
                    file.fileName, tint = if (preview) Color.LightGray else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun BoxScope.AlbumBadges(
    file: CameraFile,
    selecting: Boolean,
    checked: Boolean,
    marked: Boolean,
    saved: Boolean
) {
    val label = when {
        file.pairedJpegHandle != null -> "RAW+JPG"
        file.format == CameraFileFormat.RAW -> "RAW"
        file.format == CameraFileFormat.VIDEO -> "视频"
        else -> null
    }
    if (label != null || saved || marked || file.isProtected) {
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(.72f))))
                .padding(start = 5.dp, end = 5.dp, top = 12.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (label != null) Text(label, Modifier.weight(1f), Color.White, maxLines = 1, style = MaterialTheme.typography.labelSmall)
            else Spacer(Modifier.weight(1f))
            if (file.isProtected) Icon(Icons.Outlined.Lock, "机内保护", Modifier.size(14.dp), Color.White)
            if (marked) Icon(Icons.Outlined.Star, "已标记", Modifier.size(16.dp), Color(0xFFFFD867))
            if (saved) Icon(Icons.Outlined.DownloadDone, "已下载", Modifier.size(16.dp), Color.White)
        }
    }
    if (selecting) {
        Icon(
            if (checked) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            if (checked) "已选择" else "未选择",
            Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp)
                .background(if (checked) MaterialTheme.colorScheme.primary else Color.Black.copy(.35f), CircleShape),
            Color.White
        )
    }
}

// 回拖只还原本次手势改过的区间，保留之前勾选的文件。分组标题不占照片索引。
private class AlbumDragRange(
    val anchor: Int,
    val original: Set<Int>,
    val select: Boolean
) {
    var end = anchor

    fun moveTo(index: Int, data: AlbumGridData, transfer: TransferViewModel) {
        if (index == end) return
        val add = mutableListOf<Int>()
        val remove = mutableListOf<Int>()
        val range = min(anchor, index)..max(anchor, index)
        for (i in min(end, index)..max(end, index)) {
            val handle = data.files[i].handle
            val checked = if (i in range) select else handle in original
            if (checked) add.add(handle) else remove.add(handle)
        }
        transfer.setSelectionRange(add, true)
        transfer.setSelectionRange(remove, false)
        end = index
    }
}

@Composable
private fun Modifier.albumDrag(
    state: LazyGridState,
    data: AlbumGridData,
    transfer: TransferViewModel,
    onSelect: () -> Unit
): Modifier {
    val haptic = LocalHapticFeedback.current
    val enter by rememberUpdatedState(onSelect)
    var range by remember(data.cells) { mutableStateOf<AlbumDragRange?>(null) }
    var touch by remember(data.cells) { mutableStateOf(Offset.Zero) }

    fun hit(position: Offset): Int? {
        val layout = state.layoutInfo
        val y = position.y.coerceIn(0f, (layout.viewportSize.height - 1).coerceAtLeast(0).toFloat())
        val x = position.x.coerceIn(0f, (layout.viewportSize.width - 1).coerceAtLeast(0).toFloat())
        val target = layout.visibleItemsInfo.firstOrNull {
            it.key is Int && x >= it.offset.x && x < it.offset.x + it.size.width &&
                y >= it.offset.y && y < it.offset.y + it.size.height
        } ?: return null
        return (data.cells.getOrNull(target.index - 1) as? AlbumCell.Photo)?.index
    }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val edge = with(density) { 56.dp.toPx() }
    LaunchedEffect(range) {
        val drag = range ?: return@LaunchedEffect
        var previousTime = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val height = state.layoutInfo.viewportSize.height
            val intensity = when {
                touch.y < edge -> (touch.y - edge) / edge
                touch.y > height - edge -> (touch.y - height + edge) / edge
                else -> 0f
            }.coerceIn(-1f, 1f)
            if (intensity != 0f) {
                val seconds = ((now - previousTime) / 1_000_000_000f).coerceAtMost(.05f)
                state.scrollBy(intensity * edge * 12f * seconds)
                hit(touch)?.let { drag.moveTo(it, data, transfer) }
            }
            previousTime = now
        }
    }

    return pointerInput(state, data.cells) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val index = hit(down.position) ?: return@awaitEachGesture
            var position = down.position
            // 横向超过触摸阈值或长按任一成立即接管。先纵向移动时让给列表和下拉刷新。
            val horizontal = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var captured = false
                while (!captured) {
                    val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                    val pointer = changes.singleOrNull() ?: return@withTimeoutOrNull false
                    if (!pointer.pressed || pointer.isConsumed) return@withTimeoutOrNull false
                    position = pointer.position
                    val delta = position - down.position
                    if (delta.getDistance() < viewConfiguration.touchSlop) continue
                    if (abs(delta.y) >= abs(delta.x)) return@withTimeoutOrNull false
                    pointer.consume()
                    captured = true
                }
                true
            }
            if (horizontal == false) return@awaitEachGesture
            touch = position
            val before = transfer.selectedHandles.value
            val handle = data.files[index].handle
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            enter()
            val drag = AlbumDragRange(index, before, handle !in before)
            range = drag
            transfer.toggleSelection(handle)
            hit(position)?.let { drag.moveTo(it, data, transfer) }
            try {
                while (true) {
                    val pointer = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    pointer.consume()
                    if (!pointer.pressed) break
                    touch = pointer.position
                    hit(touch)?.let { drag.moveTo(it, data, transfer) }
                }
            } finally {
                range = null
            }
        }
    }
}
