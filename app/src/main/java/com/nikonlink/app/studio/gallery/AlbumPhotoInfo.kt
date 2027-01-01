@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nikonlink.app.studio

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.camera.gallery.export.ExifText
import com.nikonlink.app.camera.gallery.isPhoto
import com.nikonlink.app.camera.gallery.isProtected
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun AlbumPhotoInfo(
    file: CameraFile,
    uri: Uri?,
    media: AlbumMediaModel,
    partner: CameraFile?,
    canReadRemote: Boolean,
    dismiss: () -> Unit
) {
    val context = LocalContext.current
    var exif by remember(file, uri, canReadRemote, media) { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(file, uri, canReadRemote, media) {
        exif = if (file.isPhoto) {
            withContext(Dispatchers.IO) { photoExif(context, file, uri, media.manager, canReadRemote) }
        } else emptyList()
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("文件信息", style = MaterialTheme.typography.titleLarge)
            Text(file.fileName, style = MaterialTheme.typography.titleMedium)
            if (partner != null) InfoLine("配对文件", partner.fileName)
            InfoLine("大小", albumBytes(file.size))
            file.captureTimeMillis?.let { millis ->
                val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
                InfoLine("文件时间", formatter.format(Instant.ofEpochMilli(millis)))
            }
            if (file.protectionStatus != null) InfoLine("机内保护", if (file.isProtected) "已保护" else "未保护")
            file.rating?.let { InfoLine("机内评级", if (it > 0) "$it 星" else "未评级") }
            val fields = exif
            if (fields == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (fields.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                fields.forEach { (name, value) -> InfoLine(name, value) }
            } else if (file.isPhoto) {
                Text(
                    if (uri == null && !canReadRemote) "连接相机并等待传输结束后可读取拍摄信息。" else "未读到更多拍摄信息。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, Modifier.weight(.34f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(.66f), fontFamily = FontFamily.Monospace)
    }
}

// 仅打开信息面板才读取文件头。照片已落地时优先读取本地文件，避免与队列争用传输通道。
private suspend fun photoExif(
    context: Context,
    file: CameraFile,
    uri: Uri?,
    manager: TransferManager,
    remote: Boolean
): List<Pair<String, String>> {
    val local = uri?.let {
        runCatching { context.contentResolver.openInputStream(it)?.use { input -> ExifInterface(input) } }.getOrNull()
    }
    val exif = local ?: if (remote && !manager.isBulkTransferRunning()) {
        val head = manager.readObjectHead(file, 245760) ?: return emptyList()
        runCatching { ExifInterface(head.inputStream()) }.getOrNull()
    } else null
    if (exif == null) return emptyList()
    return buildList {
        fun field(label: String, tag: String) {
            ExifText.clean(exif.getAttribute(tag))?.let { add(label to it) }
        }
        field("机身", ExifInterface.TAG_MODEL)
        field("镜头", ExifInterface.TAG_LENS_MODEL)
        field("拍摄时间", ExifInterface.TAG_DATETIME_ORIGINAL)
        val width = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0)
        val height = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)
        if (width > 0 && height > 0) add("分辨率" to "$width × $height")
        val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
        if (focal > 0) add("焦距" to String.format(Locale.US, "%.1f mm", focal))
        val aperture = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
        if (aperture > 0) add("光圈" to "f/$aperture")
        val shutter = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        if (shutter > 0) add("快门" to if (shutter < 1) "1/${(1 / shutter).roundToInt()} s" else "$shutter s")
        field("感光度", ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
    }
}
