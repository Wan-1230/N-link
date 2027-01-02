package com.nikonlink.app.studio

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.gallery.AlbumSource
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.camera.gallery.export.CuratedFilters

@Composable
fun PublishScreen(
    draft: ShareDraft,
    transfer: TransferViewModel,
    onBack: () -> Unit,
    embeddedInColorTab: Boolean = false,
    onOpenHistory: (() -> Unit)? = null,
    historyCount: Int = 0,
    onPickFromAlbum: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    // 导航条目默认工厂未必是 Hilt 工厂，使用宿主 Activity 自带的工厂。
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<ComponentActivity>().first()
    }
    val vm: PublishViewModel = viewModel(viewModelStoreOwner = activity)
    val state by vm.session.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val connected by transfer.cameraReady.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle == Lifecycle.State.RESUMED
    var refresh by remember { mutableIntStateOf(0) }
    var library by rememberSaveable(draft) { mutableStateOf(false) }
    var reset by rememberSaveable { mutableStateOf(false) }
    var confirmShare by rememberSaveable { mutableStateOf(false) }

    val tool = state.activeTool

    // 在「调色」独立工作台内，切去其他 Tab 不调用 vm.close()，保留编辑现场与双层历史
    LaunchedEffect(vm, draft) {
        vm.open(draft)
    }
    DisposableEffect(vm, embeddedInColorTab) {
        onDispose {
            vm.rememberEdits()
            if (!embeddedInColorTab && !activity.isChangingConfigurations) vm.close()
        }
    }
    val back: () -> Unit = {
        if (tool != null) {
            vm.setTool(null)
        } else {
            vm.rememberEdits()
            onBack()
        }
    }
    BackHandler(enabled = progress == null && !library && (!embeddedInColorTab || tool != null), onBack = back)

    if (draft.count == 0) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            StudioEmpty(Icons.Outlined.PhotoLibrary, "没有可出片的文件", "请返回相册选择照片或视频。", "返回相册", onBack)
        }
        return
    }
    if (state.draft != draft) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val edits = state.edits
    val photos = remember(draft) { draft.items.count { it.editable } }
    val originals = if (edits.original) draft.count else draft.count - photos
    val current = state.currentIndex.coerceIn(draft.items.indices)
    val selected = draft.items[current]
    val lutFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importLut(uri)
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.importFolder(uri)
    }
    val curve = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importCurve(uri)
    }
    val logo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importLogo(uri)
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants.values.any { it }) {
            refresh++
            if (!progress?.accessFailures.isNullOrEmpty()) vm.retry()
        } else vm.message("未获得读取权限，请在系统设置中允许访问所选照片或视频。")
    }
    val requestAccess: () -> Unit = {
        val files = progress?.accessFailures?.map { draft.items[it] } ?: listOf(selected)
        val needed = if (Build.VERSION.SDK_INT >= 33) buildList {
            if (files.any { it.format != CameraFileFormat.VIDEO }) add(Manifest.permission.READ_MEDIA_IMAGES)
            if (files.any { it.format == CameraFileFormat.VIDEO }) add(Manifest.permission.READ_MEDIA_VIDEO)
        } else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        permissions.launch(needed.toTypedArray())
    }
    val share: () -> Unit = {
        try {
            sharePublished(context, vm.shareOutputs())
        } catch (_: SecurityException) {
            vm.message("系统未允许共享此文件，请检查文件访问权限。")
        } catch (_: Exception) {
            vm.message("未能打开分享面板，请检查可用应用或减少本次选择数量。")
        }
    }
    LaunchedEffect(progress?.launchShare, resumed) {
        if (resumed && progress?.launchShare == true) share()
    }
    LaunchedEffect(progress?.refreshAlbum, resumed) {
        if (resumed && progress?.refreshAlbum == true) {
            vm.consumeRefresh()
            if (transfer.activeAlbum.value == AlbumSource.LOCAL) transfer.fetchLocalPhotos()
        }
    }

    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val wide = maxWidth >= 760.dp && maxWidth > maxHeight
        val minHeight = if (wide) 360.dp else if (tool == null) 480.dp else 620.dp
        val height = maxOf(maxHeight, minHeight + 164.dp * (scale - 1f))
        val bottomClearance = if (embeddedInColorTab) {
            ui.feice.mochi.navigation.MochiTabScaffoldDefaults.contentBottomPadding()
        } else 0.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).height(height)
                .padding(horizontal = 20.dp).padding(bottom = bottomClearance + 12.dp)
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!embeddedInColorTab) {
                    StudioIcon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", back)
                }
                Column(Modifier.weight(1f).padding(end = 6.dp)) {
                    Text(
                        if (embeddedInColorTab) selected.fileName else "出片",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val origin = if (draft.hasCameraItems) "相机" else "本地"
                    val filter = edits.options.filter?.let { " · ${it.name} ${edits.options.filterStrength}%" } ?: ""
                    val stepTag = if (state.stepCount > 1) " · 历史 ${state.stepIndex}/${state.stepCount}" else ""
                    val subtitle = if (draft.count > 1 && !edits.original) "$origin · ${current + 1}/${draft.count} 张独立编辑$filter$stepTag"
                        else "$origin · ${draft.count} 个文件$filter$stepTag"
                    Text(
                        subtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 第一层单张照片编辑历史：撤销 / 重做
                StudioIcon(Icons.AutoMirrored.Outlined.Undo, "撤销上一步", vm::undo, state.canUndo && !state.busy)
                StudioIcon(Icons.AutoMirrored.Outlined.Redo, "重做下一步", vm::redo, state.canRedo && !state.busy)
                if (draft.count > 1 && photos > 1 && !edits.original) {
                    StudioIcon(Icons.Outlined.DoneAll, "同步当前参数到全部", vm::applyCurrentEditsToAll, !state.busy)
                }
                if (onOpenHistory != null) {
                    StudioIcon(
                        Icons.Outlined.History,
                        if (historyCount > 0) "已编辑照片历史（$historyCount）" else "已编辑照片历史",
                        onOpenHistory,
                    )
                }
                if (onPickFromAlbum != null) {
                    StudioIcon(Icons.Outlined.PhotoLibrary, "从相册选图", onPickFromAlbum)
                }
                if (!edits.original) StudioIcon(Icons.Outlined.RestartAlt, "重置当前照片调整", { reset = true }, !state.busy)
            }
            val preview: @Composable (Modifier) -> Unit = { modifier ->
                PublishPreview(
                    draft, current, edits, vm, connected, tool == PublishTool.CROP, progress != null,
                    refresh, { next ->
                        vm.selectPhoto(next)
                    }, requestAccess, { refresh++ }, modifier
                )
            }
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                PublishTools(
                    draft, state, tool,
                    chooseTool = { next ->
                        if (next != null && next != PublishTool.OUTPUT && !selected.editable) {
                            vm.selectPhoto(draft.items.indexOfFirst { it.editable }.coerceAtLeast(0))
                        }
                        vm.setTool(next)
                    },
                    vm = vm,
                    selectedEditable = selected.editable,
                    openLibrary = { library = true },
                    pickCurve = { curve.launch(arrayOf("*/*")) },
                    pickLogo = { logo.launch(arrayOf("image/*")) },
                    modifier = modifier
                )
            }
            val actions: @Composable () -> Unit = {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                PublishActions(
                    enabled = !state.busy && progress == null,
                    save = { vm.start(save = true) },
                    share = { if (originals > 0 || edits.keepGps) confirmShare = true else vm.start(save = false) }
                )
            }
            if (wide) {
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    preview(Modifier.weight(1.2f).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        controls(Modifier.fillMaxWidth().weight(1f))
                        actions()
                    }
                }
            } else {
                preview(Modifier.fillMaxWidth().weight(1.1f))
                controls(if (tool == null) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().weight(1f))
                actions()
            }
        }
    }

    if (library) PublishLibrary(
        state, vm, importFile = { lutFile.launch(arrayOf("*/*")) }, importFolder = { folder.launch(null) },
        close = { library = false }
    )
    if (reset) {
        AlertDialog(
            onDismissRequest = { reset = false }, title = { Text("重置全部调整？") },
            text = { Text("恢复标准画质，清除取景、调色、相框、品牌 Logo 和水印，并关闭位置保留。") },
            confirmButton = {
                TextButton(onClick = { vm.edit(PublishEdits()); reset = false; vm.setTool(null) }) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { reset = false }) { Text("取消") } }
        )
    }
    if (confirmShare) {
        val notice = buildList {
            if (originals > 0) add("有 $originals 个原文件会保留可读取的元数据，可能包含拍摄位置。")
            if (edits.keepGps && !edits.original) add("已开启保留 GPS，照片副本将包含可读取的拍摄位置。")
        }.joinToString("\n")
        AlertDialog(
            onDismissRequest = { confirmShare = false },
            title = { Text("确认分享内容") }, text = { Text(notice) },
            confirmButton = { TextButton(onClick = { confirmShare = false; vm.start(save = false) }) { Text("继续分享") } },
            dismissButton = { TextButton(onClick = { confirmShare = false; vm.setTool(PublishTool.OUTPUT) }) { Text("检查画质与位置") } }
        )
    }
    progress?.let { PublishProgressDialog(it, edits.keepGps, vm, requestAccess, share) }
    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.message(null) }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { vm.message(null) }) { Text("知道了") } }
        )
    }
}

@Composable
private fun PublishActions(enabled: Boolean, save: () -> Unit, share: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = save, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)) {
            Icon(Icons.Outlined.SaveAlt, null, Modifier.size(20.dp))
            Spacer(Modifier.width(7.dp))
            Text("保存副本")
        }
        Button(onClick = share, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)) {
            Icon(Icons.Outlined.Share, null, Modifier.size(20.dp))
            Spacer(Modifier.width(7.dp))
            Text("分享")
        }
    }
}

private fun sharePublished(context: Context, files: List<PublishOutput>) {
    require(files.isNotEmpty() && files.all { it.uri.scheme == "content" })
    val types = files.map { it.mime }.distinct()
    val family = types.map { it.substringBefore('/') }.distinct().singleOrNull()
    val streams = ArrayList(files.map { it.uri })
    val clip = ClipData("N-Link", types.toTypedArray(), ClipData.Item(streams.first()))
    for (index in 1 until streams.size) clip.addItem(ClipData.Item(streams[index]))
    val send = Intent().apply {
        type = types.singleOrNull() ?: family?.let { "$it/*" } ?: "*/*"
        if (files.size == 1) {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_STREAM, streams.first())
        } else {
            action = Intent.ACTION_SEND_MULTIPLE
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
        }
        clipData = clip
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "分享至").apply {
        clipData = clip
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    })
}
