package com.nikonlink.app.studio

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.ThumbnailCache
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.camera.gallery.export.ExportFrame
import com.nikonlink.app.camera.gallery.export.Mp4Box
import com.nikonlink.app.camera.gallery.export.Mp4Remux
import com.nikonlink.app.camera.share.ShareDraft.ShareItem
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.inject.Inject

internal data class PublishOutput(
    val uri: Uri,
    val mime: String,
    val gps: PreviewShareExporter.GpsPresence? = null,
    val remuxed: Boolean? = null
)

/** 在 IO 线程使用。源文件始终只读，所有临时文件按本次操作单独分配。 */
internal class PublishFiles @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: TransferManager,
    private val thumbnails: ThumbnailCache,
    private val exporter: PreviewShareExporter
) {
    private val resolver = context.contentResolver
    private val cache = File(context.cacheDir, "share/publish")
    private val scratch = File(context.cacheDir, "publish")
    private val emptyExif = ExportFrame.ExifSummary(null, null, null, null, null, null)

    fun prepare() {
        cache.mkdirs()
        scratch.mkdirs()
        // 接收方可以在选择器返回后才打开流，分享文件须跨页面保留。
        val cutoff = System.currentTimeMillis() - 48L * 60 * 60 * 1000
        for (dir in listOf(cache, scratch)) {
            dir.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }

    private fun localUri(path: String): Uri {
        if (path.startsWith('/')) return Uri.fromFile(File(path))
        val uri = Uri.parse(path)
        if (uri.scheme != "content" && uri.scheme != "file") throw PublishFailure("文件地址无效")
        return uri
    }

    private suspend fun findLocal(item: ShareItem, original: Boolean): Uri? {
        val camera = item.cameraFile
        val path = item.localUri?.takeIf { it.isNotBlank() } ?: camera?.let {
            val localPath = runCatching { manager.completedLocalPath(it) }.getOrNull()
            currentCoroutineContext().ensureActive()
            localPath
        } ?: return null
        try {
            val uri = localUri(path)
            val size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                ?: throw FileNotFoundException()
            if (size == 0L) throw FileNotFoundException()
            // 下载设置允许压缩归档。相机原件和无损裁剪必须另行核实实际文件长度。
            if (camera != null && original && camera.size > 0 && size != camera.size) return null
            return uri
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (camera == null) throw e
            return null
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        val job = currentCoroutineContext()
        while (true) {
            job.ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            total += n
        }
        if (total == 0L) throw PublishFailure("源文件为空")
        return total
    }

    private suspend fun copyTo(uri: Uri, target: File) {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException()
        input.use { stream -> target.outputStream().use { copy(stream, it) } }
    }

    private suspend fun <T> withFile(uri: Uri, block: (File) -> T): T {
        if (uri.scheme == "file") return block(File(uri.path ?: throw FileNotFoundException()))
        val temp = File.createTempFile("source_", ".bin", scratch)
        return try {
            copyTo(uri, temp)
            block(temp)
        } finally {
            temp.delete()
        }
    }

    suspend fun preview(item: ShareItem, original: Boolean): PublishPhoto {
        val local = findLocal(item, original)
        if (local != null && item.editable) {
            return withFile(local) { file ->
                val bitmap = PublishRenderer.decode(ImageDecoder.createSource(file), 1280)
                PublishPhoto(bitmap, ExportFrame.readExif(file), PublishRenderer.gps(file))
            }
        }
        if (local != null) {
            val bitmap = runCatching { resolver.loadThumbnail(local, Size(1200, 1200), null) }
                .getOrNull() ?: embeddedPreview(local, item.format)
            if (bitmap != null) return PublishPhoto(bitmap, emptyExif, null, thumbnail = true)
        }
        val camera = item.cameraFile ?: throw PublishFailure("此格式没有可用的预览，可直接导出原文件")
        val cached = thumbnails.get(camera.handle)
        val online = manager.hasActiveSession() && !manager.isBulkTransferRunning()
        val bytes = if (online && (cached == null || maxOf(cached.width, cached.height) < 900)) {
            manager.fetchThumbnail(camera.handle)
        } else null
        val bitmap = bytes?.let {
            runCatching { PublishRenderer.decode(ImageDecoder.createSource(ByteBuffer.wrap(it)), 1280) }.getOrNull()
        } ?: cached ?: throw PublishFailure(if (online) "相机未返回预览" else "请连接相机或等待当前传输完成")
        currentCoroutineContext().ensureActive()
        val head = if (online && item.editable) manager.readObjectHead(camera, 128 * 1024) else null
        val exif = if (head != null) {
            val tmp = File.createTempFile("head_", ".jpg", scratch)
            try {
                tmp.writeBytes(head)
                ExportFrame.readExif(tmp)
            } finally {
                tmp.delete()
            }
        } else emptyExif
        return PublishPhoto(bitmap, exif, null, thumbnail = true)
    }

    private fun embeddedPreview(uri: Uri, format: CameraFileFormat): Bitmap? = runCatching {
        if (format == CameraFileFormat.VIDEO) {
            val video = MediaMetadataRetriever()
            try {
                video.setDataSource(context, uri)
                val w = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
                val h = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
                val scale = minOf(1f, 1200f / maxOf(w, h).coerceAtLeast(1))
                video.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            } finally {
                video.release()
            }
        } else {
            resolver.openInputStream(uri)?.use { ExifInterface(it).thumbnailBitmap }
        }
    }.getOrNull()

    suspend fun output(item: ShareItem, edits: PublishEdits, save: Boolean, directory: String): PublishOutput {
        val original = edits.original || !item.editable
        val local = findLocal(item, original || edits.lossless)
        val name = safeName(item)
        val cameraCopy = if (local == null) {
            val camera = item.cameraFile ?: throw PublishFailure("找不到本地文件")
            if (!manager.hasActiveSession()) {
                throw PublishFailure(if (original || edits.lossless) "本机缺少可核实的原件，请连接相机后重试" else "请连接相机后重试")
            }
            if (manager.isBulkTransferRunning()) throw PublishFailure("相机正在传输，请稍后重试")
            val temp = temporary(name)
            try {
                val ok = manager.downloadPhotoToCache(camera, temp)
                currentCoroutineContext().ensureActive()
                if (!ok || temp.length() == 0L || camera.size > 0 && temp.length() != camera.size) {
                    throw PublishFailure("相机文件接收不完整，请检查连接与剩余空间")
                }
                temp
            } catch (e: Throwable) {
                temp.delete()
                throw e
            }
        } else null
        val source = local ?: Uri.fromFile(requireNotNull(cameraCopy))
        var generated: File? = null
        var remuxedUri: Uri? = null
        var shared = false
        try {
            var mime = mimeType(name, item.format, local)
            val extension = name.substringAfterLast('.', "")
            var fileName = name.substringBeforeLast('.') + "_副本" + if (extension.isBlank()) "" else ".$extension"
            var gps: PreviewShareExporter.GpsPresence? = null
            val optimize = item.canRemux && edits.fastStart
            if (!original) {
                fileName = name.substringBeforeLast('.') + "_出片.jpg"
                mime = "image/jpeg"
                val target = temporary(fileName)
                val partial = AtomicArtifactWriter.partialFor(target)
                try {
                    gps = withFile(source) { PublishRenderer.write(it, partial, edits, context.resources) }
                    AtomicArtifactWriter.commit(partial, target)
                    generated = target
                } catch (e: Throwable) {
                    partial.delete()
                    target.delete()
                    throw e
                }
            } else if (optimize && source.scheme == "content") {
                remuxedUri = exporter.remuxVideoForShare(source, name)
            } else if (optimize) {
                val video = File(requireNotNull(source.path))
                if (runCatching { Mp4Box.readTopLevel(video).isMoovAtEnd }.getOrDefault(false)) {
                    val target = temporary(name.substringBeforeLast('.') + ".mp4")
                    try {
                        if (Mp4Remux.remux(video, target).fastStartApplied) generated = target
                    } catch (_: Mp4Remux.FailureException) {
                        // 不能安全重排时沿用原件，结果页标明实际处理数。
                    } finally {
                        if (generated == null) target.delete()
                    }
                }
            }
            val remuxed = if (optimize) (remuxedUri != null || generated != null) else null
            if (remuxed == true) {
                fileName = name.substringBeforeLast('.') + "_快启.mp4"
                mime = "video/mp4"
            }
            currentCoroutineContext().ensureActive()
            if (!save && generated == null && cameraCopy == null && source.scheme == "file") {
                val target = temporary(name)
                generated = target
                copyTo(source, target)
            }
            val outputFile = generated ?: cameraCopy
            val resultUri = when {
                save -> saveCopy(outputFile?.let(Uri::fromFile) ?: remuxedUri ?: source, fileName, mime, directory)
                outputFile != null -> FileProvider.getUriForFile(context, context.packageName + ".fileprovider", outputFile)
                else -> remuxedUri ?: source
            }
            shared = !save
            return PublishOutput(resultUri, mime, gps, remuxed)
        } finally {
            if (!shared || generated != null) cameraCopy?.delete()
            if (!shared) {
                generated?.delete()
                remuxedUri?.let { runCatching { resolver.delete(it, null, null) } }
            }
        }
    }

    private fun temporary(name: String): File {
        val ext = name.substringAfterLast('.', "").takeIf { it.length in 1..10 } ?: "bin"
        return File.createTempFile(name.substringBeforeLast('.').take(48).padEnd(3, '_') + "_", ".$ext", cache)
    }

    private fun safeName(item: ShareItem): String = item.fileName.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""[\p{Cntrl}:*?"<>|]"""), "_").trim(' ', '.').takeLast(78).ifBlank { "N-Link" }

    private fun mimeType(name: String, format: CameraFileFormat, local: Uri?): String {
        val known = local?.takeIf { it.scheme == "content" }?.let { runCatching { resolver.getType(it) }.getOrNull() }
        if (known != null && (known.startsWith("image/") || known.startsWith("video/"))) return known
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (format) {
            CameraFileFormat.RAW -> "image/x-" + when (ext) {
                "nef", "nrw" -> "nikon-$ext"
                "cr2" -> "canon-cr2"
                "arw" -> "sony-arw"
                else -> "adobe-dng"
            }
            CameraFileFormat.JPEG -> "image/jpeg"
            CameraFileFormat.VIDEO -> if (ext == "mov") "video/quicktime" else "video/mp4"
            CameraFileFormat.OTHER -> "application/octet-stream"
        }
    }

    private suspend fun saveCopy(source: Uri, name: String, mime: String, directory: String): Uri {
        val download = directory == AppSettings.SAVE_PATH_DOWNLOAD ||
            !(mime.startsWith("video/") || mime.startsWith("image/"))
        val collection = when {
            download -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val root = if (download) Environment.DIRECTORY_DOWNLOADS else Environment.DIRECTORY_DCIM
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$root/N-Link")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val input = resolver.openInputStream(source) ?: throw FileNotFoundException()
        return input.use { stream ->
            try {
                insertCopy(collection, values, stream)
            } catch (_: SecurityException) {
                throw PublishFailure("系统拒绝写入副本，请检查保存目录")
            }
        }
    }

    private suspend fun insertCopy(collection: Uri, values: ContentValues, stream: InputStream): Uri {
        val uri = resolver.insert(collection, values) ?: throw PublishFailure("系统拒绝创建副本")
        try {
            val output = resolver.openOutputStream(uri) ?: throw PublishFailure("无法写入副本")
            output.use { copy(stream, it) }
            currentCoroutineContext().ensureActive()
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw PublishFailure("副本未能保存")
            return uri
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
