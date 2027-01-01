@file:OptIn(ExperimentalMaterial3Api::class)

package com.nikonlink.app.studio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.export.CuratedFilterRenderer
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class SampleSpec(val label: String, val left: Float, val top: Float, val right: Float, val bottom: Float)
private data class FilterSample(val label: String, val bitmap: Bitmap)

private val sampleSpecs = listOf(
    SampleSpec("整体构图", 0f, 0f, 1f, 1f),
    SampleSpec("机身细节", .04f, .08f, .74f, .66f),
    SampleSpec("镜头与高光", .22f, .30f, .86f, .94f),
    SampleSpec("暗部层次", .02f, .48f, .58f, .98f),
)

@Composable
internal fun PreferenceFilterPreview(
    currentId: String?,
    currentStrength: Int,
    onApply: (String?, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var draftId by rememberSaveable { mutableStateOf(currentId) }
    var draftStrength by rememberSaveable { mutableIntStateOf(currentStrength.coerceIn(0, 100)) }
    var source by remember { mutableStateOf<List<FilterSample>>(emptyList()) }
    var rendered by remember { mutableStateOf<List<FilterSample>>(emptyList()) }
    var rendering by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val selected = CuratedFilters.byId(draftId)

    LaunchedEffect(Unit) {
        source = withContext(Dispatchers.Default) {
            val image = BitmapFactory.decodeResource(context.resources, R.drawable.studio_camera) ?: return@withContext emptyList()
            val scaled = if (image.width > 960) Bitmap.createScaledBitmap(image, 960, (image.height * 960f / image.width).toInt(), true) else image
            listOf(
                FilterSample("整体构图", scaled),
                FilterSample("机身细节", cropSample(scaled, sampleSpecs[1]) ?: scaled),
                FilterSample("镜头与高光", cropSample(scaled, sampleSpecs[2]) ?: scaled),
                FilterSample("暗部层次", cropSample(scaled, sampleSpecs[3]) ?: scaled),
            )
        }
    }
    LaunchedEffect(source, draftId, draftStrength) {
        if (source.isEmpty()) return@LaunchedEffect
        rendering = true
        error = null
        rendered = withContext(Dispatchers.Default) {
            runCatching {
                source.map { sample ->
                    FilterSample(sample.label, selected?.let { CuratedFilterRenderer.apply(sample.bitmap, it, draftStrength) } ?: sample.bitmap)
                }
            }.getOrElse {
                error = "样张预览失败，请稍后重试"
                emptyList()
            }
        }
        rendering = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Palette, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("风格滤镜", style = MaterialTheme.typography.titleLarge)
                    Text(selected?.name ?: "未应用滤镜", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "取消") }
            }
            Text("选择后会即时更新 4 张代表性成片样张。应用后，出片会使用同一套效果。", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyRow(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "none") {
                    FilterChip(selected = draftId == null, onClick = { draftId = null; draftStrength = 0 }, label = { Text("关闭") }, leadingIcon = if (draftId == null) ({ Icon(Icons.Outlined.Check, null) }) else null)
                }
                items(CuratedFilters.ALL, key = { it.id }) { filter ->
                    FilterChip(selected = draftId == filter.id, onClick = { draftId = filter.id; if (draftStrength <= 0) draftStrength = 100 }, label = { Text(filter.name) }, leadingIcon = if (draftId == filter.id) ({ Icon(Icons.Outlined.Check, null) }) else null)
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                when {
                    rendered.isEmpty() && source.isEmpty() && error == null -> Box(Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    error != null -> Box(Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) { Text(error!!, color = MaterialTheme.colorScheme.error) }
                    else -> SampleGrid(rendered, rendering)
                }
                Spacer(Modifier.height(12.dp))
                if (draftId != null) PrefSlider("滤镜强度", draftStrength, save = { draftStrength = it })
                else Text("关闭滤镜后，样张显示原始画面。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
            }
            Surface(shadowElevation = 8.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("取消") }
                    Button(onClick = { onApply(draftId, draftStrength) }, enabled = !rendering && rendered.isNotEmpty(), modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("应用") }
                }
            }
        }
    }
}

@Composable
private fun SampleGrid(samples: List<FilterSample>, rendering: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        samples.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { sample ->
                    Column(Modifier.weight(1f)) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1.12f).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
                            Image(sample.bitmap.asImageBitmap(), sample.label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            if (rendering) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = .22f)), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp) }
                        }
                        Text(sample.label, Modifier.padding(top = 5.dp, start = 2.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

private fun cropSample(source: Bitmap, spec: SampleSpec): Bitmap? {
    val left = (source.width * spec.left).toInt().coerceIn(0, source.width - 1)
    val top = (source.height * spec.top).toInt().coerceIn(0, source.height - 1)
    val right = (source.width * spec.right).toInt().coerceIn(left + 1, source.width)
    val bottom = (source.height * spec.bottom).toInt().coerceIn(top + 1, source.height)
    return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
}
