package com.nikonlink.app.studio

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.shared.common.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

/** 预览与相册出片共用同一组参数。文件读取和曲线解析在工作线程完成。 */
suspend fun AppSettings.studioExportOptions(context: Context): PreviewShareExporter.ExportOptions = withContext(Dispatchers.IO) {
    val template = ExportTemplates.byId(exportTemplateId)
    val style = ExportStyle.entries.firstOrNull { it.name == exportStyle } ?: ExportStyle.NONE
    val anchor = WatermarkSpec.Anchor.entries.firstOrNull { it.name == exportWatermarkAnchor }
    val watermark = exportWatermarkText.takeIf { it.isNotBlank() && exportWatermarkOpacity > 0 }?.let {
        WatermarkSpec(
            text = it, anchor = anchor ?: WatermarkSpec.Anchor.BOTTOM_RIGHT,
            opacity = exportWatermarkOpacity.coerceIn(0, 100) / 100f
        )
    }
    val curve = exportNp3Curve?.takeIf { exportNp3Strength > 0 }?.split(',')
        ?.takeIf { it.size == 256 }?.mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
        ?.takeIf { it.size == 256 }?.toIntArray()
    PreviewShareExporter.ExportOptions(
        style = if (template == null) style else ExportStyle.NONE,
        template = template,
        brandLogoId = BrandLogos.validId(exportBrandLogoId),
        watermark = watermark,
        grain = exportGrain.coerceIn(0, 100),
        grainCoarseness = exportGrainCoarseness.coerceIn(1, 4),
        grainHighlightShare = exportGrainHighlightShare.coerceIn(0, 100),
        cropAspect = CropMath.Aspect.entries.firstOrNull { it.name == exportCropAspect && it.ratio != null },
        straighten = exportStraighten.coerceIn(-45, 45).toFloat(),
        np3Curve = curve,
        np3Strength = exportNp3Strength.coerceIn(0, 100) / 100f,
        lut = if (exportLutStrength > 0) selectedStudioLut(context, this@studioExportOptions) else null,
        lutStrength = exportLutStrength.coerceIn(0, 100) / 100f,
        filter = CuratedFilters.byId(exportFilterId),
        filterStrength = exportFilterStrength.coerceIn(0, 100)
    )
}

private val anchorLabels = listOf("左上", "上方居中", "右上", "左侧居中", "中心", "右侧居中", "左下", "下方居中", "右下")
private val frameOptions = listOf(
    ExportStyle.NONE.name to "无相框",
    ExportStyle.PARAM_BAR.name to "参数栏",
    ExportStyle.WHITE_BORDER.name to "白边"
) + ExportTemplates.ALL.map { it.id to it.displayName }

@Composable
internal fun ExportPreferences(values: PreferenceSnapshot, settings: AppSettings, openLibrary: () -> Unit) {
    var edit by remember { mutableStateOf(false) }
    val currentFrame = ExportTemplates.byId(values.template)?.id ?: values.style
    PrefSection("JPEG 预览副本") {
        ExportProof(settings)
        PrefDivider()
        val lut = values.lutName?.let { it + " " + values.lutStrength + "%" }
        val np3 = values.np3Name?.let { it + " " + values.np3Strength + "%" }
        val filter = CuratedFilters.byId(values.filterId)?.let { it.name + " " + values.filterStrength + "%" }
        PrefLine(
            Icons.Outlined.Palette, "调色库", listOfNotNull(filter, lut, np3).joinToString(" · ").ifEmpty { "未应用调色" },
            onClick = openLibrary
        )
        PrefDivider()
        PrefChoice(Icons.Outlined.CropOriginal, "相框与版式", currentFrame, frameOptions) { choice ->
            val template = ExportTemplates.byId(choice)
            settings.exportStyle = if (template == null) choice else ExportStyle.NONE.name
            settings.exportTemplateId = template?.id.orEmpty()
        }
        PrefDivider()
        BrandLogoPicker(values.brandLogoId) { settings.exportBrandLogoId = it }
    }
    PrefSection("裁剪与校正") {
        val aspects = listOf("" to "保留原比例") + CropMath.Aspect.entries.filter { it.ratio != null }.map { it.name to it.label }
        PrefChoice(Icons.Outlined.AspectRatio, "裁剪比例", values.crop, aspects) { settings.exportCropAspect = it }
        PrefSlider("水平校正", values.angle, -45..45, "°") { settings.exportStraighten = it }
    }
    PrefSection("文字水印") {
        PrefLine(Icons.Outlined.TextFields, "水印文字", values.watermark.ifBlank { "留空关闭水印" }) { edit = true }
        if (values.watermark.isNotBlank()) {
            PrefDivider()
            PrefChoice(
                Icons.Outlined.GridOn, "位置", values.anchor,
                WatermarkSpec.Anchor.entries.map { it.name to anchorLabels[it.ordinal] }
            ) { settings.exportWatermarkAnchor = it }
            PrefSlider("不透明度", values.opacity) { settings.exportWatermarkOpacity = it }
        }
    }
    PrefSection("胶片颗粒") {
        PrefSlider("颗粒强度", values.grain) { settings.exportGrain = it }
        if (values.grain > 0) {
            PrefSlider("颗粒粗度", values.coarse, 1..4, " px") { settings.exportGrainCoarseness = it }
            PrefSlider("亮部颗粒权重", values.highlights) { settings.exportGrainHighlightShare = it }
        }
    }
    if (edit) PrefTextEditor("水印文字", values.watermark, { edit = false }, allowEmpty = true) {
        settings.exportWatermarkText = it
    }
}

@Composable
private fun ExportProof(settings: AppSettings) {
    val context = LocalContext.current
    val services: StudioPreferenceServices = viewModel()
    var source by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { source = it }
    PrefLine(Icons.Outlined.Preview, "预览出片效果", "选择一张本地 JPEG，按当前偏好生成临时副本") {
        runCatching { picker.launch(arrayOf("image/jpeg")) }.onFailure { context.prefNotice("系统文件选择器不可用") }
    }
    val input = source ?: return
    var image by remember(input) { mutableStateOf<Uri?>(null) }
    var failed by remember(input) { mutableStateOf(false) }
    LaunchedEffect(input) {
        var output: Uri? = null
        try {
            val options = settings.studioExportOptions(context)
            // 关闭预览恰好发生在编码中时，先接住返回的临时 URI，随后由 finally 清理。
            withContext(NonCancellable) {
                output = services.preview.exportPreviewFromUris(
                    listOf(input to "studio-" + System.nanoTime() + ".jpg"), options
                ) { _, _ -> }.uris.firstOrNull()
            }
            image = output
            failed = output == null
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            output?.let { copy ->
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { context.contentResolver.delete(copy, null, null) }
                }
            }
        }
    }
    Dialog(
        onDismissRequest = { source = null },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                failed -> Text("预览失败，请检查图片或调色文件", color = Color.White)
                image != null -> AsyncImage(
                    model = image, contentDescription = "出片效果", modifier = Modifier.fillMaxSize(),
                    onError = { failed = true }
                )
                else -> CircularProgressIndicator(color = Color.White)
            }
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                Box(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp)) {
                    StudioIcon(Icons.Outlined.Close, "关闭预览", { source = null })
                }
            }
        }
    }
}
