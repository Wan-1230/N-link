@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nikonlink.app.studio

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.gallery.*
import com.nikonlink.app.ui.mochi.NLinkFilterPill
import com.nikonlink.app.ui.mochi.NLinkSegmentBar
import com.nikonlink.app.ui.mochi.NLinkSheetOption
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.basic.MochiSwitch
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 正交媒体维度筛选（与 [AlbumFormatScope] 独立组合，不会互相强制覆盖）。 */
internal enum class AlbumMediaScope(val label: String, val pillLabel: String) {
    ALL("全部媒体", "全部媒体"),
    PHOTOS("仅照片", "仅照片"),
    VIDEOS("仅视频", "仅视频"),
}

/** 正交照片格式维度筛选（当选择「仅视频」时自动收纳，其余情况仅过滤照片格式而不隐藏视频）。 */
internal enum class AlbumFormatScope(val label: String, val pillLabel: String) {
    ALL("全部格式", "全部格式"),
    RAW("仅 RAW", "仅 RAW"),
    JPG("仅 JPG", "仅 JPG"),
}

internal fun matchesOrthogonalAlbumFilter(
    file: CameraFile,
    mediaScope: AlbumMediaScope,
    formatScope: AlbumFormatScope,
): Boolean {
    val isVideo = file.format == CameraFileFormat.VIDEO
    when (mediaScope) {
        AlbumMediaScope.PHOTOS -> if (isVideo) return false
        AlbumMediaScope.VIDEOS -> return isVideo
        AlbumMediaScope.ALL -> Unit
    }
    if (isVideo) return true
    return when (formatScope) {
        AlbumFormatScope.ALL -> true
        AlbumFormatScope.RAW -> file.format == CameraFileFormat.RAW
        AlbumFormatScope.JPG -> file.format == CameraFileFormat.JPEG
    }
}

@Composable
internal fun AlbumSources(source: AlbumSource, onSource: (AlbumSource) -> Unit) {
    val selected = AlbumSource.entries.indexOf(source).coerceAtLeast(0)
    NLinkSegmentBar(
        selectedIndex = selected,
        onSelect = { index -> onSource(AlbumSource.entries[index]) },
        items = persistentListOf("相机", "本机", "已标记"),
        icons = persistentListOf("camera", "smartphone", "star"),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
    )
}

@Composable
internal fun AlbumToolbar(
    transfer: TransferViewModel,
    media: AlbumMediaModel,
    local: AlbumLocalState,
    source: AlbumSource,
    online: Boolean,
    data: AlbumGridData,
    day: Long?,
    onDay: (Long?) -> Unit,
    bursts: Boolean,
    onBursts: (Boolean) -> Unit,
    mediaScope: AlbumMediaScope,
    onMediaScope: (AlbumMediaScope) -> Unit,
    formatScope: AlbumFormatScope,
    onFormatScope: (AlbumFormatScope) -> Unit,
    refresh: () -> Unit,
    openDevice: () -> Unit
) {
    val filter by transfer.photoFilter.collectAsStateWithLifecycle()
    val sort by transfer.sort.collectAsStateWithLifecycle()
    val hide by transfer.onlyNotDownloaded.collectAsStateWithLifecycle()
    val skip by transfer.skipDownloadedInMarks.collectAsStateWithLifecycle()
    val marked by transfer.markedPhotos.collectAsStateWithLifecycle()
    val saved by transfer.downloadedHandles.collectAsStateWithLifecycle()
    val stats by transfer.downloadStats.collectAsStateWithLifecycle()
    val protected by transfer.protectChip.collectAsStateWithLifecycle()
    val protectedOnly by transfer.protectedOnlyChip.collectAsStateWithLifecycle()
    val camera = source == AlbumSource.CAMERA
    val isMarked = source == AlbumSource.MARKED
    var options by remember { mutableStateOf(false) }
    var dates by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var mediaMenuOpen by remember { mutableStateOf(false) }
    var formatMenuOpen by remember { mutableStateOf(false) }
    var downloadMenuOpen by remember { mutableStateOf(false) }
    val clearCount = remember(marked, saved) { marked.count { it.handle in saved } }

    val mediaOptions = remember {
        persistentListOf(
            NLinkSheetOption(AlbumMediaScope.ALL.label, icon = "layers"),
            NLinkSheetOption(AlbumMediaScope.PHOTOS.label, icon = "image"),
            NLinkSheetOption(AlbumMediaScope.VIDEOS.label, icon = "video"),
        )
    }
    val formatOptions = remember {
        persistentListOf(
            NLinkSheetOption(AlbumFormatScope.ALL.label, icon = "sparkles"),
            NLinkSheetOption(AlbumFormatScope.RAW.label, icon = "aperture"),
            NLinkSheetOption(AlbumFormatScope.JPG.label, icon = "file-image"),
        )
    }
    val downloadOptions = remember {
        persistentListOf(
            NLinkSheetOption("全部状态", icon = "eye"),
            NLinkSheetOption("只看未下载", icon = "eye-off"),
        )
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (source == AlbumSource.LOCAL) AlbumPermissionRow(local)
        if (!online && source != AlbumSource.LOCAL && data.files.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("离线浏览", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = openDevice) { Text("连接相机") }
            }
        }
        // 外露轻量化 Mochi 原生弹性下拉胶囊：媒体 × 格式正交组合，仅视频时平滑收纳格式组
        if (!isMarked) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NLinkFilterPill(
                    label = mediaScope.pillLabel,
                    active = mediaScope != AlbumMediaScope.ALL,
                    expanded = mediaMenuOpen,
                    onExpandedChange = { mediaMenuOpen = it },
                    options = mediaOptions,
                    selectedIndex = mediaScope.ordinal,
                    onSelect = { idx -> onMediaScope(AlbumMediaScope.entries[idx]) },
                    leadingIcon = when (mediaScope) {
                        AlbumMediaScope.PHOTOS -> "image"
                        AlbumMediaScope.VIDEOS -> "video"
                        AlbumMediaScope.ALL -> "layers"
                    },
                )
                AnimatedVisibility(
                    visible = mediaScope != AlbumMediaScope.VIDEOS,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally(),
                ) {
                    NLinkFilterPill(
                        label = formatScope.pillLabel,
                        active = formatScope != AlbumFormatScope.ALL,
                        expanded = formatMenuOpen,
                        onExpandedChange = { formatMenuOpen = it },
                        options = formatOptions,
                        selectedIndex = formatScope.ordinal,
                        onSelect = { idx -> onFormatScope(AlbumFormatScope.entries[idx]) },
                        leadingIcon = "aperture",
                    )
                }
                if (camera) {
                    NLinkFilterPill(
                        label = if (hide) "仅未下载" else "下载状态",
                        active = hide,
                        expanded = downloadMenuOpen,
                        onExpandedChange = { downloadMenuOpen = it },
                        options = downloadOptions,
                        selectedIndex = if (hide) 1 else 0,
                        onSelect = { idx -> transfer.setOnlyNotDownloaded(idx == 1) },
                        leadingIcon = if (hide) "eye-off" else "eye",
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val labels = buildList {
                if (camera && (filter == PhotoFilter.PROTECTED || filter == PhotoFilter.PROTECTED_ONLY)) add(filter.label)
                if (!isMarked && mediaScope != AlbumMediaScope.ALL) add(mediaScope.pillLabel)
                if (!isMarked && mediaScope != AlbumMediaScope.VIDEOS && formatScope != AlbumFormatScope.ALL) add(formatScope.pillLabel)
                if (camera && hide || isMarked && skip) add("未下载")
                if (camera && bursts && sort.dimension == AlbumSortDimension.CAPTURE_TIME) add("连拍分组")
                if (day != null) add(LocalDate.ofEpochDay(day).format(DateTimeFormatter.ofPattern("M 月 d 日")))
            }
            AnimatedContent(
                targetState = data.files.size,
                modifier = Modifier.weight(1f),
                label = "album count",
            ) { count ->
                Text(
                    if (labels.isEmpty()) "共 $count 项" else "${labels.joinToString(" · ")}　$count 项",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (labels.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                )
            }
            StudioIcon(Icons.Outlined.Refresh, "刷新相册", refresh, online || source == AlbumSource.LOCAL)
            StudioIcon(Icons.Outlined.CalendarMonth, "按拍摄日筛选", { dates = true }, data.days.isNotEmpty() || day != null)
            StudioIcon(Icons.Outlined.Tune, "排序与更多", { options = true })
        }
    }

    if (dates) ModalBottomSheet(onDismissRequest = { dates = false }) {
        Column(Modifier.imePadding().navigationBarsPadding()) {
            Text("拍摄日期", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
            LazyColumn(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                item {
                    AlbumChoice("全部日期", day == null) { onDay(null); dates = false }
                }
                items(data.days.keys.toList(), key = { it }) { date ->
                    val label = LocalDate.ofEpochDay(date).format(DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日"))
                    AlbumChoice("$label   ·   ${data.days[date]} 项", day == date) { onDay(date); dates = false }
                }
            }
        }
    }

    if (options) ModalBottomSheet(
        onDismissRequest = { options = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()
                .padding(bottom = 20.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(if (isMarked) "标记管理" else "筛选与排序", style = MaterialTheme.typography.titleLarge)
                TextButton({ options = false }) { Text("完成") }
            }
            if (isMarked) {
                AlbumSwitch(Icons.Outlined.DownloadDone, "跳过已下载", "按标记时间从新到旧显示", skip, transfer::setSkipDownloadedInMarks)
                if (clearCount > 0) {
                    StudioRow(
                        Icons.Outlined.StarOutline,
                        "清除已下载项的标记",
                        "共 $clearCount 个",
                        onClick = { options = false; clear = true }
                    )
                }
            } else {
                // 筛选与外露正交胶囊保持单一真源：快捷预设直接映射到 (mediaScope, formatScope)，相机保护态保留在 PhotoFilter
                val isProtectFilter = filter == PhotoFilter.PROTECTED || filter == PhotoFilter.PROTECTED_ONLY
                AlbumChoice(
                    label = "全部文件",
                    selected = !isProtectFilter && mediaScope == AlbumMediaScope.ALL && formatScope == AlbumFormatScope.ALL,
                ) {
                    transfer.setPhotoFilter(PhotoFilter.ALL)
                    onMediaScope(AlbumMediaScope.ALL)
                    onFormatScope(AlbumFormatScope.ALL)
                    onDay(null)
                }
                AlbumChoice(
                    label = "仅照片",
                    selected = !isProtectFilter && mediaScope == AlbumMediaScope.PHOTOS && formatScope == AlbumFormatScope.ALL,
                ) {
                    transfer.setPhotoFilter(PhotoFilter.ALL)
                    onMediaScope(AlbumMediaScope.PHOTOS)
                    onFormatScope(AlbumFormatScope.ALL)
                    onDay(null)
                }
                AlbumChoice(
                    label = "仅 RAW",
                    selected = !isProtectFilter && mediaScope == AlbumMediaScope.PHOTOS && formatScope == AlbumFormatScope.RAW,
                ) {
                    transfer.setPhotoFilter(PhotoFilter.ALL)
                    onMediaScope(AlbumMediaScope.PHOTOS)
                    onFormatScope(AlbumFormatScope.RAW)
                    onDay(null)
                }
                AlbumChoice(
                    label = "仅 JPG",
                    selected = !isProtectFilter && mediaScope == AlbumMediaScope.PHOTOS && formatScope == AlbumFormatScope.JPG,
                ) {
                    transfer.setPhotoFilter(PhotoFilter.ALL)
                    onMediaScope(AlbumMediaScope.PHOTOS)
                    onFormatScope(AlbumFormatScope.JPG)
                    onDay(null)
                }
                AlbumChoice(
                    label = "仅视频",
                    selected = !isProtectFilter && mediaScope == AlbumMediaScope.VIDEOS,
                ) {
                    transfer.setPhotoFilter(PhotoFilter.ALL)
                    onMediaScope(AlbumMediaScope.VIDEOS)
                    onDay(null)
                }
                if (camera && protected.shown) {
                    AlbumChoice(
                        label = "${protected.label}（保护或评级）",
                        selected = filter == PhotoFilter.PROTECTED,
                    ) {
                        transfer.setPhotoFilter(if (filter == PhotoFilter.PROTECTED) PhotoFilter.ALL else PhotoFilter.PROTECTED)
                        onDay(null)
                    }
                }
                if (camera) {
                    AlbumChoice(
                        label = protectedOnly.label,
                        selected = filter == PhotoFilter.PROTECTED_ONLY,
                    ) {
                        transfer.setPhotoFilter(if (filter == PhotoFilter.PROTECTED_ONLY) PhotoFilter.ALL else PhotoFilter.PROTECTED_ONLY)
                        onDay(null)
                    }
                }
                if (camera) {
                    AlbumSwitch(
                        Icons.Outlined.DownloadDone, "只看未下载", "卡内 ${stats.total} 个文件，剩余 ${stats.remaining} 个",
                        hide, transfer::setOnlyNotDownloaded
                    )
                    if (sort.dimension == AlbumSortDimension.CAPTURE_TIME) {
                        AlbumSwitch(
                            Icons.Outlined.BurstMode, "疑似连拍分组", "同一秒拍摄、同卡同格式且编号连续",
                            bursts, onBursts
                        )
                    }
                    if (media.pairsEnabled) {
                        StudioRow(
                            Icons.Outlined.Layers,
                            "RAW 与 JPG 配对",
                            "下载方式 · ${media.pairMode} · 在设置 > 传输与保存中修改",
                        )
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
                AlbumSort.OPTIONS.forEach { option ->
                    AlbumChoice("${option.dimension.label} · ${option.direction.label}", sort == option) { transfer.setSort(option) }
                }
            }
        }
    }
    if (clear) AlbumConfirm(
        "清除已下载项的标记？", "将清除 $clearCount 个文件的标记，保留原文件。",
        "清除标记", onDismiss = { clear = false }, onConfirm = transfer::clearDownloadedMarks
    )
}

@Composable
private fun AlbumChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f), color = if (selected) MaterialTheme.colorScheme.primary else LocalContentColor.current)
        if (selected) Icon(Icons.Outlined.Check, "已选", tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun AlbumSwitch(
    icon: ImageVector,
    title: String,
    detail: String,
    enabled: Boolean,
    onChange: (Boolean) -> Unit
) {
    StudioRow(icon, title, detail, { onChange(!enabled) }) {
        MochiSwitch(checked = enabled, onCheckedChange = onChange)
    }
}

@Composable
internal fun AlbumSelectionBar(
    transfer: TransferViewModel,
    media: AlbumMediaModel,
    source: AlbumSource,
    selected: List<CameraFile>,
    marked: Set<Int>,
    online: Boolean,
    onDownload: () -> Unit,
    onMark: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val manual by transfer.deferTransferStart.collectAsStateWithLifecycle()
    val local = source == AlbumSource.LOCAL
    val enabled = selected.isNotEmpty()
    val removing = enabled && selected.all { it.handle in marked }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            if (source == AlbumSource.CAMERA && media.pairsEnabled && selected.any { it.pairedJpegHandle != null }) {
                Text(
                    "RAW + JPG  ·  ${media.pairMode}", Modifier.padding(horizontal = 20.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!local) {
                    Button(onDownload, Modifier.heightIn(min = 48.dp), enabled = enabled && online) {
                        Icon(if (manual) Icons.Outlined.Add else Icons.Outlined.Download, null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (manual) "加入队列" else "下载")
                    }
                    StudioIcon(
                        if (removing) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                        if (removing) "取消标记" else if (media.markAutoDownload && online) "标记并下载" else "标记",
                        onMark, enabled
                    )
                }
                FilledTonalButton(
                    onClick = onShare,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 44.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Outlined.Palette, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("调色出片")
                }
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.error) {
                    StudioIcon(Icons.Outlined.DeleteOutline, "删除所选文件", onDelete, enabled && (online || local))
                }
            }
        }
    }
}
