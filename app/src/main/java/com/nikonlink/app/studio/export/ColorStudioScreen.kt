@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nikonlink.app.studio

import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.ui.mochi.InstrumentAccentGold
import com.nikonlink.app.ui.mochi.NLinkSegmentBar
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonDefaults
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.effect.elastic.mochiPressDeform
import ui.feice.mochi.shape.MochiCapsule
import ui.feice.mochi.shape.MochiRoundedRectangle
import ui.feice.mochi.theme.MochiTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ColorStudioMode(val label: String) {
    WORKBENCH("调色出片"),
    LIBRARY("调色库 · 机身 NP3"),
}

/**
 * 底部导航第 4 项独立一级工作台「调色」：
 * - 「调色出片」：支持从相册选图或导入本地照片进入编辑，中途可自由切去其他 Tab，回来保留现场；
 *   内置双层编辑历史（单张照片级撤销/重做与参数快照 + 编辑过的照片历史记录列表，随时切回续编）；
 * - 「调色库 · 机身 NP3」：集中管理内置风格滤镜、3D .cube LUT 以及尼康 NP3 曲线导入与写入相机槽位。
 */
@Composable
internal fun ColorStudioScreen(
    draftModel: PublishDraftModel,
    transfer: TransferViewModel,
    settings: AppSettings,
    openAlbum: () -> Unit,
    canReturnToOrigin: Boolean = false,
    onReturnToOrigin: () -> Unit = openAlbum,
) {
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<ComponentActivity>()
            .first()
    }
    val vm: PublishViewModel = viewModel(viewModelStoreOwner = activity)
    val session by vm.session.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val cameraPhotos by transfer.photoList.collectAsStateWithLifecycle()
    val prefValues = rememberPreferenceSnapshot(settings)

    var mode by rememberSaveable { mutableStateOf(ColorStudioMode.WORKBENCH) }
    var showHistorySheet by rememberSaveable { mutableStateOf(false) }

    val pickLocalImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            vm.openLocalUriAsync(uri) { newDraft ->
                draftModel.draft = newDraft
                mode = ColorStudioMode.WORKBENCH
            }
        }
    }

    // 首次进入且无内存草稿时，自动续接上次正在编辑的照片（冷启动先连机再拉卡也能自动恢复）
    LaunchedEffect(draftModel.draft, history, cameraPhotos) {
        if (draftModel.draft == null && session.draft == null && history.isNotEmpty()) {
            val resumed = vm.tryAutoResume(cameraPhotos)
            if (resumed != null) {
                draftModel.draft = resumed
            }
        }
    }

    // 若存在未完成/暂停的出片任务，优先保持当前出片会话，防止外部新草稿串单或卡在加载圈
    val activeDraft = if (progress != null && progress?.finished != true && session.draft != null) {
        session.draft
    } else {
        draftModel.draft ?: session.draft
    }
    LaunchedEffect(draftModel.draft, progress) {
        val incoming = draftModel.draft
        if (incoming != null) {
            if (vm.hasUnfinishedExport() && session.draft != null && incoming != session.draft) {
                vm.open(incoming)
                draftModel.draft = session.draft
            } else {
                mode = ColorStudioMode.WORKBENCH
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 顶部紧凑工作台切换栏
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "调色工作台",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                if (history.isNotEmpty() && mode == ColorStudioMode.WORKBENCH) {
                    val isDark = MochiTheme.colorScheme.isDark
                    Row(
                        modifier = Modifier
                            .clip(MochiCapsule)
                            .background(if (isDark) Color(0xFF232836) else Color.White)
                            .mochiPressDeform()
                            .clickable { showHistorySheet = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            Icons.Outlined.History,
                            contentDescription = "编辑历史",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "已编辑 ${history.size} 张",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            NLinkSegmentBar(
                selectedIndex = mode.ordinal,
                onSelect = { idx -> mode = ColorStudioMode.entries[idx] },
                items = persistentListOf(ColorStudioMode.WORKBENCH.label, ColorStudioMode.LIBRARY.label),
                icons = persistentListOf("sliders-horizontal", "palette"),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        when (mode) {
            ColorStudioMode.WORKBENCH -> {
                if (activeDraft != null && activeDraft.count > 0) {
                    PublishScreen(
                        draft = activeDraft,
                        transfer = transfer,
                        onBack = onReturnToOrigin,
                        embeddedInColorTab = true,
                        canReturnToOrigin = canReturnToOrigin,
                        onOpenHistory = { showHistorySheet = true },
                        historyCount = history.size,
                        onPickFromAlbum = openAlbum,
                    )
                } else {
                    ColorWorkbenchEmpty(
                        history = history,
                        onPickFromAlbum = openAlbum,
                        onPickLocalFile = { pickLocalImage.launch(arrayOf("image/*")) },
                        onOpenLibrary = { mode = ColorStudioMode.LIBRARY },
                        onResumeEntry = { entry ->
                            val restored = vm.openFromHistory(entry, cameraPhotos)
                            if (restored != null) {
                                draftModel.draft = restored
                            } else {
                                vm.message("该照片来自相机存储卡，连接相机后即可恢复编辑")
                            }
                        },
                        onRemoveEntry = { vm.removeHistoryEntry(it.key) },
                    )
                }
            }

            ColorStudioMode.LIBRARY -> {
                // 直接复用上游完整调色库：内置风格滤镜预览 + 3D LUT 管理 + 尼康 NP3 导入与写入相机槽位
                PreferenceLibrary(prefValues, settings)
            }
        }
    }

    if (showHistorySheet) {
        ColorHistorySheet(
            entries = history,
            activeKey = activeDraft?.items?.getOrNull(session.currentIndex.coerceIn(0, (activeDraft.count - 1).coerceAtLeast(0)))
                ?.let(::photoEditKey),
            onDismiss = { showHistorySheet = false },
            onSelect = { entry ->
                val restored = vm.openFromHistory(entry, cameraPhotos)
                if (restored != null) {
                    draftModel.draft = restored
                    showHistorySheet = false
                } else {
                    vm.message("该照片来自相机存储卡，请先连接相机后再恢复编辑")
                }
            },
            onRemove = { vm.removeHistoryEntry(it.key) },
            onClearAll = {
                vm.clearHistory()
                showHistorySheet = false
            },
            onPickFromAlbum = {
                showHistorySheet = false
                openAlbum()
            },
            onPickLocalFile = {
                showHistorySheet = false
                pickLocalImage.launch(arrayOf("image/*"))
            },
        )
    }

    if (activeDraft == null) {
        session.message?.let { msg ->
            AlertDialog(
                onDismissRequest = { vm.message(null) },
                text = { Text(msg) },
                confirmButton = { TextButton(onClick = { vm.message(null) }) { Text("知道了") } },
            )
        }
    }
}

@Composable
private fun ColorWorkbenchEmpty(
    history: List<EditedPhotoHistoryEntry>,
    onPickFromAlbum: () -> Unit,
    onPickLocalFile: () -> Unit,
    onOpenLibrary: () -> Unit,
    onResumeEntry: (EditedPhotoHistoryEntry) -> Unit,
    onRemoveEntry: (EditedPhotoHistoryEntry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bottomClearance = ui.feice.mochi.navigation.MochiTabScaffoldDefaults.contentBottomPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = bottomClearance + 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item("hero") {
            StudioGroup(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(MochiRoundedRectangle(15.dp))
                                .background(colors.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Outlined.AutoFixHigh, null, tint = colors.onPrimaryContainer)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("开始照片调色与出片", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "支持滤镜、3D LUT、NP3 曲线、无损裁剪与相框水印；中途切去拍摄或相册也会自动保留进度。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    val filledColors = MochiButtonDefaults.colors(MochiButtonStyle.Filled).copy(
                        container = colors.primary,
                        content = colors.onPrimary,
                    )
                    val tonalColors = MochiButtonDefaults.colors(MochiButtonStyle.Tonal).copy(
                        container = colors.surfaceContainerHigh,
                        content = colors.onSurface,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MochiButton(
                            onClick = onPickFromAlbum,
                            style = MochiButtonStyle.Filled,
                            colors = filledColors,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("从相册选图", color = colors.onPrimary, fontWeight = FontWeight.SemiBold)
                        }
                        MochiButton(
                            onClick = onPickLocalFile,
                            style = MochiButtonStyle.Tonal,
                            colors = tonalColors,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("导入本地照片", color = colors.onSurface, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        item("np3Shortcut") {
            StudioGroup(Modifier.fillMaxWidth()) {
                StudioRow(
                    icon = Icons.Outlined.CameraAlt,
                    title = "尼康 NP3 预设与调色库",
                    detail = "管理内置滤镜、3D LUT，或直接将 NP3 写入已连接相机槽位",
                    onClick = onOpenLibrary,
                )
            }
        }

        if (history.isNotEmpty()) {
            item("historyHeader") {
                Text(
                    "最近编辑过的照片（点击续编）",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                )
            }
            items(history, key = { it.key }) { entry ->
                HistoryPhotoCard(
                    entry = entry,
                    isActive = false,
                    onClick = { onResumeEntry(entry) },
                    onRemove = { onRemoveEntry(entry) },
                )
            }
        }
    }
}

@Composable
private fun ColorHistorySheet(
    entries: List<EditedPhotoHistoryEntry>,
    activeKey: String?,
    onDismiss: () -> Unit,
    onSelect: (EditedPhotoHistoryEntry) -> Unit,
    onRemove: (EditedPhotoHistoryEntry) -> Unit,
    onClearAll: () -> Unit,
    onPickFromAlbum: () -> Unit,
    onPickLocalFile: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text("已编辑照片历史", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "每张照片独立保留参数与撤销记录，点击即可切换续编",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (entries.isNotEmpty()) {
                    TextButton(onClick = onClearAll) {
                        Text("清空", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            val sheetColors = MaterialTheme.colorScheme
            val sheetFilled = MochiButtonDefaults.colors(MochiButtonStyle.Filled).copy(
                container = sheetColors.primary,
                content = sheetColors.onPrimary,
            )
            val sheetTonal = MochiButtonDefaults.colors(MochiButtonStyle.Tonal).copy(
                container = sheetColors.surfaceContainerHigh,
                content = sheetColors.onSurface,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MochiButton(
                    onClick = onPickFromAlbum,
                    style = MochiButtonStyle.Filled,
                    colors = sheetFilled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("从相册新选", color = sheetColors.onPrimary, fontWeight = FontWeight.SemiBold)
                }
                MochiButton(
                    onClick = onPickLocalFile,
                    style = MochiButtonStyle.Tonal,
                    colors = sheetTonal,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("导入本地图", color = sheetColors.onSurface, fontWeight = FontWeight.SemiBold)
                }
            }

            if (entries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "暂无历史记录，从相册选择照片后将自动保存编辑进度。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(entries, key = { it.key }) { entry ->
                        HistoryPhotoCard(
                            entry = entry,
                            isActive = entry.key == activeKey,
                            onClick = { onSelect(entry) },
                            onRemove = { onRemove(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryPhotoCard(
    entry: EditedPhotoHistoryEntry,
    isActive: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val timeLabel = remember(entry.updatedAtMs) {
        if (entry.updatedAtMs <= 0L) ""
        else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(entry.updatedAtMs))
    }
    val shape = MochiRoundedRectangle(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isActive) colors.primaryContainer.copy(alpha = 0.45f) else colors.surfaceContainerLow)
            .mochiPressDeform()
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(MochiRoundedRectangle(12.dp))
                .background(colors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (!entry.localUri.isNullOrBlank()) {
                AsyncImage(
                    model = entry.localUri,
                    contentDescription = entry.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    if (entry.isCamera) Icons.Outlined.PhotoCamera else Icons.Outlined.Image,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = entry.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isActive) {
                    Text(
                        text = "当前",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.onPrimaryContainer,
                        modifier = Modifier
                            .clip(MochiCapsule)
                            .background(colors.primaryContainer)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
            val meta = buildList {
                add(if (entry.isCamera) "相机原片" else "本地照片")
                if (entry.editCount > 1) add("${entry.editCount} 步记录")
                if (timeLabel.isNotBlank()) add(timeLabel)
            }.joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            if (entry.summaryTags.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    entry.summaryTags.take(4).forEach { tag ->
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurface,
                            modifier = Modifier
                                .clip(MochiCapsule)
                                .background(colors.surface)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = "移除此历史记录",
                modifier = Modifier.size(18.dp),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}
