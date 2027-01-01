package com.nikonlink.app.studio

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.camera.data.PhotoMarkRepository
import com.nikonlink.app.camera.data.TransferRepository
import com.nikonlink.app.camera.gallery.AlbumSource
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.RawJpegPairing
import com.nikonlink.app.camera.gallery.ThumbnailCache
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.gallery.classifyFormat
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.data.PhotoMarkEntity
import com.nikonlink.app.shared.ui.glass.UiFlags
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class AlbumMediaModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val cache: ThumbnailCache,
    val manager: TransferManager,
    private val marks: PhotoMarkRepository,
    private val history: TransferRepository,
    private val settings: AppSettings
) : ViewModel() {
    val downloads = history.observeLocalCopies()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    // 与 TransferViewModel 创建时使用相同的业务开关，过滤到单一格式后也要核算隐藏的搭档。
    val pairsEnabled = UiFlags.rawPairEnabled(context)
    val pairMode get() = settings.rawPairDownloadMode
    val markAutoDownload get() = settings.markAutoDownload

    fun toggleMarks(transfer: TransferViewModel, files: List<CameraFile>, remove: Boolean) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            if (remove) {
                marks.unmark(files)
                transfer.showMessage("已取消 ${files.size} 个标记")
            } else if (files.size == 1) {
                transfer.markFile(files.single())
            } else {
                marks.mark(files)
                if (settings.markAutoDownload && manager.hasActiveSession()) {
                    transfer.downloadSelected(files)
                }
                transfer.showMessage("已标记 ${files.size} 个文件")
            }
        }
    }

    // 只查系统允许本应用读取的 N-Link 媒体。完整授权时由 TransferViewModel 负责查询。
    internal suspend fun accessibleMedia(): List<CameraFile> = withContext(Dispatchers.IO) {
        val result = mutableListOf<CameraFile>()
        val imageGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_MEDIA_IMAGES
        ) == PackageManager.PERMISSION_GRANTED
        val videoGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_MEDIA_VIDEO
        ) == PackageManager.PERMISSION_GRANTED
        val mediaTypes = buildList {
            if (imageGranted) add(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
            if (videoGranted) add(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        }
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        for (mediaType in mediaTypes) {
            context.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                    "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ? AND " +
                    "${MediaStore.Files.FileColumns.IS_PENDING} = 0",
                arrayOf("%/N-Link/%", mediaType.toString()),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getInt(0)
                    val name = cursor.getString(1).orEmpty()
                    val format = if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                        CameraFileFormat.VIDEO
                    } else if (classifyFormat(0, name) == CameraFileFormat.RAW) {
                        CameraFileFormat.RAW
                    } else {
                        CameraFileFormat.JPEG
                    }
                    val taken = (cursor.getLong(4) * 1000).takeIf { it > 0 }
                    result.add(CameraFile(-id, name, cursor.getLong(2), 0, id, format, taken))
                }
            }
        }
        result
    }

    // 系统删除后只回收成功删除的 MediaStore ID 对应的记录，同名文件仍然独立。
    internal suspend fun forgetLocal(uris: List<Uri>) = withContext(Dispatchers.IO) {
        val ids = uris.mapTo(HashSet()) { it.lastPathSegment }
        val recordIds = history.getCompletedRecords().filter { row ->
            val uri = Uri.parse(row.localPath)
            uri.authority == MediaStore.AUTHORITY && uri.lastPathSegment in ids
        }.map { it.id }
        if (recordIds.isNotEmpty()) manager.forgetDownloadRecords(recordIds)
    }
}

internal enum class AlbumAccess { FULL, LIMITED, OWN }

internal fun albumPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
    )
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

internal fun Context.albumAccess(): AlbumAccess {
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    val permissions = albumPermissions()
    return when {
        permissions.take(2).all(::granted) -> AlbumAccess.FULL
        permissions.any(::granted) -> AlbumAccess.LIMITED
        else -> AlbumAccess.OWN
    }
}

internal fun CameraFile.mediaUri(): Uri {
    // accessibleMedia() 和 TransferViewModel.localContentUri() 都从 Files 集合读取，
    // 本地 RAW/受限媒体不一定能通过 Images/Video 的专用集合再次打开。
    return ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), -handle.toLong())
}

internal fun CameraFile.savedUri(downloads: Map<String, com.nikonlink.app.shared.data.TransferRecord>): Uri? {
    val record = downloads[transferKey] ?: return null
    if (record.photoKey != transferKey) return null
    return if (record.localPath.startsWith("/")) Uri.fromFile(File(record.localPath)) else Uri.parse(record.localPath)
}

internal fun albumShareDraft(
    files: List<CameraFile>,
    source: AlbumSource,
    downloads: Map<String, com.nikonlink.app.shared.data.TransferRecord>,
    online: Boolean
): ShareDraft? {
    if (files.isEmpty()) return null
    val local = source == AlbumSource.LOCAL
    val items = files.map { file ->
        val uri = if (local) file.mediaUri() else file.savedUri(downloads)
        if (uri == null && !online) return null
        ShareDraft.ShareItem(
            fileName = file.fileName,
            size = file.size,
            format = file.format,
            cameraFile = file.takeIf { !local && online },
            localUri = uri?.toString()
        )
    }
    return ShareDraft(items, if (local || !online) ShareDraft.Origin.LOCAL else ShareDraft.Origin.CAMERA)
}

internal fun PhotoMarkEntity.albumFile() = CameraFile(
    handle = objectHandle,
    fileName = fileName,
    size = fileSize,
    storageId = storageId,
    formatCode = 0,
    format = classifyFormat(0, fileName),
    captureTimeMillis = captureTime.takeIf { it > 0 }
)

internal fun albumDeleteTargets(
    selected: List<CameraFile>,
    camera: List<CameraFile>,
    paired: Boolean
): List<CameraFile> {
    if (!paired) return selected
    val plan = RawJpegPairing.plan(camera)
    val byHandle = camera.associateBy { it.handle }
    val targets = linkedMapOf<Int, CameraFile>()
    for (file in selected) {
        targets[file.handle] = file
        val twin = plan.jpegOfRaw[file.handle] ?: plan.rawOfJpeg[file.handle] ?: file.pairedJpegHandle
        if (twin != null) byHandle[twin]?.let { targets[it.handle] = it }
    }
    return targets.values.toList()
}

internal fun CameraFile.albumKey() = "$handle:$transferKey"

internal fun albumBytes(bytes: Long): String = when {
    bytes < 0 -> "大小未知"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
}
