package com.nikonlink.app.camera.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CubeLut
import com.nikonlink.app.camera.gallery.export.Np3
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportQueue
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.databinding.ActivityShareBinding
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.NLinkActivity
import com.nikonlink.app.shared.ui.NlFeedback
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.UiFlags
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.InputStream
import javax.inject.Inject

/**
 * 独立分享页（相机相册 / 本地相册 / 大图预览共用）。
 *
 * 设计要点：
 * - 页面先打开，URI 准备放在本页生命周期内完成；不再依赖相册页的一次性 SharedFlow 事件。
 * - 相机源支持「预览副本 / 原图」两种口径；本地源直接分享原图。
 * - 相机已断线时优先使用传输历史里的本地副本，不再一律报"相机未连接"。
 * - 每个目标应用都用显式 Component 启动，并给所有 URI 建 ClipData；
 *   旧实现只给 EXTRA_STREAM + 单个 FLAG，多图/部分接收方拿不到读权限，表现为"分享没反应"。
 */
@AndroidEntryPoint
class ShareActivity : NLinkActivity() {

    companion object {
        private const val EXTRA_TOKEN = "share_token"

        /** FR-76：按住对比期间打在 ImageView 上的标记，用于丢弃迟到的异步加载结果。 */
        private const val HOLD_COMPARE_TAG = "hold_compare"

        /** 常见聊天/社交优先排前面；不在列表里的按名称排。 */
        private val PREFERRED_TARGETS = listOf(
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.tencent.tim",
            "com.sina.weibo",
            "com.alibaba.android.rimet",
            "com.xingin.xhs",
            "com.ss.android.ugc.aweme"
        )

        fun start(context: Context, token: String) {
            context.startActivity(
                Intent(context, ShareActivity::class.java).putExtra(EXTRA_TOKEN, token)
            )
        }
    }

    private enum class Mode { PREVIEW, ORIGINAL }

    private data class Target(
        val packageName: String,
        val label: String,
        val icon: Drawable,
        val activityName: String
    )

    private sealed interface Pending {
        data class Package(val target: Target) : Pending
        data object More : Pending
    }

    private data class PrepareOutcome(
        val uris: List<Uri>,
        val skipped: List<String>,
        val failed: List<String>,
        val failures: List<String>,
        /** FR-08b：源图没有 GPS / 有标签但读不出，各多少张（只提示，不阻断分享） */
        val gpsMissing: Int = 0,
        val gpsUnreadable: Int = 0
    )

    @Inject
    lateinit var draftStore: ShareDraftStore

    @Inject
    lateinit var shareExporter: PreviewShareExporter

    @Inject
    lateinit var transferManager: TransferManager

    @Inject
    lateinit var settings: AppSettings

    private lateinit var binding: ActivityShareBinding
    private lateinit var draft: ShareDraft
    private var mode = Mode.PREVIEW
    private var prepareJob: Job? = null
    private var preparing = false
    private var preparedUris: List<Uri>? = null
    private var preparedMode: Mode? = null
    private var style = ExportStyle.NONE
    private var preparedStyle = ExportStyle.NONE
    private var lut: CubeLut? = null
    private var lutName: String? = null
    private var lutStrength: Float = 1f
    private var preparedOptions: PreviewShareExporter.ExportOptions? = null
    private lateinit var lutStore: LutStore
    private var exportQueue: ExportQueue? = null
    private var pending: Pending? = null
    private var targets: List<Target> = emptyList()

    /** FR-60：导入文件夹（一级子目录=分类）到 LUT 库。 */
    private val lutFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { LutFolderImport.importTree(contentResolver, uri, lutStore) }.getOrNull()
            }
            if (res == null) {
                NlFeedback.show(this@ShareActivity, "读取文件夹失败")
                return@launch
            }
            NlFeedback.show(this@ShareActivity, "已导入 ${res.imported.size} 个 LUT，跳过 ${res.failed} 个")
            if (res.imported.isNotEmpty()) {
                val first = res.imported.first()
                settings.exportLutId = first.id
                loadSelectedLut()
                preparedUris = null
                if (mode == Mode.PREVIEW) startPrepare()
            }
            refreshLutUi()
        }
    }

    /** FR-64a：导入用户自有 .NP3（只解析曲线，不做相机写入）。 */
    private val np3Launcher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching null
                    Np3.parse(bytes)
                }.getOrNull()
            }
            if (parsed == null || !parsed.hasCurve) {
                NlFeedback.show(this@ShareActivity, "不是有效的 NP3，或没有可用的色调曲线")
                return@launch
            }
            runCatching {
                val dir = File(filesDir, "np3").apply { mkdirs() }
                val name = Np3.nameFromFile(uri.lastPathSegment ?: "preset.NP3")
                File(dir, "active.np3").writeText(parsed.curve.joinToString(","))
                settings.exportNp3Name = name
                settings.exportNp3Curve = parsed.curve.joinToString(",")
            }
            NlFeedback.show(this@ShareActivity, "已导入：${parsed.name}")
            onOptionsChanged()
        }
    }

    /** FR-51：用户自备 .cube，本地解析；只缓存一份到 filesDir/luts/active.cube。 */
    private val lutLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val text = contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader().use { it.readText() }
            } ?: error("无法读取文件")
            require(text.length <= 5 * 1024 * 1024) { "文件超过 5MB" }
            val parsed = CubeLut.parse(text) ?: error("不是有效的 .cube 3D LUT")
            val dir = File(filesDir, "luts").apply { mkdirs() }
            File(dir, "active.cube").writeText(text)
            parsed
        }.onSuccess { parsed ->
            lut = parsed
            lutName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "已导入 LUT"
            settings.exportLutName = lutName
            refreshLutUi()
            preparedUris = null
            if (mode == Mode.PREVIEW) startPrepare()
            NlFeedback.show(this, "LUT 已导入：$lutName")
        }.onFailure {
            NlFeedback.show(this, "LUT 导入失败：${it.message ?: "格式不支持"}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShareBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val token = intent.getStringExtra(EXTRA_TOKEN)
        val loaded = token?.let { draftStore.take(it) }
        if (loaded == null || loaded.items.isEmpty()) {
            finish()
            return
        }
        draft = loaded
        mode = if (draft.items.any { it.format == CameraFileFormat.JPEG }) {
            Mode.PREVIEW
        } else {
            Mode.ORIGINAL
        }

        binding.btnClose.setOnClickListener { finish() }
        binding.tvTitle.text = "分享"
        binding.tvSubtitle.text = "共 ${draft.count} 项 · " +
            if (draft.origin == ShareDraft.Origin.CAMERA) "相机相册" else "手机相册"

        style = runCatching { ExportStyle.valueOf(settings.exportStyle) }
            .getOrDefault(ExportStyle.NONE)
        preparedStyle = style
        lutStore = LutStore(File(filesDir, "luts"))
        runCatching { lutStore.migrateLegacy(settings.exportLutName) }
        loadCachedLut()
        lutStrength = settings.exportLutStrength.coerceIn(0, 100) / 100f
        setupQualityChips()
        renderThumbnails()
        binding.targetGrid.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) layoutTargets()
        }
        renderTargets()
        updateQualityUi()
        startPrepare()

        binding.btnMore.setOnClickListener { requestShare(null) }
    }

    override fun onDestroy() {
        prepareJob?.cancel()
        super.onDestroy()
    }

    // ==================== 发送方式 ====================

    private fun setupQualityChips() {
        // 本地照片同样可以生成预览副本与出片样式（Exporter 的 exportPreviewFromUris 支持任意 URI）；
        // 旧逻辑只在「有相机源」时给选项，导致本地照片永远用不到版式/LUT。
        val canPreview = draft.items.any { it.format == CameraFileFormat.JPEG }
        binding.groupQuality.visibility = if (canPreview) View.VISIBLE else View.GONE
        binding.chipPreview.isEnabled = canPreview
        binding.chipPreview.alpha = if (canPreview) 1f else 0.5f
        binding.chipPreview.setOnClickListener {
            if (canPreview) switchMode(Mode.PREVIEW)
        }
        binding.chipOriginal.setOnClickListener { switchMode(Mode.ORIGINAL) }
        if (!canPreview) mode = Mode.ORIGINAL
        setupStyleChips()
    }

    /**
     * 出片样式（FR-50/51）：只影响预览副本。切换即重算，避免继续分享旧样式的 URI。
     */
    private fun setupStyleChips() {
        val chips = listOf(
            binding.chipStyleNone to ExportStyle.NONE,
            binding.chipStyleParam to ExportStyle.PARAM_BAR,
            binding.chipStyleBorder to ExportStyle.WHITE_BORDER
        )
        chips.forEach { (chip, candidate) ->
            chip.setOnClickListener {
                if (style == candidate) return@setOnClickListener
                style = candidate
                settings.exportStyle = candidate.name
                chips.forEach { (c, s) -> setChipSelected(c, s == style) }
                preparedUris = null
                preparedMode = null
                if (mode == Mode.PREVIEW) startPrepare()
            }
        }
        chips.forEach { (chip, s) -> setChipSelected(chip, s == style) }

        binding.btnImportLut.setOnClickListener {
            runCatching { lutLauncher.launch(arrayOf("*/*")) }
                .onFailure { NlFeedback.show(this, "没有可用的文件选择器") }
        }
        binding.btnImportLutFolder.setOnClickListener {
            runCatching { lutFolderLauncher.launch(null) }
                .onFailure { NlFeedback.show(this, "没有可用的文件夹选择器") }
        }
        binding.btnMoreOptions.setOnClickListener {
            ExportOptionsSheet(this, settings, lutStore, { onOptionsChanged() }, { np3Launcher.launch(arrayOf("*/*")) }).show()
        }
        // v4.1 闸门默认关：关着时不露出新入口，现行为与 v3.5.0 一致。
        // 四个闸门任一打开就显示面板（面板内部再按各闸门灰掉对应段）。
        val anyV41 = UiFlags.lutLibraryEnabled(this) ||
            UiFlags.exportTemplatesEnabled(this) ||
            UiFlags.exportCustomWatermarkEnabled(this) ||
            UiFlags.exportGrainEnabled(this) ||
            UiFlags.cropExportEnabled(this)
        binding.btnMoreOptions.visibility = if (anyV41) View.VISIBLE else View.GONE
        binding.tvOptionsSummary.visibility = if (anyV41) View.VISIBLE else View.GONE
        binding.btnImportLutFolder.visibility =
            if (UiFlags.lutLibraryEnabled(this)) View.VISIBLE else View.GONE
        binding.tvLutName.visibility =
            if (UiFlags.lutLibraryEnabled(this)) View.VISIBLE else View.GONE
        binding.btnImportLut.visibility =
            if (UiFlags.lutLibraryEnabled(this)) View.VISIBLE else View.GONE
        binding.btnClearLut.visibility =
            if (UiFlags.lutLibraryEnabled(this)) View.VISIBLE else View.GONE
        binding.btnClearLut.setOnClickListener {
            lut = null
            lutName = null
            settings.exportLutName = null
            settings.exportLutId = ""
            File(filesDir, "luts/active.cube").delete()
            refreshLutUi()
            preparedUris = null
            if (mode == Mode.PREVIEW) startPrepare()
            NlFeedback.show(this, "已清除 LUT")
        }
        refreshLutUi()
    }

    private fun loadCachedLut() {
        loadSelectedLut()
        if (lut != null) return
        // 兼容旧路径（未迁移或关闸回退）
        val f = File(filesDir, "luts/active.cube")
        if (!f.isFile) return
        lut = runCatching { CubeLut.parse(f.readText()) }.getOrNull()
        lutName = settings.exportLutName ?: "已导入 LUT"
    }

    /** FR-60：按 exportLutId 从库里加载；未选则不动（不用「库内任意一条」猜）。 */
    private fun loadSelectedLut() {
        val id = settings.exportLutId?.takeIf { it.isNotBlank() } ?: return
        val entry = runCatching { lutStore.list().firstOrNull { it.id == id } }.getOrNull()
        if (entry == null) {
            settings.exportLutId = ""
            return
        }
        val parsed = runCatching { lutStore.loadLut(entry) }.getOrNull()
        if (parsed != null) {
            lut = parsed
            lutName = entry.name
        }
    }

    private fun refreshLutUi() {
        val libCount = runCatching { lutStore.count() }.getOrDefault(0)
        binding.tvLutName.text = when {
            lut != null -> (lutName ?: "已导入 LUT") + (if (libCount > 0) " · 库 $libCount" else "")
            libCount > 0 -> "未选 LUT（库内 $libCount 个）"
            else -> "未导入（可选）"
        }
        binding.btnClearLut.visibility = if (lut != null) View.VISIBLE else View.GONE
        binding.btnImportLut.text = if (lut != null) "更换 LUT" else "导入 LUT"
        refreshOptionsSummary()
    }

    private fun refreshOptionsSummary() {
        val anyV41 = UiFlags.lutLibraryEnabled(this) || UiFlags.exportTemplatesEnabled(this) ||
            UiFlags.exportCustomWatermarkEnabled(this) || UiFlags.exportGrainEnabled(this)
        if (!anyV41) return
        val tpl = settings.exportTemplateId.takeIf { it.isNotBlank() }
            ?.let { ExportTemplates.byId(it)?.displayName }
        val wm = settings.exportWatermarkText.takeIf { it.isNotBlank() }
        val grain = settings.exportGrain
        val parts = buildList {
            add(tpl ?: "默认版式")
            if (wm != null) add("水印")
            if (grain > 0) add("颗粒$grain")
            if (lut != null && lutStrength < 0.999f) add("LUT ${(lutStrength * 100).toInt()}%")
        }
        binding.tvOptionsSummary.text = parts.joinToString(" · ")
    }

    /** 面板改完 → 重新准备副本（与样式切换同一路径）。 */
    private fun onOptionsChanged() {
        lutStrength = settings.exportLutStrength.coerceIn(0, 100) / 100f
        loadSelectedLut()
        refreshOptionsSummary()
        preparedUris = null
        preparedMode = null
        if (mode == Mode.PREVIEW) startPrepare() else refreshLutUi()
    }

    /** 每次准备前从设置构造导出选项（模板 / 水印 / 颗粒 / LUT 强度）。 */
    private fun currentExportOptions(): PreviewShareExporter.ExportOptions {
        val tpl = if (UiFlags.exportTemplatesEnabled(this)) {
            settings.exportTemplateId.takeIf { it.isNotBlank() }?.let { ExportTemplates.byId(it) }
        } else null
        val wm = if (UiFlags.exportCustomWatermarkEnabled(this)) {
            WatermarkSpec(
                text = settings.exportWatermarkText.takeIf { it.isNotBlank() },
                anchor = runCatching { WatermarkSpec.Anchor.valueOf(settings.exportWatermarkAnchor) }
                    .getOrDefault(WatermarkSpec.Anchor.BOTTOM_RIGHT),
                opacity = settings.exportWatermarkOpacity.coerceIn(0, 100) / 100f
            ).takeIf { it.hasContent }
        } else null
        val grain = if (UiFlags.exportGrainEnabled(this)) settings.exportGrain.coerceIn(0, 100) else 0
        val grainCoarse = if (UiFlags.exportGrainEnabled(this)) {
            settings.exportGrainCoarseness.coerceIn(1, 4)
        } else 1
        val grainHi = if (UiFlags.exportGrainEnabled(this)) {
            settings.exportGrainHighlightShare.coerceIn(0, 100)
        } else 35
        val strength = if (UiFlags.lutLibraryEnabled(this)) lutStrength else 1f
        // FR-62：裁剪比例按源图尺寸换算（这里只知道比例名，像素换算在导出侧用真实尺寸做）
        val cropAspect = if (UiFlags.cropExportEnabled(this)) {
            runCatching { CropMath.Aspect.valueOf(settings.exportCropAspect) }.getOrNull()
        } else null
        val straighten = if (UiFlags.cropExportEnabled(this)) settings.exportStraighten.toFloat() else 0f
        // FR-64a：NP3 曲线（存成逗号串，读回时解析）
        val np3Curve = settings.exportNp3Curve
            ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toIntArray()
            ?.takeIf { it.size == 256 }
        val np3Strength = settings.exportNp3Strength.coerceIn(0, 100) / 100f
        return PreviewShareExporter.ExportOptions(
            style = style,
            lut = lut,
            lutStrength = strength,
            template = tpl,
            watermark = wm,
            grain = grain,
            grainCoarseness = grainCoarse,
            grainHighlightShare = grainHi,
            cropAspect = cropAspect,
            straighten = straighten,
            np3Curve = np3Curve,
            np3Strength = np3Strength
        )
    }

    private fun switchMode(next: Mode) {
        if (mode == next) return
        mode = next
        pending = null
        updateQualityUi()
        renderTargets()
        startPrepare()
    }

    private fun updateQualityUi() {
        val preview = mode == Mode.PREVIEW
        setChipSelected(binding.chipPreview, preview)
        setChipSelected(binding.chipOriginal, !preview)
        binding.groupStyle.visibility = if (preview) View.VISIBLE else View.GONE
        binding.tvQualityNote.text = when {
            preview && settings.shareKeepGps ->
                "预览副本：长边 2048 · 保留位置信息（设置中已开启「分享副本保留 GPS」）"
            preview ->
                "预览副本：长边 2048 · 去除位置信息，仅保留拍摄参数（可在设置中改为保留）"
            else ->
                "原图：完整分辨率与原始 EXIF。若相机已断线，只能分享已经下载到手机的照片。"
        }
    }

    private fun setChipSelected(chip: TextView, selected: Boolean) {
        chip.isSelected = selected
        chip.setBackgroundResource(
            if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip
        )
        chip.setTextColor(
            ContextCompat.getColor(this, if (selected) R.color.on_primary else R.color.text_primary)
        )
    }

    // ==================== 目标应用 ====================

    private fun renderTargets() {
        val mime = mimeType()
        val action = if (draft.count > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
        val probe = Intent(action).setType(mime)
        val infos = runCatching {
            packageManager.queryIntentActivities(probe, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())

        targets = infos
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { info ->
                Target(
                    packageName = info.activityInfo.packageName,
                    label = info.loadLabel(packageManager).toString(),
                    icon = info.loadIcon(packageManager),
                    activityName = info.activityInfo.name
                )
            }
            .sortedWith(compareBy({ preferredRank(it.packageName) }, { it.label }))

        binding.tvTargetEmpty.visibility = if (targets.isEmpty()) View.VISIBLE else View.GONE
        binding.targetGrid.removeAllViews()
        layoutTargets()
    }

    private fun layoutTargets() {
        val grid = binding.targetGrid
        if (grid.width == 0 || targets.isEmpty()) return
        val tileWidth = dp(if (GlassTokens.largeFont(this)) 112 else 76)
        val columns = (grid.width / tileWidth).coerceIn(1, 6)
        if (grid.columnCount == columns && grid.childCount == targets.size) return
        grid.removeAllViews()
        grid.columnCount = columns
        targets.forEach { target ->
            val tile = buildTargetTile(target)
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(0, 0, 0, dp(12))
            }
            grid.addView(tile, params)
        }
    }

    private fun buildTargetTile(target: Target): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = target.label
            background = ContextCompat.getDrawable(this@ShareActivity, R.drawable.bg_card)
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        val icon = ImageView(this).apply {
            setImageDrawable(target.icon)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val label = TextView(this).apply {
            text = target.label
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(this@ShareActivity, R.color.text_secondary))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.font_caption))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        tile.addView(icon)
        tile.addView(label)
        tile.setOnClickListener { requestShare(target) }
        return tile
    }

    private fun preferredRank(pkg: String): Int {
        val index = PREFERRED_TARGETS.indexOf(pkg)
        return if (index >= 0) index else PREFERRED_TARGETS.size
    }

    // ==================== 准备 URI ====================

    private fun startPrepare() {
        prepareJob?.cancel()
        preparedUris = null
        preparedMode = null
        preparing = true
        binding.prepareBox.visibility = View.VISIBLE
        binding.progressPrepare.max = draft.count.coerceAtLeast(1)
        binding.progressPrepare.progress = 0
        binding.tvPrepare.text = "正在准备照片…"
        binding.tvNote.visibility = View.GONE

        val optionsSnapshot = currentExportOptions()
        prepareJob = lifecycleScope.launch {
            val outcome = if (UiFlags.batchExportEnabled(this@ShareActivity)) {
                prepareAllQueued(optionsSnapshot)
            } else {
                prepareAll(optionsSnapshot)
            }
            if (!isActive) return@launch
            preparing = false
            binding.prepareBox.visibility = View.GONE
            preparedUris = outcome.uris.takeIf { it.isNotEmpty() }
            preparedMode = mode
            preparedStyle = style
            preparedOptions = optionsSnapshot
            renderShareNote(outcome)
            if (preparedUris != null) {
                renderThumbnails(preparedUris)
            }
            val queued = pending
            pending = null
            if (preparedUris != null && queued != null) {
                when (queued) {
                    is Pending.Package -> launchShare(queued.target)
                    is Pending.More -> launchShare(null)
                }
            }
        }
    }

    private suspend fun prepareAll(opts: PreviewShareExporter.ExportOptions): PrepareOutcome {
        val uris = mutableListOf<Uri>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var gpsMissing = 0
        var gpsUnreadable = 0

        fun recordGps(result: PreviewShareExporter.ExportResult) {
            gpsMissing += result.gpsMissing.size
            gpsUnreadable += result.gpsUnreadable.size
        }

        draft.items.forEachIndexed { index, item ->
            binding.tvPrepare.text = "正在准备 ${index + 1}/${draft.count} · ${item.fileName}"
            try {
                if (mode == Mode.PREVIEW) {
                    if (item.format != CameraFileFormat.JPEG) {
                        skipped.add(item.fileName)
                        return@forEachIndexed
                    }
                    val local = resolveLocalUri(item)
                    val result = if (local != null) {
                        shareExporter.exportPreviewFromUris(
                            listOf(local to item.fileName),
                            opts
                        ) { _, _ -> }
                    } else {
                        val file = item.cameraFile
                            ?: throw IllegalStateException("没有可用的原图")
                        if (!transferManager.hasActiveSession()) {
                            throw IllegalStateException("尚未下载且相机未连接")
                        }
                        shareExporter.export(
                            listOf(file),
                            opts
                        ) { _, _ -> }
                    }
                    recordGps(result)
                    val uri = result.uris.firstOrNull()
                        ?: throw IllegalStateException(result.failed.firstOrNull() ?: "副本生成失败")
                    uris.add(uri)
                } else {
                    val local = resolveLocalUri(item)
                    var uri = when {
                        local != null && item.cameraFile != null ->
                            shareExporter.exportOriginalUri(item.cameraFile, local.toString())
                        local != null -> local
                        item.cameraFile != null && transferManager.hasActiveSession() ->
                            shareExporter.exportOriginalUri(item.cameraFile, null)
                        else -> null
                    } ?: throw IllegalStateException("尚未下载且相机未连接")
                    // FR-77：视频原图分享前尝试重封装（moov 前置），让接收方能边下边播。
                    // 不可重封装（已 faststart / 非 MP4）时 remuxVideoForShare 返回 null，
                    // 此时保留原 URI —— 这不是失败，只是没必要重封装。
                    if (item.format == CameraFileFormat.VIDEO) {
                        shareExporter.remuxVideoForShare(uri, item.fileName)?.let { uri = it }
                    }
                    uris.add(uri)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 切换发送方式/退出页面时，旧任务必须真正停下，不能把取消当成单张失败继续跑
                throw e
            } catch (e: Exception) {
                Timber.tag("ShareActivity").w(e, "Prepare failed: ${item.fileName}")
                failed.add(item.fileName)
                e.message?.takeIf { it.isNotBlank() }?.let { if (it !in failures) failures.add(it) }
            }
            binding.progressPrepare.progress = index + 1
        }
        return PrepareOutcome(uris, skipped, failed, failures, gpsMissing, gpsUnreadable)
    }

    /**
     * FR-76：批量出片（队列版）。与 [prepareAll] 同一条导出链，只是把循环交给 [ExportQueue]：
     * 逐张状态可见、可「暂停于当前项」、失败可重试；文案带「已出 N/M」。
     */
    private suspend fun prepareAllQueued(opts: PreviewShareExporter.ExportOptions): PrepareOutcome {
        val uris = mutableListOf<Uri>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var gpsMissing = 0
        var gpsUnreadable = 0
        val queue = ExportQueue(draft.items.map { it.fileName })
        exportQueue = queue
        binding.tvPrepare.text = "批量准备 0/${draft.count}"

        for ((index, item) in draft.items.withIndex()) {
            if (queue.shouldStop()) break
            queue.start(index)
            binding.tvPrepare.text = queue.progressText() + " · " + item.fileName
            try {
                if (mode == Mode.PREVIEW) {
                    if (item.format != CameraFileFormat.JPEG) {
                        skipped.add(item.fileName)
                        queue.skip(index, "RAW/视频跳过")
                        continue
                    }
                    val local = resolveLocalUri(item)
                    val result = if (local != null) {
                        shareExporter.exportPreviewFromUris(listOf(local to item.fileName), opts) { _, _ -> }
                    } else {
                        val file = item.cameraFile ?: throw IllegalStateException("没有可用的原图")
                        if (!transferManager.hasActiveSession()) throw IllegalStateException("尚未下载且相机未连接")
                        shareExporter.export(listOf(file), opts) { _, _ -> }
                    }
                    gpsMissing += result.gpsMissing.size
                    gpsUnreadable += result.gpsUnreadable.size
                    val uri = result.uris.firstOrNull()
                        ?: throw IllegalStateException(result.failed.firstOrNull() ?: "副本生成失败")
                    uris.add(uri)
                    queue.finish(index, true)
                } else {
                    val local = resolveLocalUri(item)
                    var uri = when {
                        local != null && item.cameraFile != null ->
                            shareExporter.exportOriginalUri(item.cameraFile, local.toString())
                        local != null -> local
                        item.cameraFile != null && transferManager.hasActiveSession() ->
                            shareExporter.exportOriginalUri(item.cameraFile, null)
                        else -> null
                    } ?: throw IllegalStateException("尚未下载且相机未连接")
                    // FR-77：同串行路径，视频先尝试重封装（moov 前置）
                    if (item.format == CameraFileFormat.VIDEO) {
                        shareExporter.remuxVideoForShare(uri, item.fileName)?.let { uri = it }
                    }
                    uris.add(uri)
                    queue.finish(index, true)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("ShareActivity").w(e, "Prepare failed: ${item.fileName}")
                failed.add(item.fileName)
                e.message?.takeIf { it.isNotBlank() }?.let { if (it !in failures) failures.add(it) }
                queue.finish(index, false, e.message)
            }
            binding.progressPrepare.progress = queue.doneCount() + queue.failedCount()
        }
        if (queue.cancelled) failures.add("已取消")
        return PrepareOutcome(uris, skipped, failed, failures, gpsMissing, gpsUnreadable)
    }

    private suspend fun resolveLocalUri(item: ShareDraft.ShareItem): Uri? {
        item.localUri?.takeIf { it.isNotBlank() }?.let { return Uri.parse(it) }
        val cameraFile = item.cameraFile ?: return null
        val path = transferManager.completedLocalPath(cameraFile.handle) ?: return null
        return if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))
    }

    private fun renderShareNote(outcome: PrepareOutcome) {
        val lines = mutableListOf<String>()
        if (outcome.uris.isNotEmpty()) {
            lines.add("已准备 ${outcome.uris.size} 项")
        } else {
            lines.add("没有可分享的内容")
        }
        if (outcome.skipped.isNotEmpty()) {
            lines.add("跳过 ${outcome.skipped.size} 个 RAW/视频（预览副本仅支持 JPEG）")
        }
        if (outcome.failed.isNotEmpty()) {
            val reason = outcome.failures.firstOrNull()
            lines.add(
                buildString {
                    append("${outcome.failed.size} 项未准备成功")
                    if (reason != null) append("：$reason")
                }
            )
        }
        // FR-08b：位置信息只提示，不阻断分享；「读不出」不许说成「没有」
        if (outcome.gpsMissing > 0) {
            lines.add("${outcome.gpsMissing} 项源图没有位置信息（相机未写入 GPS）")
        }
        if (outcome.gpsUnreadable > 0) {
            lines.add("${outcome.gpsUnreadable} 项位置信息读不出（EXIF 异常，未重复写入）")
        }
        exportQueue?.let { q ->
            if (UiFlags.batchExportEnabled(this)) {
                lines.add(q.progressText())
                q.firstFailure()?.let { lines.add(it) }
            }
        }
        binding.tvNote.text = lines.joinToString("\n")
        binding.tvNote.visibility = View.VISIBLE
    }

    // ==================== 分享动作 ====================

    private fun requestShare(target: Target?) {
        val ready = preparedUris
        val optionsNow = currentExportOptions()
        if (ready != null && preparedMode == mode && preparedStyle == style && preparedOptions == optionsNow) {
            if (target != null) launchShare(target) else launchShare(null)
            return
        }
        pending = if (target != null) Pending.Package(target) else Pending.More
        NlFeedback.show(this, "正在准备照片，完成后会自动打开分享")
        if (!preparing) startPrepare()
    }

    private fun launchShare(target: Target?) {
        val uris = preparedUris ?: return
        val multiple = uris.size > 1
        val intent = Intent(
            if (multiple) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
        ).apply {
            type = mimeType()
            if (multiple) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            } else {
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("shared", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        }
        if (target != null) {
            intent.setClassName(target.packageName, target.activityName)
        }
        val launch = if (target != null) intent else Intent.createChooser(intent, "分享").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(launch) }
            .onSuccess { finish() }
            .onFailure { e ->
                Timber.tag("ShareActivity").w(e, "Launch share target failed")
                binding.tvNote.visibility = View.VISIBLE
                binding.tvNote.text = "目标应用无法接收这些文件；可换一个应用，或用「更多分享方式」"
            }
    }

    private fun mimeType(): String = when {
        // 预览副本只产出 JPEG；RAW/视频在预览模式会被跳过，不能因为草稿里有它们就把面板类型降成 */*
        mode == Mode.PREVIEW -> "image/jpeg"
        draft.items.all { it.format == CameraFileFormat.JPEG } -> "image/jpeg"
        draft.items.all { it.format == CameraFileFormat.VIDEO } -> "video/*"
        else -> "*/*"
    }

    // ==================== 缩略图 ====================

    private fun renderThumbnails(prepared: List<Uri>? = null) {
        val row = binding.previewRow
        row.removeAllViews()
        val items = draft.items
        val shown = minOf(6, items.size)
        repeat(shown) { index ->
            val image = ShapeableImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                    marginEnd = dp(6)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                shapeAppearanceModel = ShapeAppearanceModel.builder()
                    .setAllCorners(CornerFamily.ROUNDED, dp(12).toFloat())
                    .build()
                setBackgroundColor(ContextCompat.getColor(this@ShareActivity, R.color.chip_unselected))
                setImageResource(R.drawable.ic_nav_camera)
                contentDescription = items[index].fileName
            }
            row.addView(image)
            val styled = prepared?.getOrNull(index) ?: items[index].localUri?.let(Uri::parse)
            if (styled != null) loadThumbnail(styled, image)
            // FR-76：按住显示原图（A/B 对比）。只在「出片样式真的会改变画面」时才接，
            // 否则按住看到的和松手看到的一模一样，用户会以为对比坏了。
            attachHoldCompare(image, index, prepared)
        }
        if (items.size > shown) {
            val more = TextView(this).apply {
                text = "+${items.size - shown}"
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ShareActivity, R.color.text_secondary))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(64))
            }
            row.addView(more)
        }
    }

    /**
     * FR-76：按住缩略图显示原图，松手回到出片效果。
     *
     * 为什么放在缩略图上而不是另开对比页：出片页的核心决策是「这套样式要不要用于整批」，
     * 决策点在样式选择器旁边；跳页对比会打断选择流程，用户就不对比了。
     *
     * 三个约束：
     * 1. **只有样式真的改变了画面才接**（`optionsAppliesToImage()`）——没有样式时
     *    原图与成品是同一张，"对比"是假的；
     * 2. **原图走缩略图解码路径**（192px），不加载全尺寸，避免长按一次吃掉 30MB 内存；
     * 3. **松手一定回滚**：`ACTION_CANCEL` 也回滚，否则滑出控件会永久停在原图。
     */
    private fun attachHoldCompare(view: ImageView, index: Int, prepared: List<Uri>?) {
        if (prepared == null || !optionsAppliesToImage()) return
        val item = draft.items.getOrNull(index) ?: return
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 原图来源可能是本地文件、也可能是需要查传输记录的相机源，
                    // 所以放到协程里取；取不到就静静不动（保持成品图，不闪回占位图）。
                    v.tag = HOLD_COMPARE_TAG
                    lifecycleScope.launch {
                        val source = originalThumbSource(item)
                        if (source != null && v.tag == HOLD_COMPARE_TAG) loadThumbnail(source, view)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.tag = null
                    prepared.getOrNull(index)?.let { loadThumbnail(it, view) }
                    v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    /** 当前出片选项是否会改变画面：只有会改变时「按住对比」才有意义。 */
    private fun optionsAppliesToImage(): Boolean {
        val opts = currentExportOptions()
        return !opts.isPlain || style != ExportStyle.NONE
    }

    /** 原图的缩略图来源：本地照片用其 uri；相机源优先用已下载的本地副本。 */
    private suspend fun originalThumbSource(item: ShareDraft.ShareItem): Uri? {
        item.localUri?.takeIf { it.isNotBlank() }?.let { return Uri.parse(it) }
        val file = item.cameraFile ?: return null
        val path = transferManager.completedLocalPath(file.handle) ?: return null
        return if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))
    }

    private fun loadThumbnail(uri: Uri, imageView: ImageView) {
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { decodeSampled(uri) }
            if (bitmap != null && !isFinishing) imageView.setImageBitmap(bitmap)
        }
    }

    private fun decodeSampled(uri: Uri, targetPx: Int = 192): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            openStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull()
    }

    private fun openStream(uri: Uri): InputStream? =
        if (uri.scheme == "file") {
            uri.path?.let { File(it).inputStream() }
        } else {
            contentResolver.openInputStream(uri)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
