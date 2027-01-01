package com.nikonlink.app.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.nikonlink.app.camera.gallery.export.BrandLogo
import com.nikonlink.app.camera.gallery.export.BrandLogos

@Composable
internal fun BrandLogoPicker(current: String, onApply: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val selected = BrandLogos.selected(current)
    val detail = if (current == BrandLogos.AUTO) "按照片自动匹配" else selected?.label ?: "关闭"
    PrefLine(
        Icons.Outlined.PhotoCamera, "品牌 Logo", detail,
        trailing = {
            selected?.let { LogoImage(it, Modifier.size(66.dp, 34.dp)) }
            Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    ) { open = true }
    if (open) {
        BrandLogoSheet(current, dismiss = { open = false }) {
            onApply(it)
            open = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrandLogoSheet(current: String, dismiss: () -> Unit, apply: (String) -> Unit) {
    var draft by rememberSaveable(current) { mutableStateOf(BrandLogos.validId(current)) }
    val selected = BrandLogos.selected(draft)
    val colors = MaterialTheme.colorScheme
    val brands = remember { BrandLogos.byBrand.values.toList() }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface,
        dragHandle = null
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.91f).navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("品牌 Logo", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = dismiss, colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant)) {
                    Text("取消")
                }
                Button(onClick = { apply(draft) }, colors = ButtonDefaults.buttonColors(contentColor = CameraBlack)) {
                    Text("应用")
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for ((id, label) in listOf("" to "关闭", BrandLogos.AUTO to "自动匹配")) {
                    FilterChip(
                        selected = draft == id, onClick = { draft = id }, label = { Text(label) },
                        leadingIcon = if (draft == id) ({ Icon(Icons.Outlined.Check, null, Modifier.size(17.dp)) }) else null
                    )
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp), modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(brands, key = { it.first().brand }) { variants ->
                    val first = variants.first()
                    val active = selected?.brand == first.brand
                    val art = selected?.takeIf { active } ?: first
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier.clip(shape)
                            .background(if (active) colors.primaryContainer else colors.surfaceContainerLow)
                            .then(if (active) Modifier.border(2.dp, colors.primary, shape) else Modifier)
                            .selectable(active, role = Role.RadioButton) { if (!active) draft = first.id }
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LogoImage(art, Modifier.fillMaxWidth().height(54.dp))
                        Text(
                            first.brand, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (active) colors.onPrimaryContainer else colors.onSurface
                        )
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (selected == null) {
                    val note = if (draft == BrandLogos.AUTO) "逐张读取照片的相机品牌，无法识别时跳过 Logo。"
                        else "选择品牌可指定款式，或开启自动匹配。"
                    Text(note, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                } else {
                    Text(selected.label, style = MaterialTheme.typography.titleSmall)
                    key(selected.brand) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (variant in BrandLogos.byBrand.getValue(selected.brand)) {
                                val checked = variant.id == draft
                                val shape = RoundedCornerShape(12.dp)
                                Row(
                                    Modifier.clip(shape).background(colors.surfaceContainer)
                                        .then(if (checked) Modifier.border(2.dp, colors.primary, shape) else Modifier)
                                        .selectable(checked, role = Role.RadioButton) { draft = variant.id }
                                        .heightIn(min = 48.dp).padding(start = 6.dp, end = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    LogoImage(variant, Modifier.size(46.dp, 34.dp))
                                    Text(variant.variant, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogoImage(logo: BrandLogo, modifier: Modifier) {
    AsyncImage(
        model = logo.drawable, contentDescription = null,
        modifier = modifier.clip(RoundedCornerShape(9.dp))
            .background(if (logo.white) CameraBlack else Color.White)
            .padding(horizontal = 6.dp, vertical = 5.dp)
    )
}
