package com.nikonlink.app.studio

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.ThumbnailCache
import com.nikonlink.app.camera.liveview.LiveViewManager
import com.nikonlink.app.camera.location.CameraLocationSyncManager
import com.nikonlink.app.device.connect.CompatRules
import com.nikonlink.app.device.connect.PreflightGate
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.shared.common.AppEventLogger
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.metrics.BaselineMetrics
import com.nikonlink.app.shared.metrics.DiagnosticSummary
import com.nikonlink.app.shared.metrics.EvidencePack
import com.nikonlink.app.shared.metrics.PackageSelfCheck
import com.nikonlink.app.shared.privacy.DiagnosticsDisclosure
import com.nikonlink.app.shared.update.FailReason
import com.nikonlink.app.shared.update.UpdateChecker
import com.nikonlink.app.shared.update.UpdateResult
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import javax.inject.Inject

internal enum class PreferenceReport(val title: String) {
    SUMMARY("诊断摘要"), METRICS("运行指标"), EVIDENCE("监看与对焦记录"), LOGS("完整诊断日志")
}

@HiltViewModel
internal class StudioPreferenceServices @Inject constructor(
    @ApplicationContext private val context: Context,
    val checker: UpdateChecker,
    val location: CameraLocationSyncManager,
    val rules: CompatRules,
    val preflight: PreflightGate,
    val preview: PreviewShareExporter,
    private val thumbnails: ThumbnailCache,
    private val logger: AppEventLogger,
    private val settings: AppSettings,
    private val metrics: BaselineMetrics,
    private val monitor: LiveViewManager,
    private val session: PtpSessionManager
) : ViewModel() {
    private val installed = context.packageManager.getPackageInfo(context.packageName, 0)
    val version: String = installed.versionName.orEmpty()
    private val checkingState = MutableStateFlow(false)
    val checking = checkingState.asStateFlow()
    private val updateState = MutableStateFlow<UpdateResult?>(null)
    val update = updateState.asStateFlow()
    private val packageState = MutableStateFlow<String?>(null)
    val packageInfo = packageState.asStateFlow()
    private val savingState = MutableStateFlow(false)
    val saving = savingState.asStateFlow()

    fun checkForUpdate() {
        if (checkingState.value) return
        checkingState.value = true
        updateState.value = null
        viewModelScope.launch {
            try {
                updateState.value = checker.check(version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                updateState.value = UpdateResult.Failed(FailReason.NETWORK)
            } finally {
                checkingState.value = false
            }
        }
    }

    fun inspectPackage() {
        if (packageState.value != null) return
        packageState.value = "正在读取本机安装包…"
        viewModelScope.launch(Dispatchers.IO) {
            val app = context.applicationInfo
            val file = File(app.sourceDir)
            val digest = PackageSelfCheck.sha256(file)
            if (digest == null) {
                packageState.value = null
                withContext(Dispatchers.Main) { context.prefNotice("读取安装包失败，请重试") }
                return@launch
            }
            packageState.value = PackageSelfCheck.describe(
                version, installed.longVersionCode.toInt(), app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
                file.length(), digest, installed.lastUpdateTime
            ).replace(PackageSelfCheck.fingerprint(digest) + "…", PackageSelfCheck.fingerprint(digest, 64))
        }
    }

    fun clearThumbnails() {
        viewModelScope.launch {
            val cleared = withContext(Dispatchers.IO) { runCatching { thumbnails.clear() }.isSuccess }
            context.prefNotice(if (cleared) "已清理缩略图缓存" else "清理失败，请重试")
        }
    }

    // 授权快照只说明当前状态，撤回授权后无法据此推断之前是否上传过文件。
    fun disclosure(): String = DiagnosticsDisclosure.text(settings.dataHandoffs())
        .replace("未授权 = 本机从未向该接收方传过数据", "仅表示当前授权状态")

    suspend fun report(type: PreferenceReport): String = withContext(Dispatchers.IO) {
        when (type) {
            PreferenceReport.SUMMARY -> {
                val log = logger.logFileList().asReversed().joinToString("\n") { it.readText() }
                DiagnosticSummary.summarize(log, monitor.afCalibrationReport())
            }
            PreferenceReport.METRICS -> metrics.render()
            PreferenceReport.EVIDENCE -> {
                val online = session.isConnected()
                val data = EvidencePack.Input(
                    device = if (online) CameraModelCatalog.official(raw = session.lastDeviceModel).orEmpty() else "",
                    capturedAt = LocalDateTime.now().withNano(0).toString(),
                    afCalibration = monitor.afCalibrationVerdicts(),
                    afMatrix = monitor.afConsistencyMatrix(),
                    lvProfile = monitor.lvProfileSnapshot(),
                    advertisedOpcodes = session.lastSupportedOperations.takeIf { online }
                )
                EvidencePack.render(data)
                    .replace("N-Link v4.1 真机证据包", "N-Link 监看与对焦记录")
                    .replace(Regex("(?m)^\\| 版本 .*"), "| 版本 | $version |")
            }
            PreferenceReport.LOGS -> {
                val pack = logger.packLogsForExport() ?: error("缺少日志")
                disclosure() + "\n" + metrics.render() + "\n" + pack.readText()
            }
        }
    }

    fun saveReport(type: PreferenceReport, uri: Uri) {
        if (savingState.value) return
        savingState.value = true
        viewModelScope.launch {
            try {
                val text = report(type)
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                }
                context.prefNotice("已保存" + type.title)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                context.prefNotice("保存失败，请检查日志、存储空间或文件访问权限")
            } finally {
                savingState.value = false
            }
        }
    }
}
