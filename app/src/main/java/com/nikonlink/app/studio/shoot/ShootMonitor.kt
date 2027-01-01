package com.nikonlink.app.studio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.liveview.GridOverlay
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.liveview.LvLutPreview
import com.nikonlink.app.camera.liveview.PseudoColorLut
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

@Composable
internal fun MonitorSettings(
    session: ShootSession,
    live: LiveViewViewModel,
    open: (ShootPanel) -> Unit,
) {
    val grid by live.gridOverlay.collectAsStateWithLifecycle()
    val aids = session.monitor
    val settings = session.settings
    Text("构图线", style = MaterialTheme.typography.titleMedium)
    ShootChoices {
        GridOverlay.entries.forEach { option ->
            ShootOption(option.displayName, grid == option) { session.selectGrid(option) }
        }
    }
    AidSwitch("安全区", aids.safeArea, "动作安全区 93% · 字幕安全区 90%") {
        settings.safeAreaEnabled = it
        session.monitor = aids.copy(safeArea = it)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    AidSwitch("亮度直方图", aids.histogram) {
        settings.histogramEnabled = it
        session.monitor = aids.copy(histogram = it)
    }
    AidSwitch("RGB 波形", aids.waveform) {
        settings.waveformEnabled = it
        session.monitor = aids.copy(waveform = it)
    }
    AidSwitch("斑马纹", aids.zebra, "标出亮度达到阈值的区域") {
        settings.zebraEnabled = it
        session.monitor = aids.copy(zebra = it)
    }
    if (aids.zebra) {
        Text("亮度阈值  ${aids.zebraIre} IRE")
        Slider(
            value = aids.zebraIre.toFloat(), valueRange = 0f..100f,
            onValueChange = { session.monitor = aids.copy(zebraIre = it.roundToInt()) }
        )
    }
    AidSwitch("峰值对焦", aids.peaking, "红色描边标记高反差细节") {
        settings.peakingEnabled = it
        session.monitor = aids.copy(peaking = it)
    }
    if (aids.peaking) {
        Text("边缘阈值  ${aids.peakThreshold}")
        Slider(
            value = aids.peakThreshold.toFloat(), valueRange = 1f..255f,
            onValueChange = { session.monitor = aids.copy(peakThreshold = it.roundToInt()) }
        )
    }
    AidSwitch("伪彩色", aids.falseColor, "按原始亮度分色，开启时暂时隐藏调色效果") {
        settings.pseudoColorEnabled = it
        session.monitor = aids.copy(falseColor = it)
    }
    if (aids.falseColor) {
        Canvas(Modifier.fillMaxWidth().height(12.dp)) {
            var last = 0f
            for (band in 0 until PseudoColorLut.BAND_COUNT) {
                val edge = size.width * PseudoColorLut.bandUpper(band) / 256f
                drawRect(Color(PseudoColorLut.colorOfBand(band)), Offset(last, 0f), Size(edge - last, size.height))
                last = edge
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ShootHint("暗部")
            ShootHint("中灰")
            ShootHint("高光")
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    ShootRow(
        Icons.Outlined.Palette, "调色预览",
        aids.lut?.let { "${it.name} · ${aids.strength}%" } ?: "原始画面",
        onClick = { open(ShootPanel.Look) }
    )
}

@Composable
internal fun AidSwitch(label: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) ShootHint(detail)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
internal fun LookSettings(session: ShootSession, open: (ShootPanel) -> Unit) {
    val files = LocalContext.current.filesDir
    val store = remember(files) { LutStore(File(files, "luts")) }
    val aids = session.monitor
    var entries by remember { mutableStateOf<List<LutLibrary.Entry>?>(null) }
    var selected by rememberSaveable { mutableStateOf(aids.lut?.id) }
    var strength by rememberSaveable { mutableIntStateOf(aids.strength) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store) {
        entries = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrDefault(emptyList()) }
    }
    val library = entries
    if (library == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val entry = library.firstOrNull { it.id == selected }
    ShootHint("只调整实时取景，照片和视频由机身按原设置保存。")
    ShootOption("原始画面", entry == null, !loading) { selected = null }
    if (library.isEmpty()) ShootHint("调色库为空，请先在调色库中导入 .cube 文件。")
    else {
        for ((category, group) in remember(library) { LutLibrary.byCategory(library) }) {
            Text(category, style = MaterialTheme.typography.titleSmall)
            ShootChoices {
                group.forEach { item ->
                    ShootOption(item.name, entry?.id == item.id, !loading) { selected = item.id }
                }
            }
        }
    }
    if (entry != null) {
        Text("调色强度  $strength%")
        Slider(
            value = strength.toFloat(), valueRange = 0f..100f, enabled = !loading,
            onValueChange = { strength = it.roundToInt() }
        )
    }
    Button(
        onClick = {
            loading = true
            scope.launch {
                try {
                    val table = if (entry == null || strength == 0) null else withContext(Dispatchers.IO) {
                        val lut = store.loadLut(entry) ?: error("LUT")
                        LvLutPreview.bakeLerp(lut::mapRgb, strength / 100f)
                    }
                    session.monitor = aids.copy(
                        lut = entry, strength = strength, table = table,
                        falseColor = if (table != null) false else aids.falseColor
                    )
                    if (table != null) session.settings.pseudoColorEnabled = false
                    open(ShootPanel.Monitor)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    session.notice = "调色文件读取失败，请检查文件后重试"
                } finally {
                    loading = false
                }
            }
        },
        enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text(if (loading) "正在加载" else "应用到取景") }
}
