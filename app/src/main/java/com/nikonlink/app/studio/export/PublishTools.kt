package com.nikonlink.app.studio

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.AspectRatio
import androidx.compose.material.icons.outlined.BrandingWatermark
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.FilterFrames
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LosslessCrop
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.camera.share.ShareDraft
import kotlin.math.roundToInt

internal enum class PublishTool(val label: String, val icon: ImageVector) {
    OUTPUT("画质", Icons.Outlined.Tune),
    CROP("裁剪", Icons.Outlined.Crop),
    FRAME("相框", Icons.Outlined.FilterFrames),
    COLOR("调色", Icons.Outlined.Palette),
    GRAIN("颗粒", Icons.Outlined.Grain),
    MARK("水印", Icons.Outlined.BrandingWatermark)
}

@Composable
internal fun PublishTools(
    draft: ShareDraft,
    state: PublishSession,
    tool: PublishTool?,
    chooseTool: (PublishTool?) -> Unit,
    vm: PublishViewModel,
    selectedEditable: Boolean,
    openLibrary: () -> Unit,
    pickCurve: () -> Unit,
    pickLogo: () -> Unit,
    modifier: Modifier
) {
    val edits = state.edits
    val photos = remember(draft) { draft.items.count { it.editable } }
    val videos = remember(draft) { draft.items.any { it.canRemux } }
    val tools = when {
        !selectedEditable -> listOf(PublishTool.OUTPUT)
        edits.original -> listOf(PublishTool.OUTPUT)
        edits.lossless -> listOf(PublishTool.OUTPUT, PublishTool.CROP)
        else -> PublishTool.entries
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (option in tools) {
                    val selected = option == tool
                    val tint by animateColorAsState(
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        label = option.label
                    )
                    Column(
                        Modifier.clip(RoundedCornerShape(15.dp))
                            .background(if (selected) tint.copy(.10f) else Color.Transparent)
                            .selectable(selected, role = Role.Tab) { chooseTool(if (selected) null else option) }
                            .widthIn(min = 50.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(option.icon, option.label, tint = tint, modifier = Modifier.size(22.dp))
                        Text(if (photos == 0) "文件" else option.label, style = MaterialTheme.typography.labelMedium, color = tint)
                    }
                }
            }
            if (tool != null) StudioIcon(Icons.Outlined.Check, "完成调整", { chooseTool(null) })
        }
        if (tool == null) {
            val summary = when {
                edits.original -> "原文件 · 保留元数据，可能包含位置"
                else -> buildList {
                    add(edits.quality.label)
                    if (edits.lossless) add("边缘向内对齐 16 像素") else add("${edits.quality.edge} px")
                    add(if (edits.keepGps) "保留可读位置" else "移除位置")
                    if (photos != draft.count) add("另有 ${draft.count - photos} 个原文件，可能含位置")
                }.joinToString(" · ")
            }
            Text(summary, Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            if (!selectedEditable) {
                Text(
                    "当前文件是视频，只支持原文件保存和 MP4/MOV 快速启动优化。",
                    Modifier.padding(horizontal = 4.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else {
            Spacer(Modifier.height(8.dp))
            StudioGroup(Modifier.fillMaxWidth().weight(1f)) {
                key(tool) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (tool == PublishTool.FRAME || tool == PublishTool.MARK) {
                            BrandLogoPicker(edits.options.brandLogoId) { id ->
                                vm.edit(edits.copy(options = edits.options.copy(brandLogoId = id)))
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        when (tool) {
                            PublishTool.OUTPUT -> OutputOptions(edits, photos, draft.count, videos, vm::edit)
                            PublishTool.CROP -> CropOptions(edits, vm::edit)
                            PublishTool.FRAME -> FrameOptions(edits, vm::edit)
                            PublishTool.COLOR -> ColorOptions(edits, openLibrary, pickCurve, vm::edit)
                            PublishTool.GRAIN -> GrainOptions(edits, vm::edit)
                            PublishTool.MARK -> MarkOptions(edits, pickLogo, vm::edit)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OutputOptions(
    edits: PublishEdits, photos: Int, total: Int, videos: Boolean, change: (PublishEdits) -> Unit
) {
    if (photos > 0) {
        val lossless = remember { LosslessCrop.available }
        OptionStrip {
            for (quality in PublishQuality.entries) {
                if (quality == PublishQuality.LOSSLESS && !lossless) continue
                Choice(quality.label, quality == edits.quality) {
                    change(edits.copy(quality = quality, crop = if (quality == PublishQuality.LOSSLESS)
                        edits.crop.copy(angle = 0) else edits.crop))
                }
            }
        }
        val info = when {
            edits.original -> "直接使用原文件，保留原有元数据和位置，暂停所有调整。"
            edits.lossless -> "仅裁剪或整 90° 旋转 JPEG，选区向内对齐 16 像素。调色、相框、品牌 Logo 和水印暂停应用。"
            else -> "JPEG · 处理前长边最多 ${edits.quality.edge} px · 品质 ${edits.quality.quality}%。相框会增加成片尺寸。"
        }
        Hint(info)
        if (!edits.original) {
            Toggle("保留可读取的 GPS 位置", edits.keepGps) { change(edits.copy(keepGps = it)) }
            Hint(if (edits.keepGps) "本次出片保留可读坐标。系统可能隐藏部分照片的定位信息。" else "只复制拍摄参数，移除 GPS 定位。")
        }
    }
    if (photos < total) Hint("其中 ${total - photos} 个文件按原件处理，可能保留位置和其他元数据。")
    if (videos) {
        Toggle("优化视频起播", edits.fastStart) { change(edits.copy(fastStart = it)) }
        Hint("为 MP4、MOV 前置索引，保留音画和元数据。已优化或不兼容时沿用原文件。")
    }
}

@Composable
private fun CropOptions(edits: PublishEdits, change: (PublishEdits) -> Unit) {
    val crop = edits.crop
    fun set(value: PublishCrop) = change(edits.copy(crop = value))
    OptionStrip {
        for (aspect in CropMath.Aspect.entries) {
            val label = if (crop.portrait && aspect.ratio != null) aspect.label.split(':').reversed().joinToString(":")
                else aspect.label
            Choice(label, aspect == crop.aspect) {
                set(crop.copy(aspect = aspect, width = 1f, height = 1f, x = .5f, y = .5f))
            }
        }
    }
    OptionStrip {
        TextButton(onClick = { set(crop.copy(turns = (crop.turns + 1) % 4)) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Outlined.RotateRight, null)
            Text(" 旋转")
        }
        TextButton(
            onClick = { set(crop.copy(portrait = !crop.portrait)) },
            enabled = crop.aspect.ratio != null && crop.aspect != CropMath.Aspect.R1_1,
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Icon(Icons.Outlined.AspectRatio, null)
            Text(" 横竖")
        }
        TextButton(onClick = { set(PublishCrop()) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("复位") }
    }
    Hint("拖动取景框调整位置，拖动右下圆点缩放。")
    val free = crop.aspect == CropMath.Aspect.FREE
    Adjustment(if (free) "宽度" else "保留尺寸", percent(crop.width), 10..100) { set(crop.copy(width = it / 100f)) }
    if (free) Adjustment("高度", percent(crop.height), 10..100) { set(crop.copy(height = it / 100f)) }
    if (!edits.lossless) Adjustment("水平校正", crop.angle, -45..45, "°") { set(crop.copy(angle = it)) }
}

@Composable
private fun FrameOptions(edits: PublishEdits, change: (PublishEdits) -> Unit) {
    val opts = edits.options
    val selected = opts.template
    OptionStrip {
        listOf(ExportStyle.NONE to "无相框", ExportStyle.PARAM_BAR to "参数条", ExportStyle.WHITE_BORDER to "白边参数")
            .forEach { (style, name) ->
                Choice(name, selected == null && opts.style == style) {
                    change(edits.copy(options = opts.copy(style = style, template = null)))
                }
            }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((family, frames) in ExportTemplates.byFamily()) {
            Text(family, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OptionStrip {
                for (frame in frames) {
                    Choice(frame.displayName, frame == selected) {
                        change(edits.copy(options = opts.copy(template = frame, style = ExportStyle.NONE)))
                    }
                }
            }
        }
    }
    if ((selected?.captionBand ?: 0f) > 0f) {
        OutlinedTextField(
            value = opts.customLine.orEmpty(), onValueChange = { change(edits.copy(options = opts.copy(customLine = it.take(80)))) },
            label = { Text("附加文字") }, singleLine = true, modifier = Modifier.fillMaxWidth()
        )
    }
    if ((selected?.captionBand ?: 0f) > 0f || opts.style != ExportStyle.NONE) {
        Hint("机型、镜头、曝光参数和日期取自原片。缩略预览中的信息可能不完整。")
    }
}

@Composable
private fun ColorOptions(
    edits: PublishEdits, openLibrary: () -> Unit, pickCurve: () -> Unit, change: (PublishEdits) -> Unit
) {
    val opts = edits.options
    Text("内置滤镜", style = MaterialTheme.typography.titleSmall)
    OptionStrip {
        Choice("无", opts.filter == null) { change(edits.copy(options = opts.copy(filter = null))) }
        for (filter in CuratedFilters.ALL) {
            Choice(filter.name, opts.filter?.id == filter.id) {
                val strength = if (opts.filterStrength > 0) opts.filterStrength else 100
                change(edits.copy(options = opts.copy(filter = filter, filterStrength = strength)))
            }
        }
    }
    if (opts.filter != null) {
        Adjustment(opts.filter.name, opts.filterStrength) {
            change(edits.copy(options = opts.copy(filterStrength = it)))
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    OptionStrip {
        OutlinedButton(onClick = openLibrary, modifier = Modifier.heightIn(min = 48.dp)) { Text("选择或导入 LUT") }
        if (opts.lut != null) TextButton(onClick = { change(edits.copy(lutEntry = null, options = opts.copy(lut = null))) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("移除调色") }
    }
    if (opts.lut != null) {
        Adjustment(edits.lutEntry?.name ?: "调色强度", percent(opts.lutStrength)) {
            change(edits.copy(options = opts.copy(lutStrength = it / 100f)))
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    OptionStrip {
        OutlinedButton(onClick = pickCurve, modifier = Modifier.heightIn(min = 48.dp)) { Text("导入 NP3 曲线") }
        if (opts.np3Curve != null) TextButton(onClick = { change(edits.copy(curveName = null, options = opts.copy(np3Curve = null))) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("移除曲线") }
    }
    if (opts.np3Curve != null) {
        Adjustment(edits.curveName ?: "曲线强度", percent(opts.np3Strength)) {
            change(edits.copy(options = opts.copy(np3Strength = it / 100f)))
        }
    }
    Hint("内置滤镜先改影调与色彩，再应用尼康 NP3 的亮度曲线和三维 LUT。")
}

@Composable
private fun GrainOptions(edits: PublishEdits, change: (PublishEdits) -> Unit) {
    val opts = edits.options
    Adjustment("颗粒强度", opts.grain) { change(edits.copy(options = opts.copy(grain = it))) }
    Adjustment("粗细", opts.grainCoarseness, 1..4, " px") { change(edits.copy(options = opts.copy(grainCoarseness = it))) }
    Adjustment("亮部权重", opts.grainHighlightShare) { change(edits.copy(options = opts.copy(grainHighlightShare = it))) }
}

@Composable
private fun MarkOptions(edits: PublishEdits, pickLogo: () -> Unit, change: (PublishEdits) -> Unit) {
    val mark = edits.mark
    fun set(next: WatermarkSpec) = change(edits.copy(mark = next))
    if (mark.imagePath == null) {
        OutlinedTextField(
            value = mark.text.orEmpty(), onValueChange = { set(mark.copy(text = it.take(64))) },
            label = { Text("文字水印") }, modifier = Modifier.fillMaxWidth(), singleLine = true
        )
    }
    OptionStrip {
        OutlinedButton(onClick = pickLogo, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Outlined.AddPhotoAlternate, null)
            Text(if (mark.imagePath == null) " 使用图片" else " 更换图片")
        }
        if (mark.hasContent) TextButton(onClick = { set(WatermarkSpec()) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("移除水印")
        }
    }
    if (!mark.hasContent) return
    val anchors = WatermarkSpec.Anchor.entries
    val labels = listOf("左上", "上方", "右上", "左侧", "居中", "右侧", "左下", "下方", "右下")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            anchors.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { anchor ->
                        Choice(labels[anchor.ordinal], mark.anchor == anchor) { set(mark.copy(anchor = anchor)) }
                    }
                }
            }
        }
    }
    Adjustment("不透明度", percent(mark.opacity)) { set(mark.copy(opacity = it / 100f)) }
    val logo = mark.imagePath != null
    Adjustment("相对大小", (mark.sizeRatio * 1000).roundToInt(), if (logo) 20..500 else 10..120, "‰") {
        set(mark.copy(sizeRatio = it / 1000f))
    }
    Adjustment("旋转", mark.rotationDeg.roundToInt(), -180..180, "°") { set(mark.copy(rotationDeg = it.toFloat())) }
    if (!logo) {
        OptionStrip {
            Choice("白字", mark.color == android.graphics.Color.WHITE) { set(mark.copy(color = android.graphics.Color.WHITE)) }
            Choice("黑字", mark.color == android.graphics.Color.BLACK) { set(mark.copy(color = android.graphics.Color.BLACK)) }
        }
        Toggle("投影", mark.shadow) { set(mark.copy(shadow = it)) }
    }
}

private fun percent(value: Float) = (value * 100).roundToInt()

@Composable
private fun OptionStrip(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(if (selected) colors.primary else colors.surfaceContainer, label = label)
    Box(
        Modifier.clip(RoundedCornerShape(14.dp)).background(background)
            .selectable(selected, role = Role.RadioButton, onClick = choose)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 13.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) colors.onPrimary else colors.onSurface, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, toggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = toggle),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Adjustment(
    title: String, value: Int, range: IntRange = 0..100, suffix: String = "%", change: (Int) -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text("$value$suffix", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
    }
    Slider(
        value = value.toFloat(), onValueChange = { change(it.roundToInt()) },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = if (range.last - range.first <= 8) range.last - range.first - 1 else 0
    )
}
