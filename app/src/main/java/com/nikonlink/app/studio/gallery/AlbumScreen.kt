@file:OptIn(
    androidx.compose.animation.ExperimentalSharedTransitionApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class
)

package com.nikonlink.app.studio

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.data.PhotoMarkKeys
import com.nikonlink.app.camera.gallery.*
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.shared.common.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ui.feice.mochi.basic.MochiBarGroupItem
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiFloatingToolbar
import ui.feice.mochi.basic.MochiToolbarScaffold
import ui.feice.mochi.icons.MochiIconStyle
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.navigation.MochiTabScaffoldDefaults
import ui.feice.mochi.theme.MochiTheme

@Composable
fun AlbumScreen(
    transfer: TransferViewModel,
    settings: AppSettings,
    openDevice: () -> Unit,
    openQueue: () -> Unit,
    openShare: (ShareDraft) -> Unit,
    fullscreen: Boolean,
    setFullscreen: (Boolean) -> Unit
) {
    val media: AlbumMediaModel = viewModel()
    val source by transfer.activeAlbum.collectAsStateWithLifecycle()
    val online by transfer.cameraReady.collectAsStateWithLifecycle()
    val raw by transfer.photoList.collectAsStateWithLifecycle()
    val visible by transfer.uiPhotos.collectAsStateWithLifecycle()
    val filter by transfer.photoFilter.collectAsStateWithLifecycle()
    val sort by transfer.sort.collectAsStateWithLifecycle()
    val records by transfer.markedRecords.collectAsStateWithLifecycle()
    val marked by transfer.markedHandles.collectAsStateWithLifecycle()
    val downloaded by transfer.downloadedHandles.collectAsStateWithLifecycle()
    val history by media.downloads.collectAsStateWithLifecycle()
    val skip by transfer.skipDownloadedInMarks.collectAsStateWithLifecycle()
    val hide by transfer.onlyNotDownloaded.collectAsStateWithLifecycle()
    val selection by transfer.selectedHandles.collectAsStateWithLifecycle()
    val fetching by transfer.isLoading.collectAsStateWithLifecycle()
    val local = rememberAlbumLocal(transfer, media, source)
    val isLocal = source == AlbumSource.LOCAL
    val isMarked = source == AlbumSource.MARKED
    val loading = fetching || local.loading
    var day by rememberSaveable(source) { mutableStateOf<Long?>(null) }
    var bursts by rememberSaveable { mutableStateOf(false) }
    var mediaScope by rememberSaveable { mutableStateOf(AlbumMediaScope.ALL) }
    var formatScope by rememberSaveable { mutableStateOf(AlbumFormatScope.ALL) }
    var selecting by rememberSaveable(source) { mutableStateOf(selection.isNotEmpty()) }
    var previewKey by rememberSaveable(source) { mutableStateOf<String?>(null) }
    var pendingDelete by remember(source) { mutableStateOf<List<CameraFile>?>(null) }
    val grid = rememberLazyGridState()
    val empty = remember(source) { AlbumGridData(emptyList(), source, sort) }
    var data by remember(source) { mutableStateOf(empty) }
    var prepared by remember(source) { mutableStateOf(false) }
    val savedHandles = remember(history, downloaded, raw, records) {
        if (raw.isEmpty()) records.filter { it.albumFile().transferKey in history }.mapTo(hashSetOf()) { it.objectHandle }
        else raw.filter { it.handle in downloaded || it.transferKey in history }.mapTo(hashSetOf()) { it.handle }
    }
    val hiddenKeys = remember(history, downloaded, raw, records) {
        if (raw.isEmpty()) {
            records.mapNotNull { it.albumFile().transferKey.takeIf { key -> key in history } }.toSet()
        } else {
            raw.mapNotNull { file ->
                file.transferKey.takeIf { file.handle in downloaded || file.transferKey in history }
            }.toSet()
        }
    }
    val hidden = if (isMarked && skip || source == AlbumSource.CAMERA && hide) hiddenKeys else emptySet()

    LaunchedEffect(source, visible, raw, if (isMarked) records else null, local.files, online, hidden, filter, mediaScope, formatScope, sort, day, bursts, media.pairsEnabled) {
        val files = local.files
        val pairsEnabled = media.pairsEnabled
        data = withContext(Dispatchers.Default) {
            // 统一筛选管线：先在原始集合上应用保护/未下载/正交媒体×格式筛选，再执行 RAW+JPEG 配对与排序，
            // 避免旧 PhotoFilter 或先配对后筛选导致「仅 JPG」/「仅视频」误清空。
            val effectiveProtectOnly = source == AlbumSource.CAMERA &&
                (filter == PhotoFilter.PROTECTED || filter == PhotoFilter.PROTECTED_ONLY)
            val filtered = when {
                isLocal -> {
                    val kept = files.filter { matchesOrthogonalAlbumFilter(it, mediaScope, formatScope) }
                    sortCameraFiles(kept, sort)
                }
                isMarked && !online && raw.isEmpty() -> records.asSequence().map { it.albumFile() }
                    .distinctBy { it.handle }.filterNot { it.transferKey in hidden }.toList()
                isMarked -> {
                    val keys = records.mapTo(hashSetOf()) { PhotoMarkKeys.keyOf(it) }
                    visible.filter { PhotoMarkKeys.keyOf(it) in keys && it.transferKey !in hidden }
                }
                else -> {
                    val kept = raw.filter { item ->
                        item.transferKey !in hidden &&
                            (!effectiveProtectOnly || filter.matches(item)) &&
                            matchesOrthogonalAlbumFilter(item, mediaScope, formatScope)
                    }
                    val merged = if (pairsEnabled) {
                        RawJpegPairing.applyMerge(kept, RawJpegPairing.plan(kept))
                    } else {
                        kept
                    }
                    sortCameraFiles(merged, sort)
                }
            }
            AlbumGridData(filtered, source, sort, day, bursts)
        }
        prepared = true
    }

    val chosen = remember(data, selection) {
        selection.mapNotNull { data.byHandle[it] }
    }
    LaunchedEffect(data, selection, prepared) {
        if (!prepared || selection.isEmpty() || chosen.size == selection.size) return@LaunchedEffect
        val removed = selection - chosen.map { it.handle }.toSet()
        transfer.setSelectionRange(removed.toList(), false)
    }
    LaunchedEffect(source, sort, filter, mediaScope, formatScope, day, skip, hide, bursts) {
        if (prepared && !fullscreen) grid.scrollToItem(0)
    }
    LaunchedEffect(source, online) {
        // 相机在本机相册可见期间连上时，上层的就绪回调会主动跳过拉卡。
        if (online && !isLocal && raw.isEmpty() && !transfer.isLoading.value) {
            transfer.fetchPhotos(holdPages = true)
        }
    }

    fun clearSelection() {
        transfer.clearSelection()
        selecting = false
    }
    fun refresh() {
        if (isLocal) local.refresh()
        else if (online) transfer.refreshActiveAlbum()
        else openDevice()
    }
    fun closePreview() {
        val index = data.files.indexOfFirst { it.albumKey() == previewKey }
        if (index >= 0) {
            val target = data.gridIndices[index]
            if (grid.layoutInfo.visibleItemsInfo.none { it.index == target }) grid.requestScrollToItem(target)
        }
        setFullscreen(false)
    }
    fun share(files: List<CameraFile>) {
        val draft = albumShareDraft(files, source, history, online) ?: run {
            transfer.showMessage("所选文件尚未全部保存到手机，请连接相机后分享")
            return
        }
        if (fullscreen) closePreview()
        openShare(draft)
    }
    fun mark(files: List<CameraFile>) {
        media.toggleMarks(transfer, files, files.all { it.handle in marked })
        if (!fullscreen) clearSelection()
    }
    fun download() {
        if (chosen.isEmpty() || chosen.size != transfer.selectedHandles.value.size || !transfer.cameraReady.value) return
        if (transfer.selectedCameraFilesForShare().map { it.albumKey() }.toSet() != chosen.map { it.albumKey() }.toSet()) {
            transfer.showMessage("文件列表已更新，请重新选择")
            return
        }
        if (transfer.downloadSelected()) clearSelection()
    }

    val previewing = fullscreen && previewKey != null && data.files.isNotEmpty()
    LaunchedEffect(prepared, loading, fullscreen, data) {
        if (fullscreen && prepared && !loading && (previewKey == null || data.files.isEmpty())) setFullscreen(false)
    }
    BackHandler(enabled = selecting && !previewing) { clearSelection() }
    BackHandler(enabled = previewing) { closePreview() }

    SharedTransitionLayout(Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = previewing,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "相册预览"
        ) { opened ->
            if (opened && data.files.isNotEmpty()) {
                AlbumPreview(
                    transfer, settings, media, source, data, previewKey, online, marked, history,
                    transition = this@SharedTransitionLayout, visibility = this,
                    onPage = { previewKey = it.albumKey() },
                    onBack = ::closePreview, onQueue = { closePreview(); openQueue() },
                    onMark = { mark(listOf(it)) }, onShare = { share(listOf(it)) },
                    onDelete = { pendingDelete = listOf(it) }
                )
            } else {
                val visibility = this
                val bottomClearance = MochiTabScaffoldDefaults.contentBottomPadding()
                val queue by transfer.queue.collectAsStateWithLifecycle()
                val transferState by transfer.transferState.collectAsStateWithLifecycle()
                val queueSummary = remember(queue) { TransferQueueSummary.of(queue) }
                val queuePillText = queueSummary.pillText(transferState is TransferState.Paused)
                val allSelectedMarked = chosen.isNotEmpty() && chosen.all { it.handle in marked }

                // Mochi 液态玻璃浮动工具栏容器：多选操作栏与传输队列胶囊均以液态玻璃悬浮于底栏上方
                MochiToolbarScaffold(
                    modifier = Modifier.fillMaxSize(),
                    toolbar = {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = bottomClearance + 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AnimatedVisibility(
                                visible = !selecting && queuePillText != null,
                                enter = fadeIn() + slideInVertically { it / 2 } + scaleIn(initialScale = 0.92f),
                                exit = fadeOut() + slideOutVertically { it / 2 } + scaleOut(targetScale = 0.92f),
                            ) {
                                MochiButton(
                                    onClick = openQueue,
                                    style = MochiButtonStyle.ProminentGlass,
                                    minHeight = 40.dp,
                                ) {
                                    Text(queuePillText ?: "")
                                }
                            }
                            AnimatedVisibility(
                                visible = selecting,
                                enter = fadeIn() + slideInVertically { it / 2 } + scaleIn(initialScale = 0.92f),
                                exit = fadeOut() + slideOutVertically { it / 2 } + scaleOut(targetScale = 0.92f),
                            ) {
                                MochiFloatingToolbar {
                                    if (!isLocal) {
                                        MochiBarGroupItem(
                                            onClick = ::download,
                                            enabled = chosen.isNotEmpty() && online,
                                            contentKey = "download",
                                        ) {
                                            MochiLucideIcon("download")
                                        }
                                        MochiBarGroupItem(
                                            onClick = { mark(chosen) },
                                            enabled = chosen.isNotEmpty(),
                                            contentKey = if (allSelectedMarked) "star_filled" else "star",
                                        ) {
                                            MochiLucideIcon(
                                                name = "star",
                                                style = if (allSelectedMarked) MochiIconStyle.Filled else MochiIconStyle.Outline,
                                            )
                                        }
                                    }
                                    MochiBarGroupItem(
                                        onClick = { share(chosen) },
                                        enabled = chosen.isNotEmpty(),
                                        contentKey = "color_edit",
                                    ) {
                                        MochiLucideIcon("palette")
                                    }
                                    MochiBarGroupItem(
                                        onClick = {
                                            val all = chosen.size == data.files.size && chosen.isNotEmpty()
                                            if (all) transfer.clearSelection()
                                            else transfer.setSelectionRange(data.files.map { it.handle }, true)
                                        },
                                        contentKey = "select_all",
                                    ) {
                                        MochiLucideIcon("check-check")
                                    }
                                    MochiBarGroupItem(
                                        onClick = { pendingDelete = chosen },
                                        enabled = chosen.isNotEmpty() && (online || isLocal),
                                        contentKey = "trash",
                                    ) {
                                        MochiLucideIcon("trash", tint = MochiTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    },
                ) {
                    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        if (selecting) {
                            StudioHeader("已选 ${chosen.size}", if (chosen.isEmpty()) "横滑选择，回滑还原" else "点调色板图标直达调色工作台") {
                                val all = chosen.size == data.files.size && chosen.isNotEmpty()
                                TextButton(onClick = {
                                    if (all) transfer.clearSelection()
                                    else transfer.setSelectionRange(data.files.map { it.handle }, true)
                                }) { Text(if (all) "全不选" else "全选") }
                                StudioIcon(Icons.Outlined.Close, "退出选择", ::clearSelection)
                            }
                        } else {
                            StudioHeader("相册", if (isLocal) "本机 · N-Link" else if (online) transfer.activeChannel() else "离线") {
                                StudioIcon(Icons.Outlined.Checklist, "选择文件", { selecting = true }, data.files.isNotEmpty())
                                StudioIcon(Icons.Outlined.Downloading, "传输队列", openQueue)
                            }
                        }
                        AlbumSources(source) { album ->
                            if (album != source) {
                                if (filter == PhotoFilter.PROTECTED || filter == PhotoFilter.PROTECTED_ONLY) {
                                    transfer.setPhotoFilter(PhotoFilter.ALL)
                                }
                                clearSelection()
                                transfer.setAlbum(album)
                                grid.requestScrollToItem(0)
                            }
                        }
                        PullToRefreshBox(
                            isRefreshing = loading && data.files.isNotEmpty(),
                            onRefresh = { if (!loading && !selecting) refresh() },
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        ) {
                            AlbumGrid(
                                data, grid, transfer, media, source, online, selecting, selection, marked, savedHandles,
                                this@SharedTransitionLayout, visibility,
                                extraBottomClearance = if (selecting || queuePillText != null) 88.dp else 16.dp,
                                onSelect = { selecting = true },
                                onOpen = { index ->
                                    previewKey = data.files[index].albumKey()
                                    setFullscreen(true)
                                },
                                toolbar = {
                                    AlbumToolbar(
                                        transfer, media, local, source, online, data, day,
                                        onDay = { day = it }, bursts = bursts, onBursts = { bursts = it },
                                        mediaScope = mediaScope, onMediaScope = { mediaScope = it },
                                        formatScope = formatScope, onFormatScope = { formatScope = it },
                                        refresh = { if (!loading) refresh() }, openDevice = openDevice
                                    )
                                },
                                empty = {
                                    AlbumEmpty(
                                        source, loading || !prepared, online,
                                        day != null ||
                                            !isMarked && (filter != PhotoFilter.ALL || mediaScope != AlbumMediaScope.ALL ||
                                                (mediaScope != AlbumMediaScope.VIDEOS && formatScope != AlbumFormatScope.ALL)) ||
                                            source == AlbumSource.CAMERA && hide || isMarked && records.isNotEmpty() && skip,
                                        refresh = ::refresh, openDevice = openDevice,
                                        reset = {
                                            day = null
                                            mediaScope = AlbumMediaScope.ALL
                                            formatScope = AlbumFormatScope.ALL
                                            if (isMarked) transfer.setSkipDownloadedInMarks(false)
                                            else {
                                                transfer.setPhotoFilter(PhotoFilter.ALL)
                                                if (!isLocal) transfer.setOnlyNotDownloaded(false)
                                            }
                                        }
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { files ->
        val targets = remember(files) {
            albumDeleteTargets(files, transfer.photoList.value, !isLocal && media.pairsEnabled)
        }
        val message = buildString {
            append(if (isLocal) "从本机删除" else "从相机存储卡永久删除")
            append(" ${targets.size} 个文件。")
            if (targets.size > files.size) append("包含配对的另一格式，共追加 ${targets.size - files.size} 个文件。")
            if (targets.any { it.isProtected }) append("机内已保护的文件可能无法删除。")
            append("\n\n")
            append(targets.take(4).joinToString("\n") { it.fileName })
            if (targets.size > 4) append("\n另有 ${targets.size - 4} 个文件")
        }
        AlbumConfirm(
            if (isLocal) "删除本机文件？" else "删除相机原片？", message,
            "删除 ${targets.size} 个文件", onDismiss = { pendingDelete = null },
            onConfirm = {
                val current = when (source) {
                    AlbumSource.CAMERA -> transfer.photoList.value
                    AlbumSource.MARKED -> transfer.markedPhotos.value
                    AlbumSource.LOCAL -> local.files
                }
                val keys = current.mapTo(hashSetOf()) { it.albumKey() }
                val actual = albumDeleteTargets(files, transfer.photoList.value, !isLocal && media.pairsEnabled)
                if (files.any { it.albumKey() !in keys } || !isLocal && (
                        !transfer.cameraReady.value || transfer.isLoading.value ||
                            targets != actual || transfer.activeAlbum.value != source
                        )
                ) {
                    transfer.showMessage("文件或连接已变化，请重新选择")
                } else if (isLocal) {
                    local.delete(files)
                } else {
                    if (fullscreen) {
                        transfer.clearSelection()
                        transfer.setSelectionRange(files.map { it.handle }, true)
                    }
                    if (transfer.selectedCameraFilesForShare().map { it.albumKey() }.toSet() != files.map { it.albumKey() }.toSet()) {
                        transfer.showMessage("选择已变化，请重新确认")
                    } else if (transfer.deleteSelected()) {
                        if (fullscreen) closePreview()
                        clearSelection()
                    }
                }
            }
        )
    }
    AlbumClearMarksPrompt(transfer)
}

@Composable
private fun AlbumEmpty(
    source: AlbumSource,
    loading: Boolean,
    online: Boolean,
    filtered: Boolean,
    refresh: () -> Unit,
    openDevice: () -> Unit,
    reset: () -> Unit
) {
    Box(Modifier.fillMaxWidth().heightIn(min = 240.dp).padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        when {
            loading -> CircularProgressIndicator()
            filtered -> StudioEmpty(Icons.Outlined.FilterAltOff, "没有符合条件的文件", "试试其他日期或文件类型。", "清除筛选", reset)
            source == AlbumSource.LOCAL -> StudioEmpty(Icons.Outlined.PhotoLibrary, "本机暂无文件", "下载到 N-Link 目录的照片和视频会显示在这里。", "刷新", refresh)
            !online -> StudioEmpty(Icons.Outlined.CameraAlt, "相机尚未连接", "连接相机浏览存储卡，或切换到本机查看已下载的影像。", "连接相机", openDevice)
            source == AlbumSource.MARKED -> StudioEmpty(Icons.Outlined.StarOutline, "还没有标记", "在相机相册中选中照片，点星标即可集中挑片。")
            else -> StudioEmpty(Icons.Outlined.SdCard, "未读到照片或视频", "确认机内存储卡可用，再刷新相册。", "重新读取", refresh)
        }
    }
}
