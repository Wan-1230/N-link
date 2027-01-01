package com.nikonlink.app.studio

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.params.CameraParameterManager
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.camera.params.IsoCatalog
import com.nikonlink.app.camera.params.ShootingPreset
import com.nikonlink.app.capture.BulbPolicy

@Composable
internal fun ShootPresets(params: CameraParamsViewModel, session: ShootSession, editable: Boolean) {
    val repository = session.presets
    val presets by repository.presets.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf("") }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var applying by rememberSaveable { mutableStateOf<String?>(null) }
    val aperture by params.aperture.collectAsStateWithLifecycle()
    val shutter by params.shutterSpeed.collectAsStateWithLifecycle()
    val iso by params.iso.collectAsStateWithLifecycle()
    val wb by params.whiteBalance.collectAsStateWithLifecycle()
    val focus by params.focusMode.collectAsStateWithLifecycle()
    val meter by params.meteringMode.collectAsStateWithLifecycle()
    val shutterValue = if (shutter.currentValue == "B门") BulbPolicy.SHUTTER_BULB_RAW else shutter.rawValue
    val available = aperture.rawValue > 0 && shutterValue != 0 && iso.rawValue > 0 &&
        wb.rawValue > 0 && focus.rawValue > 0 && meter.rawValue > 0
    OutlinedTextField(
        value = name, onValueChange = { name = it }, label = { Text("预设名称") },
        singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    if (!available) ShootHint("相机参数尚未读全，请在相机与取景中刷新数据后再保存。")
    Button(
        onClick = {
            repository.createPresetFromCurrent(
                name.trim(), aperture.rawValue, shutterValue, iso.rawValue,
                wb.rawValue, focus.rawValue, meter.rawValue
            )
            name = ""
            session.notice = "已保存当前参数"
        },
        enabled = available && name.isNotBlank() && !session.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text("保存当前参数") }
    for (preset in presets) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(preset.name, style = MaterialTheme.typography.titleMedium)
                ShootHint(preset.description(params))
            }
            TextButton(
                onClick = { applying = preset.id }, enabled = editable, modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("应用") }
            ShootIcon(Icons.Outlined.DeleteOutline, "删除${preset.name}", { removing = preset.id }, !session.busy)
        }
    }
    val deleting = presets.find { it.id == removing }
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("删除「${deleting.name}」？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        repository.deletePreset(deleting.id)
                        removing = null
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
            }
        )
    }
    val selected = presets.find { it.id == applying }
    if (selected != null) {
        AlertDialog(
            onDismissRequest = { applying = null },
            title = { Text("应用「${selected.name}」？") },
            text = { Text(selected.description(params) + "\n\n将依次写入并核对六项参数，机身可能只接受其中一部分。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        applying = null
                        val link = session.link
                        session.changeParameters { manager ->
                            params.refreshApertureOptions()
                            manager.applyVerified(selected) { session.link == link }
                        }
                    },
                    enabled = editable, modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("写入相机") }
            },
            dismissButton = {
                TextButton(onClick = { applying = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
            }
        )
    }
}

private fun ShootingPreset.description(params: CameraParamsViewModel): String {
    val shutter = if (shutterSpeed == BulbPolicy.SHUTTER_BULB_RAW) "B 门" else params.formatShutter(shutterSpeed)
    val sensitivity = if (iso == IsoCatalog.AUTO_ISO_RAW) "自动" else iso.toString()
    val wb = params.whiteBalancePresets.firstOrNull { it.first == whiteBalance }?.second ?: "白平衡 $whiteBalance"
    val focus = shootFocusModes.firstOrNull { it.first == focusMode }?.second ?: "对焦 $focusMode"
    val meter = shootMeters.firstOrNull { it.first == meteringMode }?.second ?: "测光 $meteringMode"
    return "${params.formatAperture(aperture)}  ·  $shutter  ·  ISO $sensitivity\n$wb  ·  $focus  ·  $meter"
}

private suspend fun CameraParameterManager.applyVerified(
    preset: ShootingPreset,
    connected: () -> Boolean,
): String {
    val missed = mutableListOf<String>()
    suspend fun check(label: String, apply: suspend () -> Boolean) {
        if (!connected() || paramsLocked.value || !apply()) missed.add(label)
    }
    check("光圈") { setAperture(preset.aperture) && aperture.value.rawValue == preset.aperture }
    check("快门") {
        if (preset.shutterSpeed == BulbPolicy.SHUTTER_BULB_RAW) {
            setShutterBulb() && shutterSpeed.value.currentValue == "B门"
        } else {
            preset.shutterSpeed > 0 && setShutterSpeed(preset.shutterSpeed) &&
                shutterSpeed.value.rawValue == preset.shutterSpeed
        }
    }
    check("感光度") { setIso(preset.iso) && iso.value.rawValue == preset.iso }
    check("白平衡") { setWhiteBalance(preset.whiteBalance) && whiteBalance.value.rawValue == preset.whiteBalance }
    check("对焦") { setFocusMode(preset.focusMode) && focusMode.value.rawValue == preset.focusMode }
    check("测光") { setMeteringMode(preset.meteringMode) && meteringMode.value.rawValue == preset.meteringMode }
    return if (missed.isEmpty()) "已应用「${preset.name}」"
    else "以下参数未确认生效，请核对机身读数：${missed.joinToString("、")}"
}
