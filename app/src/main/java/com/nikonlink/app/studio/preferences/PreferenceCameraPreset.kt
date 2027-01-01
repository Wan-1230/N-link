package com.nikonlink.app.studio

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.gallery.export.Np3
import com.nikonlink.app.camera.gallery.export.PictureControlSlot
import com.nikonlink.app.camera.gallery.export.PictureControlWriter
import com.nikonlink.app.camera.gallery.export.PtpPictureControlChannel
import com.nikonlink.app.device.connect.ConnFlags
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.ptp.PtpConstants
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.ptp.PtpSessionState
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal data class CameraPresetTarget(
    val generation: Int,
    val model: String,
    val preset: String,
    val content: ByteArray,
    val family: PictureControlSlot.Family,
    val selection: PictureControlWriter.Selection
)

@HiltViewModel
internal class StudioCameraPreset @Inject constructor(
    @ApplicationContext private val context: Context,
    private val session: PtpSessionManager,
    private val flags: ConnFlags,
    private val settings: AppSettings
) : ViewModel() {
    val state = session.sessionState
    val enabled get() = flags.isEnabled(ConnFlags.NP3_WRITE)
    private val channel = PtpPictureControlChannel(session)
    private val writingState = MutableStateFlow(false)
    val writing = writingState.asStateFlow()

    private fun current(generation: Int) = enabled && session.isConnected() &&
        session.connectGeneration == generation && !session.isBulkTransferActive()

    suspend fun inspect(name: String): CameraPresetTarget? = withContext(Dispatchers.IO) {
        val generation = session.connectGeneration
        if (!current(generation)) return@withContext null
        val preset = context.studioNp3File().readFully()
        if (Np3.parse(preset)?.hasCurve != true || settings.exportNp3Name != name) return@withContext null
        val (family, selection) = channel.probe() ?: return@withContext null
        if (!current(generation) || !selection.isUsable || selection.choices.none(PictureControlSlot::isValidSlot)) {
            return@withContext null
        }
        CameraPresetTarget(
            generation, CameraModelCatalog.official(raw = session.lastDeviceModel) ?: "当前 PTP/IP 相机",
            name, preset, family, selection
        )
    }

    fun writeConfirmed(target: CameraPresetTarget, slot: Int) {
        if (writingState.value || !PictureControlSlot.isValidSlot(slot) || slot !in target.selection.choices) return
        writingState.value = true
        viewModelScope.launch {
            try {
                val message = withContext(Dispatchers.IO) {
                    if (!current(target.generation) || settings.exportNp3Name != target.preset ||
                        !context.studioNp3File().readFully().contentEquals(target.content) ||
                        channel.probe() != (target.family to target.selection)
                    ) return@withContext "连接、槽位或预设已变化，请重新检查"
                    val op = channel.asOp()
                    var previous: ByteArray? = null
                    var committed = true
                    val guarded = PictureControlWriter.Op { code, params, payload ->
                        check(current(target.generation))
                        val result = op.invoke(code, params, payload)
                        // 首次读取必须取得可恢复的原内容。写后读失败交由写入器尝试回滚。
                        if (code == PictureControlSlot.OP_READ_SLOT && previous == null) {
                            check(result.first == PtpConstants.RESPONSE_OK && result.second?.isNotEmpty() == true)
                            previous = result.second
                        }
                        if (code == PictureControlSlot.OP_COMMIT_SLOT || code == PictureControlSlot.OP_SLOT_INDEX) {
                            committed = committed && result.first == PtpConstants.RESPONSE_OK
                        }
                        result
                    }
                    try {
                        // 确认后离开页面也要完成同一次写入的提交、回读或回滚。
                        withContext(NonCancellable) {
                            PictureControlWriter.writeSlot(
                                target.selection, target.family, slot, target.content, writeDefault = false, op = guarded
                            )
                        }
                        if (committed) "已写入并回读校验 " + PictureControlSlot.slotName(slot)
                        else "内容回读一致，机身未确认提交，请在相机上核对槽位"
                    } catch (failure: PictureControlWriter.FailureException) {
                        if (failure.reason == PictureControlWriter.Failure.VERIFY_MISMATCH && previous != null) {
                            val restored = PictureControlWriter.readSlotContent(slot, target.family, guarded)
                            if (restored.contentEquals(previous)) "校验失败，已恢复原槽位"
                            else PictureControlWriter.Failure.ROLLBACK_FAILED.label
                        } else failure.reason.label
                    }
                }
                context.prefNotice(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                context.prefNotice("写入未完成，请在相机上核对槽位内容")
            } finally {
                writingState.value = false
            }
        }
    }
}

@Composable
internal fun PreferenceCameraPreset(name: String, libraryBusy: Boolean) {
    val model: StudioCameraPreset = viewModel()
    if (!model.enabled) return
    val session by model.state.collectAsStateWithLifecycle()
    val writing by model.writing.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var checking by remember { mutableStateOf(false) }
    var target by remember(name, session) { mutableStateOf<CameraPresetTarget?>(null) }
    var chosen by remember(target) { mutableStateOf<Int?>(null) }
    val online = session == PtpSessionState.CONNECTED
    val detail = when {
        writing -> "正在写入和校验，请保持连接"
        checking -> "正在读取可用槽位…"
        !online -> "仅支持同一网络 PTP/IP 直连，请在设备页切换连接方式"
        libraryBusy -> "正在处理本机文件"
        else -> "检查机身支持的自定义槽位"
    }
    PrefDivider()
    val inspect: (() -> Unit)? = if (checking || writing || !online || libraryBusy) null else {
        {
            checking = true
            scope.launch {
                try {
                    target = model.inspect(name)
                    if (target == null) context.prefNotice("未找到可写槽位，请检查机身支持、连接或传输状态")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    context.prefNotice("读取失败，请检查连接或重新导入 NP3")
                } finally {
                    checking = false
                }
            }
        }
    }
    PrefLine(Icons.Outlined.CameraAlt, "将 NP3 写入相机", detail, onClick = inspect)
    val device = target ?: return
    val slot = chosen
    if (slot == null) {
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text("选择机身槽位") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(device.model)
                    device.selection.choices.filter(PictureControlSlot::isValidSlot).forEach { option ->
                        val suffix = if (option == device.selection.current) " · 当前使用" else ""
                        Text(
                            PictureControlSlot.slotName(option) + suffix,
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable { chosen = option }.padding(vertical = 14.dp)
                        )
                    }
                }
            },
            confirmButton = { TextButton({ target = null }, Modifier.heightIn(min = 48.dp)) { Text("取消") } }
        )
    } else {
        PrefConfirm(
            "覆盖 " + PictureControlSlot.slotName(slot) + "？",
            "将完整的「" + device.preset + "」写入 " + device.model + "。原有槽位内容将被替换，请保持连接直至回读完成。",
            "确认覆盖", { target = null }, destructive = true
        ) { model.writeConfirmed(device, slot) }
    }
}
