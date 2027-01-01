package com.nikonlink.app.shared.common

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 应用设置统一入口（SharedPreferences 封装）。
 *
 * 原实现中设置页只写不读（下载画质/保存路径/连接偏好等均不生效），
 * 现收敛到单一入口供 SettingsFragment 与各业务层共同读写。
 */
@Singleton
class AppSettings @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val PREFS_NAME = "nl_settings"

        const val QUALITY_ORIGINAL = "原图"
        const val QUALITY_COMPRESSED = "压缩"

        const val SAVE_PATH_DCIM = "系统相册"
        const val SAVE_PATH_DOWNLOAD = "Download 目录"

        const val CONN_PREF_USB = "USB 优先"
        const val CONN_PREF_WIFI = "WiFi 优先"

        /** RAW+JPEG 成对下载的三种方式（v2.5 FR-17） */
        const val RAW_PAIR_MODE_BOTH = "成对下载"
        const val RAW_PAIR_MODE_RAW = "只下 RAW"
        const val RAW_PAIR_MODE_JPEG = "只下 JPG"

        /** 「更多动作」按钮的动作模式（模块 3）：间隔拍摄 / B 门长曝光 */
        const val ACTION_INTERVAL = "interval"
        const val ACTION_BULB = "bulb"

        /** 画面模式：联动（相机屏与手机同时显示） */
        const val DISPLAY_MODE_LINKED = "linked"

        /** 画面模式：遥控（手机监看，相机屏熄并显示「已连接到智能设备」） */
        const val DISPLAY_MODE_REMOTE = "remote"

        /** WiFi STA 子模式：相机与手机连接同一 WiFi（默认） */
        const val STA_MODE_SAME_WIFI = "same_wifi"

        /** WiFi STA 子模式：相机连接手机热点（PHONE_HOTSPOT 模式） */
        const val STA_MODE_PHONE_HOTSPOT = "phone_hotspot"

        /** STA 架构 A：PTP/IP 直连（原实现，需要一次性 STA 主机注册） */
        const val STA_ARCH_PTP = "ptp"

        /** STA 架构 B：FTP 推送收图（PRD §4.5 备选；相机主动推给本机，无需注册） */
        const val STA_ARCH_FTP = "ftp"

    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)


    /** 下载画质：原图 / 压缩（仅对 JPG 重编码，RAW 原样） */
    var downloadQuality: String
        get() = prefs.getString("quality", QUALITY_ORIGINAL) ?: QUALITY_ORIGINAL
        set(value) = prefs.edit().putString("quality", value).apply()

    /** 默认保存路径：系统相册（DCIM/N-Link）或 Download 目录（Download/N-Link） */
    var savePath: String
        get() = prefs.getString("save_path", SAVE_PATH_DCIM) ?: SAVE_PATH_DCIM
        set(value) = prefs.edit().putString("save_path", value).apply()

    /** 连接偏好：USB 优先（默认，性能最稳）/ WiFi 优先 */
    var connectionPreference: String
        get() = prefs.getString("conn_pref", CONN_PREF_USB) ?: CONN_PREF_USB
        set(value) = prefs.edit().putString("conn_pref", value).apply()

    /** 5GHz 优先：相机 AP 双频时优先连接 5GHz，失败自动回退 2.4GHz（API ≥ 30 生效） */
    var preferWifi5GHz: Boolean
        get() = prefs.getBoolean("wifi_band_5g_prefer", false)
        set(value) = prefs.edit().putBoolean("wifi_band_5g_prefer", value).apply()

    /**
     * 首次启动的后台运行授权弹窗是否已经问过。
     *
     * 只要弹过一次就置 true（无论用户点「允许」还是「暂不」）：拒绝后不再每次
     * 启动都拦一次，后续入口放在「设置 → 通用设置 → 后台运行」。
     */
    var backgroundRunPromptShown: Boolean
        get() = prefs.getBoolean("background_run_prompt_shown", false)
        set(value) = prefs.edit().putBoolean("background_run_prompt_shown", value).apply()

    /**
     * 亮度直方图开关（优化项 4）：遥控拍摄界面是否显示实时直方图。
     * 默认关闭——直方图是进阶工具，默认铺开会遮挡取景画面。
     */
    var histogramEnabled: Boolean
        get() = prefs.getBoolean("histogram_enabled", false)
        set(value) = prefs.edit().putBoolean("histogram_enabled", value).apply()

    /**
     * 伪彩色开关（v2.5 FR-13）：取景画面上按亮度分档上色。
     *
     * 默认关，同 [histogramEnabled]：进阶工具，默认铺开会挡取景。
     * 但**只有全屏监看页有这个开关**——遥控页没有取景叠加层（网格线也只在那一页），
     * 而伪彩是"盖在画面上的一层"，没有叠加层就没地方画，所以不跟着做成两页。
     * 用户开关存在这里，能不能看见这个开关另由 `UiFlags.TONE_TOOLS` 决定。
     */
    var pseudoColorEnabled: Boolean
        get() = prefs.getBoolean("pseudo_color_enabled", false)
        set(value) = prefs.edit().putBoolean("pseudo_color_enabled", value).apply()

    /**
     * RGB 分量波形开关（v2.5 FR-13 第二件工具）。
     *
     * 与 [pseudoColorEnabled] 同一条闸门（`UiFlags.TONE_TOOLS`）管，默认关。
     * 分开存而不是"影调工具一个开关全管"：波形要多算一次三通道累加，
     * 有人只要伪彩、有人只要波形，绑在一起等于替他们做决定。
     */
    var waveformEnabled: Boolean
        get() = prefs.getBoolean("waveform_enabled", false)
        set(value) = prefs.edit().putBoolean("waveform_enabled", value).apply()

    /**
     * 斑马纹（Zebra）开关（C1）：把亮度超过阈值的区域画成黑白斜纹。
     *
     * 默认关，同 [histogramEnabled]：进阶工具，默认铺开会挡取景。
     * 与波形/伪彩**不共用** `UiFlags.TONE_TOOLS` 闸门——那一条管的是"影调"类
     * （给画面染色、看分布），斑马纹与安全区是**曝光/构图**类，绑在一起会让
     * "只想开安全区"的用户被迫打开影调工具那一整套。
     */
    var zebraEnabled: Boolean
        get() = prefs.getBoolean("zebra_enabled", false)
        set(value) = prefs.edit().putBoolean("zebra_enabled", value).apply()

    /** 峰值对焦（Peaking）开关（C1）：把梯度最大的像素描边，用于手动对焦。默认关，理由同上。 */
    var peakingEnabled: Boolean
        get() = prefs.getBoolean("peaking_enabled", false)
        set(value) = prefs.edit().putBoolean("peaking_enabled", value).apply()

    /** 安全区双框（Safe Area）开关（C1）：动作安全 93% + 字幕安全 90%。默认关，理由同上。 */
    var safeAreaEnabled: Boolean
        get() = prefs.getBoolean("safe_area_enabled", false)
        set(value) = prefs.edit().putBoolean("safe_area_enabled", value).apply()

    /**
     * 成对下载的默认方式（v2.5 FR-17）。常量在类顶部的 companion 里。
     *
     * 默认「成对」：合并显示的意义就是"这一格代表这一次拍摄"，
     * 如果默认只下其中一张，合并就成了偷偷少下东西。
     * 这一项只在 `UiFlags.RAW_PAIR` 打开时出现在设置页——闸门关着时根本不合并不显示，
     * 留一个不生效的模式选择只会让人以为它有用。
     */
    var rawPairDownloadMode: String
        get() = prefs.getString("raw_pair_mode", RAW_PAIR_MODE_BOTH) ?: RAW_PAIR_MODE_BOTH
        set(value) = prefs.edit().putString("raw_pair_mode", value).apply()

    /** 自动下载：相机拍摄新照片后自动同步到手机（需连接就绪） */
    var autoDownload: Boolean
        get() = prefs.getBoolean("auto_download", false)
        set(value) = prefs.edit().putBoolean("auto_download", value).apply()

    /**
     * 相册排序维度（存 AlbumSortDimension 的枚举名）。
     *
     * 以字符串而非枚举存储，是为了让 shared 层不反向依赖 feature 层的排序模型；
     * 读写转换由相册 ViewModel 负责，取到非法值时回退到默认规则
     * （默认「拍摄时间倒序」，即新拍的排最前）。
     */
    var albumSortDimension: String?
        get() = prefs.getString("album_sort_dimension", null)
        set(value) = prefs.edit().putString("album_sort_dimension", value).apply()

    /** 相册排序方向（存 AlbumSortDirection 的枚举名），取值约定同上 */
    var albumSortDirection: String?
        get() = prefs.getString("album_sort_direction", null)
        set(value) = prefs.edit().putString("album_sort_direction", value).apply()

    /**
     * 标记后自动入队下载原图（F1 可选增强，默认关）。
     * 关闭时标记只做「清单」，进「已标记」栏手动批量收片。
     */
    var markAutoDownload: Boolean
        get() = prefs.getBoolean("mark_auto_download", false)
        set(value) = prefs.edit().putBoolean("mark_auto_download", value).apply()

    /**
     * 分享预览副本保留 GPS（F4，默认关）。
     * 默认剥离 GPS 只保留拍摄参数，避免发图暴露位置；开启后按原样保留全部 EXIF。
     */
    var shareKeepGps: Boolean
        get() = prefs.getBoolean("share_keep_gps", false)
        set(value) = prefs.edit().putBoolean("share_keep_gps", value).apply()

    /**
     * 分享出片样式（FR-50）：`NONE` / `PARAM_BAR` / `WHITE_BORDER`。
     * 只影响预览副本，原图始终按原始文件分享；记住上次选择。
     */
    var exportStyle: String
        get() = prefs.getString("export_style", "NONE") ?: "NONE"
        set(value) = prefs.edit().putString("export_style", value).apply()

    /** 已导入 LUT 的显示名（缓存固定为 `filesDir/luts/active.cube`）；null = 未导入 */
    var exportLutName: String?
        get() = prefs.getString("export_lut_name", null)
        set(value) = prefs.edit().putString("export_lut_name", value).apply()

    // ─── v4.1 FR-60/61/63 出片扩展（全部默认空/0 → 旧行为） ───

    /** FR-60：LUT 库当前选中条目的 id（LutStore 索引）；null = 未选 */
    var exportLutId: String?
        get() = prefs.getString("export_lut_id", null)
        set(value) = prefs.edit().putString("export_lut_id", value).apply()

    /** FR-60：LUT 强度 0..100（0 = 旁路；默认 100） */
    var exportLutStrength: Int
        get() = prefs.getInt("export_lut_strength", 100)
        set(value) = prefs.edit().putInt("export_lut_strength", value.coerceIn(0, 100)).apply()

    /** FR-61：相框模板 id（自产模板库 ExportTemplates）；空 = 不用模板 */
    var exportTemplateId: String
        get() = prefs.getString("export_template_id", "") ?: ""
        set(value) = prefs.edit().putString("export_template_id", value).apply()

    var exportBrandLogoId: String
        get() = prefs.getString("export_brand_logo", "").orEmpty()
        set(value) = prefs.edit().putString("export_brand_logo", value).apply()

    /** FR-61：自定义水印文字 */
    var exportWatermarkText: String
        get() = prefs.getString("export_watermark_text", "") ?: ""
        set(value) = prefs.edit().putString("export_watermark_text", value).apply()

    /** FR-61：自定义水印九宫格锚点名 */
    var exportWatermarkAnchor: String
        get() = prefs.getString("export_watermark_anchor", "BOTTOM_RIGHT") ?: "BOTTOM_RIGHT"
        set(value) = prefs.edit().putString("export_watermark_anchor", value).apply()

    /** FR-61：自定义水印不透明度 0..100 */
    var exportWatermarkOpacity: Int
        get() = prefs.getInt("export_watermark_opacity", 85)
        set(value) = prefs.edit().putInt("export_watermark_opacity", value.coerceIn(0, 100)).apply()

    /** FR-62：裁剪比例（CropMath.Aspect 名；空 = 不裁） */
    var exportCropAspect: String
        get() = prefs.getString("export_crop_aspect", "") ?: ""
        set(value) = prefs.edit().putString("export_crop_aspect", value).apply()

    /** FR-62：直线校正角度（-45..45 度；0 = 不校正） */
    var exportStraighten: Int
        get() = prefs.getInt("export_straighten", 0)
        set(value) = prefs.edit().putInt("export_straighten", value.coerceIn(-45, 45)).apply()

    /** FR-64a：已选 NP3 显示名（文件缓存到 filesDir/np3/active.np3） */
    var exportNp3Name: String?
        get() = prefs.getString("export_np3_name", null)
        set(value) = prefs.edit().putString("export_np3_name", value).apply()

    /** FR-64a：NP3 曲线（256 点，逗号分隔；空 = 不用） */
    var exportNp3Curve: String?
        get() = prefs.getString("export_np3_curve", null)
        set(value) = prefs.edit().putString("export_np3_curve", value).apply()

    /** FR-64a：NP3 曲线强度 0..100 */
    var exportNp3Strength: Int
        get() = prefs.getInt("export_np3_strength", 100)
        set(value) = prefs.edit().putInt("export_np3_strength", value.coerceIn(0, 100)).apply()

    /** 内置风格滤镜（内置滤镜规范 50 个 CuratedNp3FilterDefinition）的 id；null = 未选 */
    var exportFilterId: String?
        get() = prefs.getString("export_filter_id", null)
        set(value) = prefs.edit().putString("export_filter_id", value).apply()

    /** 内置滤镜强度 0..100（默认 100；0 = 旁路） */
    var exportFilterStrength: Int
        get() = prefs.getInt("export_filter_strength", 100)
        set(value) = prefs.edit().putInt("export_filter_strength", value.coerceIn(0, 100)).apply()

    /** FR-63：颗粒强度 0..100（0 = 关） */
    var exportGrain: Int
        get() = prefs.getInt("export_grain", 0)
        set(value) = prefs.edit().putInt("export_grain", value.coerceIn(0, 100)).apply()

    /** FR-63：颗粒粗度 1..4（1 = 逐像素，4 = 4×4 一块） */
    var exportGrainCoarseness: Int
        get() = prefs.getInt("export_grain_coarseness", 1)
        set(value) = prefs.edit().putInt("export_grain_coarseness", value.coerceIn(1, 4)).apply()

    /** FR-63：亮部颗粒权重 0..100（默认 35：暗部重、亮部轻） */
    var exportGrainHighlightShare: Int
        get() = prefs.getInt("export_grain_highlight", 35)
        set(value) = prefs.edit().putInt("export_grain_highlight", value.coerceIn(0, 100)).apply()

    /**
     * 向相机发送手机位置（默认关）。
     *
     * 与 [shareKeepGps] 是两条互不相干的链路：
     * - 本项经 PTP 0x9523 写进**相机**，影响相机此后拍摄的照片；
     * - [shareKeepGps] 只决定 App 生成**分享副本**时是否复制原图 GPS。
     * 开关本项不会读取/改写手机里任何照片的 EXIF，也不会改变分享行为。
     */
    var cameraLocationEnabled: Boolean
        get() = prefs.getBoolean("camera_location_enabled", false)
        set(value) = prefs.edit().putBoolean("camera_location_enabled", value).apply()

    /**
     * 拍摄页「更多动作」按钮的当前动作（模块 3）。
     * 单击按钮弹出模式下拉切换并执行；记住用户上次选择，默认间隔拍摄。
     */
    var remoteActionMode: String
        get() = prefs.getString("remote_action_mode", ACTION_INTERVAL) ?: ACTION_INTERVAL
        set(value) = prefs.edit().putString("remote_action_mode", value).apply()

    /** B 门默认曝光时长（秒），定时模式使用；记住上次选择 */
    var bulbDurationSeconds: Int
        get() = prefs.getInt("bulb_duration_seconds", 30)
        set(value) = prefs.edit().putInt("bulb_duration_seconds", value).apply()

    /** 已登记数据交接的授权现状，供诊断导出与设置页读（v2.5 FR-08c/d） */
    fun dataHandoffs(): List<Pair<com.nikonlink.app.shared.privacy.DataHandoff, Boolean>> =
        com.nikonlink.app.shared.privacy.HandoffConsent.snapshot(
            prefs, com.nikonlink.app.shared.privacy.KnownHandoffs.all
        )

    /**
     * 快门次数「云端解析」授权（PRD v2.4 §L4，默认关）。
     *
     * v2.5 FR-08c 起，这条交接的**事实**（给谁、传什么、键名）登记在
     * [com.nikonlink.app.shared.privacy.KnownHandoffs.ShutterCloudAnalysis]，
     * 这里只是它的读写门面。键名沿用 `shutter_cloud_consent` 不变 ——
     * 已经同意过的用户不该因为重构被再问一遍。
     */
    var shutterCloudConsent: Boolean
        get() = com.nikonlink.app.shared.privacy.HandoffConsent.isGranted(
            prefs, com.nikonlink.app.shared.privacy.KnownHandoffs.ShutterCloudAnalysis
        )
        set(value) {
            val handoff = com.nikonlink.app.shared.privacy.KnownHandoffs.ShutterCloudAnalysis
            if (value) {
                com.nikonlink.app.shared.privacy.HandoffConsent.grant(prefs, handoff)
            } else {
                com.nikonlink.app.shared.privacy.HandoffConsent.revoke(prefs, handoff)
            }
        }

    /**
     * 画面模式（连接策略，v1.0.2 用户提议的两档化）。
     * 联动为默认；遥控模式 = 0x90C2(1) 机身控制模式，B 门等远程操作的推荐模式。
     */
    var remoteDisplayMode: String
        get() = prefs.getString("remote_display_mode", DISPLAY_MODE_LINKED) ?: DISPLAY_MODE_LINKED
        set(value) = prefs.edit().putString("remote_display_mode", value).apply()

    /** WiFi STA 子模式（v1.0.2 拆分：两种模式的发现/路由策略不同） */
    var staSubMode: String
        get() = prefs.getString("sta_sub_mode", STA_MODE_SAME_WIFI) ?: STA_MODE_SAME_WIFI
        set(value) = prefs.edit().putString("sta_sub_mode", value).apply()

    /**
     * WiFi STA 的**连接架构**选择（v2.6.3）。
     *
     * 两种架构共用同一个 STA 页面，靠顶部药丸分段控件切换 —— 不新增页面、不新增路由：
     *  · [STA_ARCH_PTP]：PTP/IP 直连，走主机注册；能看相册、遥控、监看，功能全
     *  · [STA_ARCH_FTP]：手机起 FTP 服务器，相机把照片推过来；**无需注册**，
     *    但只有"收图"这一件事（拿不到相册浏览/遥控）
     *
     * 选择持久化：用户上次用哪个架构，下次进来还是哪个。
     * 注意它**只影响 STA 分支**，AP / USB 两条链路完全不读这个值。
     */
    var staArchitecture: String
        get() = prefs.getString("sta_arch", STA_ARCH_PTP) ?: STA_ARCH_PTP
        set(value) = prefs.edit().putString("sta_arch", value).apply()
}
