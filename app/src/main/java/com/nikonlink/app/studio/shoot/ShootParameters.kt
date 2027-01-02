package com.nikonlink.app.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.camera.params.CameraParam
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.camera.params.IsoCatalog
import com.nikonlink.app.camera.params.ParamApplyResult
import com.nikonlink.app.camera.params.resolvePickerIndex
import com.nikonlink.app.ui.mochi.InstrumentAccentGold
import com.nikonlink.app.ui.mochi.InstrumentSurfaceElevated
import com.nikonlink.app.ui.mochi.NLinkHorizontalDetentDial
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import ui.feice.mochi.shape.MochiRoundedRectangle
import kotlin.math.roundToInt

internal val shootFocusModes = listOf(
    0x8010 to "AF-S 单次", 0x8011 to "AF-C 连续", 0x8012 to "AF-A 自动切换",
    0x8013 to "AF-F 全时", 1 to "MF 手动"
)
internal val shootMeters = listOf(3 to "矩阵测光", 2 to "中央重点", 4 to "点测光", 0x8010 to "高光重点")

internal fun String.shootChinese() = replace("Auto", "自动").replace("Lo", "低感光度")

@Composable
internal fun ShootExposureStrip(
    params: CameraParamsViewModel,
    activeDial: ShootPanel? = null,
    open: (ShootPanel) -> Unit,
) {
    val program by params.exposureProgram.collectAsStateWithLifecycle()
    val aperture by params.aperture.collectAsStateWithLifecycle()
    val shutter by params.shutterSpeed.collectAsStateWithLifecycle()
    val iso by params.iso.collectAsStateWithLifecycle()
    val locked by params.paramsLocked.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        ExposureShortcut(
            ShootPanel.Program, if (locked) "已锁" else "模式",
            program.currentValue.substringBefore(" ").shootChinese(),
            selected = activeDial == ShootPanel.Program,
            open = open,
        )
        ExposureShortcut(
            ShootPanel.Aperture, "光圈", aperture.currentValue,
            selected = activeDial == ShootPanel.Aperture,
            open = open,
        )
        ExposureShortcut(
            ShootPanel.Shutter, "快门", shutter.currentValue,
            selected = activeDial == ShootPanel.Shutter,
            open = open,
        )
        ExposureShortcut(
            ShootPanel.Iso, "ISO", iso.currentValue.removePrefix("ISO ").shootChinese(),
            selected = activeDial == ShootPanel.Iso,
            open = open,
        )
    }
}

@Composable
private fun ExposureShortcut(
    panel: ShootPanel,
    label: String,
    value: String,
    selected: Boolean,
    open: (ShootPanel) -> Unit,
) {
    val shape = MochiRoundedRectangle(14.dp)
    Column(
        Modifier
            .widthIn(min = 72.dp)
            .heightIn(min = 54.dp)
            .clip(shape)
            .background(if (selected) InstrumentAccentGold.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.05f))
            .then(
                if (selected) Modifier.border(1.dp, InstrumentAccentGold.copy(alpha = 0.65f), shape)
                else Modifier
            )
            .clickable { open(panel) }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) InstrumentAccentGold else Color(0xFFA0A6B2),
        )
        Text(
            value, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold, color = if (selected) InstrumentAccentGold else Color.White
        )
    }
}

/**
 * 拍摄页与全屏监看页共用的内联横向磁吸棘轮拨盘：
 * 点选光圈 / 快门 / ISO 直接在曝光舱上方展开（不弹整屏面板、不遮挡取景画面），
 * 支持手指横向磁吸滑动 + ± 单档微调 + 右侧一键切进手输/B 门完整面板。
 */
@Composable
internal fun ShootInlineDetentDial(
    panel: ShootPanel,
    params: CameraParamsViewModel,
    session: ShootSession,
    editable: Boolean,
    onOpenFullSheet: () -> Unit,
    onClose: () -> Unit,
) {
    val locked by params.paramsLocked.collectAsStateWithLifecycle()
    val canWrite = editable && !locked
    val flow = when (panel) {
        ShootPanel.Aperture -> params.aperture
        ShootPanel.Shutter -> params.shutterSpeed
        else -> params.iso
    }
    val actual by flow.collectAsStateWithLifecycle()
    val apertureOptions by params.apertureOptions.collectAsStateWithLifecycle()
    if (panel == ShootPanel.Aperture) {
        LaunchedEffect(params) {
            runCatching { params.refreshApertureOptions() }
        }
    }
    val values = remember(panel, apertureOptions) {
        when (panel) {
            ShootPanel.Aperture -> apertureOptions
            ShootPanel.Shutter -> params.commonShutterSpeeds
            else -> listOf(IsoCatalog.AUTO_ISO_RAW) + params.commonIsoValues
        }
    }
    if (values.isEmpty()) return

    val labels = remember(panel, values) {
        values.map { raw ->
            when (panel) {
                ShootPanel.Aperture -> params.formatAperture(raw)
                ShootPanel.Shutter -> params.formatShutter(raw)
                else -> if (raw == IsoCatalog.AUTO_ISO_RAW) "自动" else "$raw"
            }
        }.toImmutableList()
    }
    val selectedIndex = remember(panel, values, actual.rawValue) {
        if (panel == ShootPanel.Iso && actual.rawValue != IsoCatalog.AUTO_ISO_RAW) {
            (resolvePickerIndex(params.commonIsoValues, actual.rawValue) + 1).coerceIn(values.indices)
        } else {
            resolvePickerIndex(values, actual.rawValue).coerceIn(values.indices)
        }
    }
    val subtitle = when {
        locked -> "参数已锁定"
        !editable -> "拍摄中暂不可调"
        panel == ShootPanel.Aperture && !params.apertureRangeFromLens -> "通用档位"
        else -> null
    }
    val currentCanWrite by rememberUpdatedState(canWrite)
    val currentValues by rememberUpdatedState(values)
    val shape = MochiRoundedRectangle(18.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(shape)
            .background(InstrumentSurfaceElevated.copy(alpha = 0.94f))
            .border(0.75.dp, Color.White.copy(alpha = 0.10f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        key(panel) {
            NLinkHorizontalDetentDial(
                title = panel.title,
                items = labels,
                selectedIndex = selectedIndex,
                onSelect = { idx ->
                    if (!currentCanWrite) return@NLinkHorizontalDetentDial
                    val raw = currentValues.getOrNull(idx) ?: return@NLinkHorizontalDetentDial
                    if (flow.value.rawValue == raw) return@NLinkHorizontalDetentDial
                    session.changeParameters { manager ->
                        val sent = when (panel) {
                            ShootPanel.Aperture -> manager.setAperture(raw)
                            ShootPanel.Shutter -> manager.setShutterSpeed(raw)
                            else -> manager.setIso(raw)
                        }
                        confirmParameter(sent, flow.value, raw)
                    }
                },
                onClose = onClose,
                subtitle = subtitle,
                trailingActionLabel = if (panel == ShootPanel.Shutter) "手输/B门" else "手输",
                onTrailingAction = onOpenFullSheet,
            )
        }
    }
}

@Composable
internal fun ShootParameters(
    panel: ShootPanel,
    params: CameraParamsViewModel,
    session: ShootSession,
    idle: Boolean,
    open: (ShootPanel) -> Unit,
    close: () -> Unit,
) {
    val locked by params.paramsLocked.collectAsStateWithLifecycle()
    val editable = idle && !locked
    if (panel == ShootPanel.Parameters || locked) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (locked) "参数已锁定" else "参数可调", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            FilledTonalButton(
                onClick = params::toggleLock, enabled = !session.busy, modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Icon(if (locked) Icons.Outlined.LockOpen else Icons.Outlined.Lock, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (locked) "解锁" else "锁定")
            }
        }
        if (locked) ShootHint("锁定后暂停参数写入，已开始的拍摄任务继续执行。")
    }
    if (!idle && !session.busy) ShootHint("当前正在拍摄，结束后可调整参数。")
    when (panel) {
        ShootPanel.Parameters -> ParameterMenu(params, open)
        ShootPanel.Program -> ProgramOptions(params, session, editable)
        ShootPanel.Aperture, ShootPanel.Shutter, ShootPanel.Iso ->
            ExposureOptions(panel, params, session, editable)
        ShootPanel.WhiteBalance, ShootPanel.Focus, ShootPanel.Metering ->
            CameraChoices(panel, params, session, editable)
        ShootPanel.Presets -> ShootPresets(params, session, editable)
        ShootPanel.ManualFocus -> ManualFocus(params, session, editable, close)
        else -> Unit
    }
}

@Composable
private fun ParameterMenu(params: CameraParamsViewModel, open: (ShootPanel) -> Unit) {
    val program by params.exposureProgram.collectAsStateWithLifecycle()
    val aperture by params.aperture.collectAsStateWithLifecycle()
    val shutter by params.shutterSpeed.collectAsStateWithLifecycle()
    val iso by params.iso.collectAsStateWithLifecycle()
    val compensation by params.evCompensation.collectAsStateWithLifecycle()
    val whiteBalance by params.whiteBalance.collectAsStateWithLifecycle()
    val focus by params.focusMode.collectAsStateWithLifecycle()
    val metering by params.meteringMode.collectAsStateWithLifecycle()
    val items = listOf(
        ShootPanel.Program to program, ShootPanel.Aperture to aperture,
        ShootPanel.Shutter to shutter, ShootPanel.Iso to iso, ShootPanel.WhiteBalance to whiteBalance,
        ShootPanel.Focus to focus, ShootPanel.Metering to metering
    )
    for ((panel, param) in items) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open(panel) },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(panel.title, Modifier.weight(1f))
            Text(
                param.currentValue.shootChinese(),
                Modifier.weight(1.45f),
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (compensation.currentValue != "--") ShootHint("曝光补偿  ${compensation.currentValue} EV · 机身调节")
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    ShootRow(Icons.Outlined.CenterFocusStrong, "手动跟焦", onClick = { open(ShootPanel.ManualFocus) })
    ShootRow(Icons.Outlined.BookmarkBorder, "拍摄预设", onClick = { open(ShootPanel.Presets) })
}

@Composable
private fun ProgramOptions(params: CameraParamsViewModel, session: ShootSession, editable: Boolean) {
    val program by params.exposureProgram.collectAsStateWithLifecycle()
    val unsupported by params.modeSwitchUnsupported.collectAsStateWithLifecycle()
    var choices by remember { mutableStateOf<List<Pair<Int, String>>?>(null) }
    var fallback by remember { mutableStateOf(false) }
    LaunchedEffect(params) {
        val available = try {
            params.readExposureProgramChoices()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        fallback = available.isNullOrEmpty()
        choices = available?.takeIf { it.isNotEmpty() } ?: params.exposureProgramModes
    }
    ShootHint("机身当前为 ${program.currentValue.shootChinese()}")
    if (unsupported) ShootHint("机身未响应远程切换，请转动相机拨盘调整模式。")
    else if (fallback) ShootHint("暂未读取到机身可选模式，以下为通用选项。")
    val list = choices
    if (list == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else {
        list.forEach { (raw, label) ->
            val known = params.describeExposureProgram(raw)
            val title = if (known.startsWith("未知")) label else known
            ParamChoice(title.shootChinese(), program.rawValue == raw, editable && !unsupported) {
                session.changeParameters {
                    if (!params.setExposureProgramResult(raw)) {
                        "相机拒绝切换，请检查机身拨盘"
                    } else {
                        when (val actual = params.confirmExposureProgram(raw)) {
                            raw -> "已切换到 ${title.shootChinese()}"
                            null -> "未读到机身模式，请检查连接"
                            else -> {
                                params.markModeSwitchUnsupported()
                                "机身仍为 ${params.describeExposureProgram(actual).shootChinese()}，请转动拨盘切换"
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParamChoice(title: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Surface(
        onClick = choose, enabled = enabled,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected) Icon(Icons.Outlined.Check, "当前档位", tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun ExposureOptions(
    panel: ShootPanel,
    params: CameraParamsViewModel,
    session: ShootSession,
    editable: Boolean,
) {
    val flow = when (panel) {
        ShootPanel.Aperture -> params.aperture
        ShootPanel.Shutter -> params.shutterSpeed
        else -> params.iso
    }
    val actual by flow.collectAsStateWithLifecycle()
    val options by params.apertureOptions.collectAsStateWithLifecycle()
    var reading by remember { mutableStateOf(panel == ShootPanel.Aperture) }
    if (panel == ShootPanel.Aperture) {
        LaunchedEffect(params) {
            try {
                params.refreshApertureOptions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                session.notice = "镜头信息读取失败，请检查连接"
            } finally {
                reading = false
            }
        }
    }
    val values = remember(panel, options) {
        when (panel) {
            ShootPanel.Aperture -> options
            ShootPanel.Shutter -> params.commonShutterSpeeds
            else -> listOf(IsoCatalog.AUTO_ISO_RAW) + params.commonIsoValues
        }
    }
    fun label(value: Int): String = when (panel) {
        ShootPanel.Aperture -> params.formatAperture(value)
        ShootPanel.Shutter -> params.formatShutter(value)
        else -> if (value == IsoCatalog.AUTO_ISO_RAW) "自动" else "$value"
    }
    fun apply(raw: Int) {
        if (actual.rawValue == raw) return
        session.changeParameters { manager ->
            val sent = when (panel) {
                ShootPanel.Aperture -> manager.setAperture(raw)
                ShootPanel.Shutter -> manager.setShutterSpeed(raw)
                else -> manager.setIso(raw)
            }
            confirmParameter(sent, flow.value, raw)
        }
    }
    Text("当前  ${actual.currentValue.shootChinese()}", style = MaterialTheme.typography.titleMedium)
    if (reading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    if (panel == ShootPanel.Aperture && !params.apertureRangeFromLens) {
        ShootHint("未获取到镜头信息，使用通用档位。")
    }
    if (values.isNotEmpty()) {
        val index = if (panel == ShootPanel.Iso && actual.rawValue != IsoCatalog.AUTO_ISO_RAW) {
            resolvePickerIndex(params.commonIsoValues, actual.rawValue) + 1
        } else resolvePickerIndex(values, actual.rawValue)
        var candidate by remember(values, actual.rawValue) { mutableIntStateOf(index.coerceIn(values.indices)) }
        val list = rememberLazyListState()
        LaunchedEffect(actual, editable, values) {
            candidate = index.coerceIn(values.indices)
            list.scrollToItem((candidate - 1).coerceAtLeast(0))
        }
        LazyRow(Modifier.fillMaxWidth(), state = list, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(values) { _, value ->
                ShootOption(label(value), actual.rawValue == value, editable) { apply(value) }
            }
        }
        if (values.size > 1) {
            Text(
                "候选  ${label(values[candidate])}", color = MaterialTheme.colorScheme.primary,
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.headlineSmall
            )
            Slider(
                value = candidate.toFloat(), onValueChange = { candidate = it.roundToInt().coerceIn(values.indices) },
                valueRange = 0f..values.lastIndex.toFloat(), steps = values.size - 2, enabled = editable,
                onValueChangeFinished = { apply(values[candidate]) }
            )
        }
    }
    if (panel == ShootPanel.Shutter) {
        OutlinedButton(
            onClick = {
                session.changeParameters {
                    when {
                        !params.setShutterBulb() -> "机身拒绝 B 门，请确认拨盘在 M 或 S 档"
                        params.shutterSpeed.value.currentValue != "B门" -> "机身尚未确认 B 门档，请检查拨盘"
                        else -> {
                            session.mode = CaptureMode.Bulb
                            "已选择 B 门，请在拍摄页开启曝光"
                        }
                    }
                }
            },
            enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { Text("切换到 B 门档") }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    var input by rememberSaveable { mutableStateOf("") }
    val hint = when (panel) {
        ShootPanel.Aperture -> "例如 f/2.8、F8"
        ShootPanel.Shutter -> "例如 1/250、0.6、30秒"
        else -> "例如 800、ISO 6400、自动"
    }
    OutlinedTextField(
        value = input, onValueChange = { input = it }, singleLine = true,
        label = { Text("手动输入") }, placeholder = { Text(hint) }, modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = {
            val text = input.trim()
            session.changeParameters {
                val result: ParamApplyResult = when (panel) {
                    ShootPanel.Aperture -> params.applyApertureInput(text)
                    ShootPanel.Shutter -> params.applyShutterInput(text)
                    else -> params.applyIsoInput(text)
                }
                if (!result.ok && !params.paramsLocked.value && result.message.contains("锁定")) {
                    "机身未接受参数，请确认曝光模式和镜头支持"
                } else result.message.shootChinese().replace("auto", "自动")
            }
        },
        enabled = editable && input.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text("应用并匹配最近档位") }
}

private fun confirmParameter(sent: Boolean, actual: CameraParam, target: Int) = when {
    !sent -> "机身未接受${actual.name}，请检查机身模式"
    actual.rawValue == target -> "${actual.name}已设为 ${actual.currentValue.shootChinese()}"
    actual.currentValue == "--" -> "已发送，尚未读到机身参数"
    else -> "机身回读为 ${actual.currentValue.shootChinese()}，请核对档位"
}

@Composable
private fun CameraChoices(
    panel: ShootPanel,
    params: CameraParamsViewModel,
    session: ShootSession,
    editable: Boolean,
) {
    val (flow, choices) = when (panel) {
        ShootPanel.Focus -> params.focusMode to shootFocusModes
        ShootPanel.Metering -> params.meteringMode to shootMeters
        else -> params.whiteBalance to params.whiteBalancePresets
    }
    val actual by flow.collectAsStateWithLifecycle()
    ShootHint("当前  ${actual.currentValue}")
    if (panel == ShootPanel.WhiteBalance) ShootHint("选择色温或手动预设后，具体数值由机身设置。")
    for ((value, name) in choices) {
        ParamChoice(name, actual.rawValue == value, editable) {
            session.changeParameters { manager ->
                val sent = when (panel) {
                    ShootPanel.Focus -> manager.setFocusMode(value)
                    ShootPanel.Metering -> manager.setMeteringMode(value)
                    else -> manager.setWhiteBalance(value)
                }
                confirmParameter(sent, flow.value, value)
            }
        }
    }
}

@Composable
private fun ManualFocus(
    params: CameraParamsViewModel,
    session: ShootSession,
    editable: Boolean,
    close: () -> Unit,
) {
    val focus by params.focusMode.collectAsStateWithLifecycle()
    Text("当前  ${focus.currentValue}")
    if (focus.rawValue != 1) {
        ShootOption("切换至手动对焦", false, editable) {
            session.changeParameters { confirmParameter(it.setFocusMode(1), it.focusMode.value, 1) }
        }
    }
    ShootChoices {
        listOf("微调", "标准", "快速").forEachIndexed { index, label ->
            ShootOption(label, session.focusSpeed == index + 1) { session.focusSpeed = index + 1 }
        }
    }
    ShootHint("在取景画面上按近、远按钮逐步调整焦点，可同时放大检查细节。")
    Button(
        onClick = {
            session.followFocus = true
            close()
        },
        enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text("在取景画面跟焦") }
}
