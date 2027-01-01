package com.nikonlink.app.studio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.shared.update.UpdateChecker
import com.nikonlink.app.shared.update.UpdateResult

private const val PHOTO_SOURCE = "https://commons.wikimedia.org/wiki/File:Nikon_Z_6_II_with_Nikkor_Z_24-70mm_F4_S_-_by_Henry_S%C3%B6derlund_(50573312713).jpg"
private const val PHOTO_LICENSE = "https://creativecommons.org/licenses/by/2.0/"

private fun Context.openPrefSite(url: String) {
    val uri = Uri.parse(url)
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) {
        prefNotice("此链接无效，请从项目发布页查看")
        return
    }
    prefLaunch(Intent(Intent.ACTION_VIEW, uri))
}

private fun Context.copyPreferenceText(label: String, value: String) {
    val clipboard = getSystemService(ClipboardManager::class.java)
    if (clipboard != null && runCatching { clipboard.setPrimaryClip(ClipData.newPlainText(label, value)) }.isSuccess) {
        prefNotice(label + "已复制")
    } else prefNotice("复制失败，请手动复制")
}

@Composable
internal fun PreferenceAbout(services: StudioPreferenceServices) {
    val context = LocalContext.current
    val result by services.update.collectAsStateWithLifecycle()
    val checking by services.checking.collectAsStateWithLifecycle()
    val packageInfo by services.packageInfo.collectAsStateWithLifecycle()
    val release = result as? UpdateResult.Available
    val project = UpdateChecker.RELEASES_PAGE_URL.removeSuffix("/releases")
    val summary = when (val state = result) {
        is UpdateResult.Available -> when {
            state.versionUnknown -> "已发现发布版本，需手动比较版本号"
            state.forceUpdate -> "发布者标记为必须更新"
            else -> "发现新版本 " + state.versionLabel
        }
        is UpdateResult.Failed -> state.reason.message
        UpdateResult.UpToDate -> "已是最新稳定版"
        null -> "从 GitHub 检查稳定版"
    }
    PrefSection {
        Text("N-Link", Modifier.padding(start = 20.dp, top = 20.dp), style = MaterialTheme.typography.headlineLarge)
        Text(
            services.version, Modifier.padding(start = 20.dp, top = 4.dp, bottom = 20.dp),
            fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (checking) {
            PrefLine(Icons.Outlined.SystemUpdate, "正在检查更新", trailing = {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            })
        } else {
            PrefLine(Icons.Outlined.SystemUpdate, "检查更新", summary, onClick = services::checkForUpdate)
        }
        PrefDivider()
        PrefLine(Icons.Outlined.OpenInNew, "所有发布版本") { context.openPrefSite(UpdateChecker.RELEASES_PAGE_URL) }
    }
    if (release != null) {
        PrefSection(release.versionLabel) {
            release.publishedAtLabel?.let { PrefLine(Icons.Outlined.Event, "发布日期", it) }
            if (release.notes.isNotBlank()) {
                SelectionContainer {
                    Text(release.notes, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            PrefLine(Icons.Outlined.FileDownload, "打开下载链接") { context.openPrefSite(release.url) }
            release.sha256?.let { digest ->
                PrefDivider()
                PrefLine(Icons.Outlined.Fingerprint, "复制发布包 SHA-256", digest) {
                    context.copyPreferenceText("校验值", digest)
                }
            }
        }
    }
    if (release != null || result !is UpdateResult.UpToDate) {
        val quark = if (release == null) services.checker.cachedQuarkLink() else null
        val baidu = if (release == null) services.checker.cachedBaiduShare() else null
        val quarkUrl = release?.quarkUrl ?: quark?.url
        val baiduUrl = release?.baiduUrl ?: baidu?.first
        if (quarkUrl != null || baiduUrl != null) {
            PrefSection(if (release == null) "上次记录的网盘链接" else "网盘下载") {
                if (quarkUrl != null) {
                    MirrorLink("夸克网盘", quarkUrl, release?.versionLabel ?: quark?.versionLabel, release?.quarkCode ?: quark?.code)
                }
                if (baiduUrl != null) {
                    if (quarkUrl != null) PrefDivider()
                    MirrorLink("百度网盘", baiduUrl, release?.versionLabel ?: baidu?.second, release?.baiduCode ?: Uri.parse(baiduUrl).getQueryParameter("pwd"))
                }
            }
        }
    }
    PrefSection("安装包与支持") {
        if (packageInfo == null) {
            PrefLine(Icons.Outlined.VerifiedUser, "本机安装包校验", "计算已安装 APK 的 SHA-256", onClick = services::inspectPackage)
        } else {
            SelectionContainer {
                PrefLine(Icons.Outlined.VerifiedUser, "本机安装包校验", packageInfo)
            }
        }
        PrefDivider()
        PrefLine(Icons.Outlined.Feedback, "问题反馈", "打开项目问题列表") { context.openPrefSite("$project/issues") }
        PrefDivider()
        PrefLine(Icons.Outlined.Code, "开源项目", "GitHub · MIT 许可") { context.openPrefSite(project) }
    }
    PrefSection("致谢") {
        PrefLine(Icons.Outlined.PhotoCamera, "Nikon Z 6 II · Henry Söderlund", "CC BY 2.0 · Wikimedia Commons") {
            context.openPrefSite(PHOTO_SOURCE)
        }
        PrefDivider()
        PrefLine(Icons.Outlined.Copyright, "查看摄影素材许可", "CC BY 2.0") { context.openPrefSite(PHOTO_LICENSE) }
    }
}

@Composable
private fun MirrorLink(name: String, url: String, version: String?, code: String?) {
    val context = LocalContext.current
    PrefLine(Icons.Outlined.CloudDownload, name, version) { context.openPrefSite(url) }
    if (!code.isNullOrBlank()) {
        PrefLine(Icons.Outlined.ContentCopy, "复制提取码", code) { context.copyPreferenceText("提取码", code) }
    }
}
