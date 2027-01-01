package com.nikonlink.app.studio

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PermMedia
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.gallery.AlbumSource
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.TransferViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AlbumLocalState(
    val access: AlbumAccess,
    val files: List<CameraFile>,
    val loading: Boolean,
    val request: () -> Unit,
    val refresh: () -> Unit,
    val delete: (List<CameraFile>) -> Unit
)

@Composable
internal fun rememberAlbumLocal(
    transfer: TransferViewModel,
    media: AlbumMediaModel,
    source: AlbumSource
): AlbumLocalState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf(context.albumAccess()) }
    val local by transfer.localPhotos.collectAsStateWithLifecycle()
    var available by remember { mutableStateOf<List<CameraFile>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var pending by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val localActive = source == AlbumSource.LOCAL

    fun refresh() {
        access = context.albumAccess()
        revision++
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
    }
    LifecycleResumeEffect(localActive) {
        if (localActive) refresh()
        onPauseOrDispose { }
    }

    LaunchedEffect(localActive, access, revision) {
        loading = false
        if (!localActive) return@LaunchedEffect
        if (access == AlbumAccess.FULL) {
            if (!transfer.isLoading.value) transfer.fetchLocalPhotos()
            return@LaunchedEffect
        }
        loading = true
        try {
            available = media.accessibleMedia()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            available = emptyList()
            transfer.showMessage("未能读取本机媒体，请检查照片和视频权限")
        } finally {
            loading = false
        }
    }

    fun finishDeletion(removed: List<Uri>) {
        pending = arrayListOf()
        scope.launch {
            if (removed.isNotEmpty()) {
                media.forgetLocal(removed)
                transfer.clearSelection()
                transfer.showMessage("已删除 ${removed.size} 个本地文件")
            }
            refresh()
        }
    }

    // Android 10 的系统确认仅授予删除权限，Android 11 起系统直接执行批量删除。
    val confirmation = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val targets = pending.map(Uri::parse)
        if (result.resultCode != Activity.RESULT_OK) {
            pending = arrayListOf()
            refresh()
        } else if (Build.VERSION.SDK_INT >= 30) {
            finishDeletion(targets)
        } else {
            scope.launch {
                val removed = withContext(Dispatchers.IO) {
                    targets.filter { runCatching { context.contentResolver.delete(it, null, null) > 0 }.getOrDefault(false) }
                }
                if (removed.size < targets.size) transfer.showMessage("部分文件需要再次授权，请重新选择")
                finishDeletion(removed)
            }
        }
    }

    fun delete(files: List<CameraFile>) {
        if (files.isEmpty() || pending.isNotEmpty()) return
        val resolver = context.contentResolver
        val uris = files.map { it.mediaUri() }
        pending = uris.map { it.toString() }
        scope.launch {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val request = withContext(Dispatchers.IO) { MediaStore.createDeleteRequest(resolver, uris) }
                    confirmation.launch(IntentSenderRequest.Builder(request.intentSender).build())
                } else {
                    val deleted = mutableListOf<Uri>()
                    for (uri in uris) {
                        try {
                            if (withContext(Dispatchers.IO) { resolver.delete(uri, null, null) } > 0) deleted.add(uri)
                        } catch (error: RecoverableSecurityException) {
                            if (deleted.isNotEmpty()) media.forgetLocal(deleted)
                            pending = listOf(uri.toString())
                            confirmation.launch(IntentSenderRequest.Builder(error.userAction.actionIntent.intentSender).build())
                            return@launch
                        }
                    }
                    if (deleted.size < uris.size) transfer.showMessage("部分文件删除失败，请检查权限")
                    finishDeletion(deleted)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                pending = arrayListOf()
                transfer.showMessage("删除未完成，请检查权限后重试")
                refresh()
            }
        }
    }

    return AlbumLocalState(
        access, if (access == AlbumAccess.FULL) local else available, loading,
        request = { permissions.launch(albumPermissions()) }, refresh = ::refresh, delete = ::delete
    )
}

@Composable
internal fun AlbumPermissionRow(local: AlbumLocalState) {
    val context = LocalContext.current
    if (local.access == AlbumAccess.FULL) return
    StudioGroup(Modifier.fillMaxWidth()) {
        StudioRow(
            Icons.Outlined.PermMedia,
            if (local.access == AlbumAccess.LIMITED) "部分照片和视频可见" else "仅显示应用可访问的文件",
            "可授权读取 N-Link 目录中的更多照片和视频", onClick = local.request
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                context.startActivity(intent)
            }) { Text("系统设置") }
            TextButton(onClick = local.request) { Text("管理权限") }
        }
    }
}
