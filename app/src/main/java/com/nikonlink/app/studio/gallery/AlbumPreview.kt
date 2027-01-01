@file:OptIn(
    androidx.compose.animation.ExperimentalSharedTransitionApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class
)

package com.nikonlink.app.studio

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.nikonlink.app.camera.gallery.*
import com.nikonlink.app.shared.data.TransferRecord
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.shared.common.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun AlbumPreview(
    transfer: TransferViewModel,
    settings: AppSettings,
    media: AlbumMediaModel,
    source: AlbumSource,
    data: AlbumGridData,
    initialKey: String?,
    online: Boolean,
    marked: Set<Int>,
    downloads: Map<String, TransferRecord>,
    transition: SharedTransitionScope,
    visibility: AnimatedVisibilityScope,
    onPage: (CameraFile) -> Unit,
    onBack: () -> Unit,
    onQueue: () -> Unit,
    onMark: (CameraFile) -> Unit,
    onShare: (CameraFile) -> Unit,
    onDelete: (CameraFile) -> Unit
) {
    val files = data.files
    val start = remember { files.indexOfFirst { it.albumKey() == initialKey }.coerceAtLeast(0) }
    val pager = rememberPagerState(initialPage = start) { files.size }
    val index = pager.currentPage.coerceIn(files.indices)
    val current = files[index]
    val local = source == AlbumSource.LOCAL
    val camera = source == AlbumSource.CAMERA
    val uri = if (local) current.mediaUri() else current.savedUri(downloads)
    val owner = LocalLifecycleOwner.current
    var showTools by rememberSaveable { mutableStateOf(true) }
    var details by remember { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(false) }
    val dragging by pager.interactionSource.collectIsDraggedAsState()
    val yielding by remember(media, transfer) {
        combine(transfer.transferState, transfer.queue) { state, _ ->
            state is TransferState.Downloading || media.manager.isBulkTransferRunning()
        }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = false
    )

    LaunchedEffect(dragging) {
        if (dragging) follow = false
    }
    LaunchedEffect(follow, data, details) {
        if (follow && !details && !dragging && data.latest >= 0 && data.latest != index) {
            pager.scrollToPage(data.latest)
        }
    }
    LaunchedEffect(current, online, yielding, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            onPage(current)
            transfer.setFastScrolling(false)
            transfer.notifyVisibleThumbWindow(listOf(current.handle))
            if (local || online && !yielding) transfer.requestThumbnail(current.handle)
        }
    }
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(
                state = pager, key = { files[it].albumKey() }, modifier = Modifier.fillMaxSize(),
                pageSpacing = 10.dp
            ) { page ->
                val file = files[page]
                val shared = with(transition) {
                    Modifier.fillMaxSize().sharedElement(rememberSharedContentState(file.albumKey()), visibility)
                }
                AlbumPreviewImage(
                    file, media, transfer, if (local) file.mediaUri() else file.savedUri(downloads),
                    modifier = shared, active = page == index, yielding = !local && yielding,
                    online = local || online, showTools = showTools,
                    toggleTools = { showTools = !showTools }, onBack = onBack
                )
            }

            AnimatedVisibility(showTools, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
                Row(
                    Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Black.copy(.86f), Color.Transparent)))
                        .safeDrawingPadding().padding(start = 6.dp, end = 6.dp, bottom = 20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StudioIcon(Icons.AutoMirrored.Outlined.ArrowBack, "退出预览", onBack)
                    Column(Modifier.weight(1f)) {
                        Text(current.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${index + 1} / ${files.size}", color = Color.White.copy(.8f),
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium
                        )
                    }
                    if (camera && data.latest >= 0 && online) {
                        TextButton(onClick = { follow = !follow }) {
                            Text(if (follow) "跟随中" else "跟随最新", color = if (follow) Color(0xFF60F59E) else Color.White)
                        }
                    }
                    CuratedFilters.byId(settings.exportFilterId)?.let { filter ->
                        Surface(
                            color = Color.Black.copy(alpha = .48f),
                            contentColor = Color.White,
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                "滤镜 · ${filter.name} ${settings.exportFilterStrength}%",
                                Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    StudioIcon(Icons.Outlined.Info, "拍摄信息", { details = true })
                }
            }

            AnimatedVisibility(showTools, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
                Column(
                    Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(.9f))))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                        .padding(start = 12.dp, end = 12.dp, top = 28.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!local && yielding && uri == null) {
                        Text(
                            "正在传输，高清预览将在传输结束后加载",
                            color = Color.White.copy(.86f), style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (!local) key(current.albumKey()) {
                        PreviewProgress(current, media, transfer, source, uri, online, onQueue)
                    }
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!local) {
                            val starred = current.handle in marked
                            CompositionLocalProvider(LocalContentColor provides if (starred) Color(0xFFFFD867) else Color.White) {
                                StudioIcon(
                                    if (starred) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                                    if (starred) "取消标记" else "标记", { onMark(current) }
                                )
                            }
                        }
                        StudioIcon(Icons.Outlined.Share, "分享", { onShare(current) }, uri != null || online)
                        if (!local) StudioIcon(Icons.Outlined.Downloading, "查看队列", onQueue)
                        StudioIcon(Icons.Outlined.DeleteOutline, "删除", { onDelete(current) }, local || online)
                    }
                }
            }
        }
    }
    if (details) {
        AlbumPhotoInfo(current, uri, media, transfer.pairedFileOf(current), !local && online && !yielding) {
            details = false
        }
    }
}

@Composable
private fun PreviewProgress(
    file: CameraFile,
    media: AlbumMediaModel,
    transfer: TransferViewModel,
    source: AlbumSource,
    uri: Uri?,
    online: Boolean,
    onQueue: () -> Unit
) {
    val progress by remember(file.transferKey) { media.manager.observeDownloadProgress(file) }
        .collectAsStateWithLifecycle(initialValue = DownloadProgress.NotQueued)
    val manual by transfer.deferTransferStart.collectAsStateWithLifecycle()
    val pair = source == AlbumSource.CAMERA && file.pairedJpegHandle != null
    val value = progress
    if (value is DownloadProgress.Downloading) {
        AlbumDownloadMeter(value.received, value.total)
        return
    }
    val queued = value is DownloadProgress.Queued
    val retry = value is DownloadProgress.Failed
    val label = when {
        queued -> "已入队 · 查看进度"
        retry -> "重试下载"
        uri != null && !pair -> "已保存到本机"
        !online -> "相机离线"
        manual -> "加入队列"
        else -> "下载"
    }
    Row(
        Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            if (pair) media.pairMode else albumBytes(file.size),
            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(.8f)
        )
        TextButton(
            onClick = {
                when {
                    queued -> onQueue()
                    retry -> media.manager.enqueue(listOf(file))
                    source == AlbumSource.MARKED -> {
                        transfer.clearSelection()
                        transfer.toggleSelection(file.handle)
                        transfer.downloadMarkedSelected()
                        transfer.clearSelection()
                    }
                    else -> transfer.downloadPhoto(file)
                }
            },
            enabled = queued || online && (uri == null || pair || retry),
            colors = ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color.LightGray),
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Icon(
                when {
                    queued -> Icons.Outlined.Schedule
                    retry -> Icons.Outlined.Refresh
                    uri != null && !pair -> Icons.Outlined.DownloadDone
                    manual -> Icons.Outlined.Add
                    else -> Icons.Outlined.Download
                }, null
            )
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
    }
}

@Composable
private fun AlbumPreviewImage(
    file: CameraFile,
    media: AlbumMediaModel,
    transfer: TransferViewModel,
    uri: Uri?,
    modifier: Modifier,
    active: Boolean,
    yielding: Boolean,
    online: Boolean,
    showTools: Boolean,
    toggleTools: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var ratio by remember(file) { mutableFloatStateOf(1f) }
    var hasImage by remember(file) { mutableStateOf(false) }
    var fullImage by remember(file, uri) { mutableStateOf(false) }
    var retry by remember(file) { mutableIntStateOf(0) }
    var failed by remember(file) { mutableStateOf(false) }
    val video = file.format == CameraFileFormat.VIDEO
    LaunchedEffect(file, active, hasImage, yielding, online, retry) {
        failed = false
        if (hasImage || !active || yielding && uri == null) return@LaunchedEffect
        if (online && retry > 0) transfer.requestThumbnail(file.handle)
        delay(if (online) 5000L else 500L)
        failed = true
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(modifier.albumZoom(active, ratio, toggleTools, onBack)) {
            AlbumThumbnail(file, media, transfer, true, Modifier.fillMaxSize()) {
                if (!fullImage) ratio = it
                hasImage = true
            }
            if (uri != null && !video && active) {
                AsyncImage(
                    model = remember(uri, retry) {
                        ImageRequest.Builder(context).data(uri).size(2560, 2560).crossfade(true).build()
                    },
                    contentDescription = file.fileName, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                    onSuccess = {
                        val drawable = it.result.drawable
                        if (drawable.intrinsicHeight > 0) ratio = drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight
                        hasImage = true
                        fullImage = true
                    }
                )
            }
        }
        if (video && showTools) {
            FilledTonalButton(
                onClick = {
                    if (uri != null) {
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(view) }.onFailure {
                            transfer.showMessage("本机没有可用的视频播放器，或文件已移除")
                        }
                    }
                },
                enabled = uri != null, modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Icon(Icons.Outlined.PlayArrow, null)
                Text(if (uri != null) "播放视频" else "下载后播放")
            }
        } else if (!hasImage && showTools) {
            when {
                yielding && uri == null -> Text("等待传输结束", Modifier.background(Color.Black, RoundedCornerShape(12.dp)).padding(12.dp))
                !failed -> CircularProgressIndicator(color = Color.White)
                online -> OutlinedButton(onClick = { retry++ }) { Text("重新加载预览", color = Color.White) }
                else -> Text("离线缓存中没有这张照片")
            }
        }
    }
}
