package com.nikonlink.app.studio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nikonlink.app.ui.mochi.NLinkInlineDropdownRow
import com.nikonlink.app.ui.mochi.NLinkSheetOption
import kotlinx.collections.immutable.toImmutableList
import ui.feice.mochi.basic.MochiSwitch
import kotlin.math.roundToInt

@Composable
internal fun PrefSection(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    if (title != null) {
        Text(
            title, Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    StudioGroup(Modifier.fillMaxWidth(), content)
    Spacer(Modifier.height(16.dp))
}

@Composable
internal fun PrefDivider() {
    HorizontalDivider(Modifier.padding(start = 52.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
}

@Composable
internal fun PrefLine(
    icon: ImageVector,
    title: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp)
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = colors.primary)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) trailing()
        else if (onClick != null) Icon(Icons.Outlined.ChevronRight, null, tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun PrefSwitch(
    icon: ImageVector, title: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit
) {
    PrefLine(
        icon, title, detail,
        modifier = Modifier.toggleable(checked, role = Role.Switch, onValueChange = change),
        trailing = {
            // 外层整行已声明 Switch 语义，内层开关清除重复语义节点，避免 TalkBack 双重播报
            Box(Modifier.clearAndSetSemantics {}) {
                MochiSwitch(checked = checked, onCheckedChange = change)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PrefChoice(
    icon: ImageVector,
    title: String,
    current: String,
    choices: List<Pair<String, String>>,
    hint: String? = null,
    select: (String) -> Unit
) {
    // 选项精简（≤ 6 项）时直接使用 Mochi 原生原位 Cover 下拉动效，告别厚重大底栏
    if (choices.size in 2..6) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        val selectedIndex = choices.indexOfFirst { it.first == current }
        val selectedLabel = if (selectedIndex >= 0) choices[selectedIndex].second else "使用默认值"
        val options = remember(choices) {
            choices.map { (_, label) -> NLinkSheetOption(title = label) }.toImmutableList()
        }
        NLinkInlineDropdownRow(
            title = title,
            subtitle = hint,
            value = selectedLabel.substringBefore(" · "),
            expanded = expanded,
            onExpandedChange = { expanded = it },
            options = options,
            selectedIndex = selectedIndex,
            onSelect = { idx -> choices.getOrNull(idx)?.let { select(it.first) } },
        )
        return
    }
    var open by rememberSaveable { mutableStateOf(false) }
    val selected = choices.firstOrNull { it.first == current }?.second ?: "使用默认值"
    PrefLine(icon, title, listOfNotNull(selected, hint).joinToString(" · ")) { open = true }
    if (!open) return
    ModalBottomSheet(
        onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.imePadding().navigationBarsPadding()) {
            Text(title, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp), style = MaterialTheme.typography.titleLarge)
            LazyColumn(Modifier.selectableGroup(), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(choices, key = { it.first }) { (value, label) ->
                val checked = current == value
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(checked, role = Role.RadioButton) {
                            select(value)
                            open = false
                        }.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, Modifier.weight(1f), color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    RadioButton(selected = checked, onClick = null)
                }
            }
            }
        }
    }
}

@Composable
internal fun PrefSlider(
    title: String,
    current: Int,
    range: IntRange = 0..100,
    unit: String = "%",
    save: (Int) -> Unit
) {
    var draft by remember(current) { mutableIntStateOf(current.coerceIn(range)) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text("${draft}${unit}", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = draft.toFloat(),
            onValueChange = { draft = it.roundToInt() },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = if (range.last - range.first <= 10) range.last - range.first - 1 else 0,
            modifier = Modifier.semantics { contentDescription = title },
            onValueChangeFinished = { save(draft) }
        )
    }
}

@Composable
internal fun PrefConfirm(
    title: String,
    message: String,
    confirm: String,
    dismiss: () -> Unit,
    destructive: Boolean = false,
    proceed: () -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(dismiss, Modifier.heightIn(min = 48.dp)) { Text("取消") } },
        confirmButton = {
            TextButton(
                onClick = { dismiss(); proceed() }, modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(confirm, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        }
    )
}

@Composable
internal fun PrefTextEditor(
    title: String, initial: String, dismiss: () -> Unit, allowEmpty: Boolean = false, save: (String) -> Unit
) {
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it.replace('\n', ' ').replace('\r', ' ') },
                singleLine = true, label = { Text(title) }, modifier = Modifier.fillMaxWidth()
            )
        },
        dismissButton = { TextButton(dismiss, Modifier.heightIn(min = 48.dp)) { Text("取消") } },
        confirmButton = {
            TextButton(
                onClick = { save(text.trim()); dismiss() },
                enabled = allowEmpty || text.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("保存") }
        }
    )
}
