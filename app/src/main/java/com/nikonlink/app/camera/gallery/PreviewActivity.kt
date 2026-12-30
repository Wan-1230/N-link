package com.nikonlink.app.camera.gallery

import com.nikonlink.app.camera.share.ShareActivity
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.camera.share.ShareDraftStore
import com.nikonlink.app.shared.ui.NlFeedback
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import com.nikonlink.app.shared.ui.NLinkActivity
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.nikonlink.app.shared.ui.glass.GlassCoordinator
import com.nikonlink.app.shared.ui.glass.GlassRegistry
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.NlGlass
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.R
import com.nikonlink.app.camera.data.PhotoMarkRepository
import com.nikonlink.app.databinding.ActivityPreviewBinding
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.pressEffect
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import timber.log.Timber
import javax.inject.Inject
import com.nikonlink.app.shared.ui.Motion

/**
 * 全屏预览页（二级页面：右推入转场由主题 windowAnimationStyle 提供）
 * 顶部悬浮：返回 / 文件名 / 页码(N/M) / 更多
 * 底部悬浮：标记（F1）/ 下载（原图）/ 拍摄信息（F3 底部抽屉）/ 分享（F4 预览副本）
 *
 * 改造：用 ViewPager2 承载整组照片，左右滑动切换上一张/下一张；每页懒加载大图。
 */
@AndroidEntryPoint
class PreviewActivity : NLinkActivity() {

    companion object {
        private const val TAG = "Preview"

        // 整组照片通过基本类型数组传递（CameraFile 非 Parcelable，且不允许修改其定义）
        private const val EXTRA_HANDLES = "handles"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_SIZES = "sizes"
        private const val EXTRA_FORMAT_CODES = "format_codes"
        private const val EXTRA_STORAGE_IDS = "storage_ids"
        private const val EXTRA_CAPTURE_TIMES = "capture_times"
        private const val EXTRA_POSITION = "position"
        // FR-17 合并格的另一张：按 files 下标对齐，-1 = 没有配对。被合并掉的 JPG 不在 files 里，
        // 下载时要靠这几列把它找回来，否则「成对下载」在预览页会退化成只下 RAW
        private const val EXTRA_PAIR_HANDLES = "pair_handles"
        private const val EXTRA_PAIR_NAMES = "pair_names"
        private const val EXTRA_PAIR_SIZES = "pair_sizes"
        private const val EXTRA_PAIR_FORMAT_CODES = "pair_format_codes"
        private const val EXTRA_PAIR_STORAGE_IDS = "pair_storage_ids"

        /** 低于这个长边就认为命中的是网格小图，后台换相机大预览 */
        private const val PREVIEW_MIN_EDGE_PX = 1200

        /** 单张入口（兼容 TransferFragment 现有调用）：内部转成只含一张的列表 */
        fun start(context: Context, file: CameraFile) {
            start(context, listOf(file), 0)
        }

        /**
         * 整组入口：传入列表 + 起始位置。
         * [pairOf]：合并格的另一张（RAW 格 → 被藏起的 JPG），预览页下载时按成对设置一起入队。
         */
        fun start(
            context: Context,
            files: List<CameraFile>,
            position: Int,
            pairOf: (CameraFile) -> CameraFile? = { null }
        ) {
            val safePos = position.coerceIn(0, (files.size - 1).coerceAtLeast(0))
            context.startActivity(Intent(context, PreviewActivity::class.java).apply {
                putExtra(EXTRA_HANDLES, files.map { it.handle }.toIntArray())
                putExtra(EXTRA_NAMES, files.map { it.fileName }.toTypedArray())
                putExtra(EXTRA_SIZES, files.map { it.size }.toLongArray())
                putExtra(EXTRA_FORMAT_CODES, files.map { it.formatCode }.toIntArray())
                putExtra(EXTRA_STORAGE_IDS, files.map { it.storageId }.toIntArray())
                putExtra(EXTRA_CAPTURE_TIMES, files.map { it.captureTimeMillis ?: 0L }.toLongArray())
                putExtra(EXTRA_POSITION, safePos)
                val pairs = files.map(pairOf)
                if (pairs.any { it != null }) {
                    putExtra(EXTRA_PAIR_HANDLES, pairs.map { it?.handle ?: -1 }.toIntArray())
                    putExtra(EXTRA_PAIR_NAMES, pairs.map { it?.fileName ?: "" }.toTypedArray())
                    putExtra(EXTRA_PAIR_SIZES, pairs.map { it?.size ?: 0L }.toLongArray())
                    putExtra(EXTRA_PAIR_FORMAT_CODES, pairs.map { it?.formatCode ?: 0 }.toIntArray())
                    putExtra(EXTRA_PAIR_STORAGE_IDS, pairs.map { it?.storageId ?: 0 }.toIntArray())
                }
            })
        }
    }

    @Inject
    lateinit var transferManager: TransferManager

    @Inject
    lateinit var thumbnailCache: ThumbnailCache

    @Inject
    lateinit var photoMarkRepository: PhotoMarkRepository

    @Inject
    lateinit var shareDraftStore: ShareDraftStore

    @Inject
    lateinit var settings: AppSettings

    private lateinit var binding: ActivityPreviewBinding

    /** 上下工具栏的背景纹理源（= ViewPager2 里的照片），换页时要作废 */
    private var previewGlass: GlassCoordinator? = null

    /** 沉浸式浏览：工具栏是否可见 */
    private var chromeVisible = true

    /** 整组照片（由 Intent 基本类型数组重建，format 用 classifyFormat 还原） */
    private lateinit var files: List<CameraFile>

    /** 合并格的另一张：handle → 被藏起的那张（见 [EXTRA_PAIR_HANDLES]） */
    private var pairs: Map<Int, CameraFile> = emptyMap()

    /** 预览页正在后台换高清的 handle，避免翻页重绑时重复请求同一张 */
    private val previewHdInFlight = mutableSetOf<Int>()

    /** 当前页的缩放视图（供返回键先复位缩放、翻页后重新指向） */
    private var currentZoomView: PreviewZoomImageView? = null

    /** 位置 → 该页的缩放视图。ViewPager2 不暴露 findViewHolder，翻页时靠它定位当前页 */
    private val zoomViews = android.util.SparseArray<PreviewZoomImageView>()

    /** 当前展示的照片（随滑动更新，底部栏与信息均以它为准） */
    private var file: CameraFile = CameraFile(0, "", 0, 0, 0)
    private var currentPosition = 0

    /** 每页下载结果缓存：position -> 已下载本地路径（避免滑动后丢失下载态） */
    private val downloadResults = mutableMapOf<Int, String>()

    /** 当前页进度订阅协程（onStart 订阅 / onStop 取消 / 切页重订阅） */
    private var progressJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        files = buildFilesFromIntent()
        pairs = buildPairsFromIntent(files)
        if (files.isEmpty()) {
            // 极端兜底：没有任何数据直接关闭，避免空 ViewPager 崩溃
            finish()
            return
        }
        currentPosition = intent.getIntExtra(EXTRA_POSITION, 0).coerceIn(0, files.size - 1)
        file = files[currentPosition]
        applyGlassBars()
        setupAccessibleChrome()

        updateTopBar()
        setupViewPager()

        binding.btnBack.setOnClickListener { finish() }
        // v2.6.4：已放大时返回键先复位缩放，再按才退出（与双击复位同一手感）
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val zv = currentZoomView
                    if (zv != null && zv.isZoomed) zv.resetZoom() else finish()
                }
            },
        )
        binding.btnDownload.setOnClickListener { download() }

        binding.btnMark.pressEffect()
        binding.btnMark.setOnClickListener { toggleMark() }
        observeMarkState()

        binding.btnExif.setOnClickListener { showInfoSheet() }
        binding.btnShare.setOnClickListener { openSharePage() }
        // v2.6.4：大图页删除。相机源删卡上文件，本地源删手机里的那份；
        // 与相册网格的删除走同一个确认话术与同一条 TransferManager 链路。
        binding.btnDelete.pressEffect()
        binding.btnDelete.setOnClickListener { deleteCurrent() }

        binding.btnMore.setOnClickListener {
            NlGlass.dialog(this)
                .setTitle(file.fileName)
                .setItems(arrayOf("下载原图", "查看拍摄信息")) { _, which ->
                    when (which) {
                        0 -> download()
                        1 -> binding.btnExif.performClick()
                    }
                }
                .show()
        }
    }

    // ---------- 进度订阅（按 handle，退出再进入仍显示实时进度） ----------

    override fun onStart() {
        super.onStart()
        // 页面可见时订阅当前文件的下载进度；重新进入（onStop→onStart）会再次订阅并按当前进度渲染
        subscribeProgress()
    }

    override fun onStop() {
        // 页面不可见时取消订阅（释放 Flow 收集），不丢进度——下次进入重新订阅即可
        progressJob?.cancel()
        progressJob = null
        super.onStop()
    }

    /** 订阅当前文件的下载进度；切页 / onStart 都会重订阅，实现「退出再进入仍显示进度」 */
    private fun subscribeProgress() {
        progressJob?.cancel()
        val handle = file.handle
        progressJob = lifecycleScope.launch {
            transferManager.observeDownloadProgress(handle).collect { progress ->
                // 下载改由应用级队列驱动后，进度/完成事件很可能在用户翻到别页之后才到，
                // 因此底部栏只认「仍在显示的那一张」，路径则始终回填到它自己所在的页。
                if (handle != file.handle) return@collect
                renderDownloadProgress(progress, handle)
            }
        }
    }

    /** 按 DownloadProgress 渲染底部下载栏（订阅驱动，单一数据源） */
    private fun renderDownloadProgress(progress: DownloadProgress, handle: Int) {
        when (progress) {
            is DownloadProgress.Downloading -> {
                binding.progressDownload.visibility = View.VISIBLE
                val totalKnown = progress.total > 0 && progress.total != 0xFFFFFFFFL
                binding.progressDownload.isIndeterminate = !totalKnown
                if (totalKnown) {
                    val pct = (progress.received * 100 / progress.total).toInt().coerceIn(0, 100)
                    binding.progressDownload.progress = pct
                    binding.tvDownloadLabel.text = "下载中 $pct%"
                } else {
                    binding.progressDownload.progress = 0
                    binding.tvDownloadLabel.text = "下载中"
                }
                binding.iconDownload.setImageResource(R.drawable.ic_download)
            }

            DownloadProgress.Queued -> {
                binding.progressDownload.visibility = View.VISIBLE
                binding.progressDownload.isIndeterminate = true
                binding.iconDownload.setImageResource(R.drawable.ic_download)
                binding.tvDownloadLabel.text = "排队中"
            }

            is DownloadProgress.Completed -> {
                binding.progressDownload.visibility = View.GONE
                binding.progressDownload.isIndeterminate = false
                binding.progressDownload.progress = 100
                binding.iconDownload.setImageResource(R.drawable.ic_check)
                binding.iconDownload.scaleX = 1f
                binding.iconDownload.scaleY = 1f
                binding.tvDownloadLabel.text = "已完成"
                val posOfHandle = files.indexOfFirst { it.handle == handle }
                if (posOfHandle >= 0) downloadResults[posOfHandle] = progress.localPath
            }

            is DownloadProgress.Failed -> {
                binding.progressDownload.visibility = View.GONE
                binding.iconDownload.setImageResource(R.drawable.ic_download)
                binding.tvDownloadLabel.text = "重试"
            }

            DownloadProgress.NotQueued -> {
                binding.progressDownload.visibility = View.GONE
                binding.progressDownload.isIndeterminate = false
                binding.progressDownload.progress = 0
                binding.iconDownload.setImageResource(R.drawable.ic_download)
                binding.iconDownload.scaleX = 1f
                binding.iconDownload.scaleY = 1f
                binding.tvDownloadLabel.text = "下载"
            }
        }
        updateDownloadAccessibility()
    }

    // ---------- 列表重建与 ViewPager ----------

    private fun buildFilesFromIntent(): List<CameraFile> {
        val handles = intent.getIntArrayExtra(EXTRA_HANDLES) ?: intArrayOf()
        val names = intent.getStringArrayExtra(EXTRA_NAMES) ?: arrayOf()
        val sizes = intent.getLongArrayExtra(EXTRA_SIZES) ?: longArrayOf()
        val formatCodes = intent.getIntArrayExtra(EXTRA_FORMAT_CODES) ?: intArrayOf()
        val storageIds = intent.getIntArrayExtra(EXTRA_STORAGE_IDS) ?: intArrayOf()
        val captureTimes = intent.getLongArrayExtra(EXTRA_CAPTURE_TIMES) ?: longArrayOf()
        return handles.indices.map { i ->
            val name = names.getOrNull(i) ?: ""
            val fc = formatCodes.getOrNull(i) ?: 0
            CameraFile(
                handle = handles.getOrNull(i) ?: 0,
                fileName = name,
                size = sizes.getOrNull(i) ?: 0,
                formatCode = fc,
                storageId = storageIds.getOrNull(i) ?: 0,
                format = classifyFormat(fc, name),
                captureTimeMillis = captureTimes.getOrNull(i)?.takeIf { it > 0 }
            )
        }
    }

    private fun buildPairsFromIntent(files: List<CameraFile>): Map<Int, CameraFile> {
        val handles = intent.getIntArrayExtra(EXTRA_PAIR_HANDLES) ?: return emptyMap()
        val names = intent.getStringArrayExtra(EXTRA_PAIR_NAMES) ?: arrayOf()
        val sizes = intent.getLongArrayExtra(EXTRA_PAIR_SIZES) ?: longArrayOf()
        val formatCodes = intent.getIntArrayExtra(EXTRA_PAIR_FORMAT_CODES) ?: intArrayOf()
        val storageIds = intent.getIntArrayExtra(EXTRA_PAIR_STORAGE_IDS) ?: intArrayOf()
        val out = HashMap<Int, CameraFile>()
        for (i in files.indices) {
            val h = handles.getOrNull(i) ?: continue
            if (h == -1) continue
            val name = names.getOrNull(i) ?: ""
            val fc = formatCodes.getOrNull(i) ?: 0
            out[files[i].handle] = CameraFile(
                handle = h,
                fileName = name,
                size = sizes.getOrNull(i) ?: 0,
                formatCode = fc,
                storageId = storageIds.getOrNull(i) ?: 0,
                format = classifyFormat(fc, name)
            )
        }
        return out
    }

    /**
     * 当前这一格按「RAW+JPEG 下载方式」展开成要入队的文件（与相册网格的 enqueuePairs 同一套规则）。
     * 没有配对的格子原样返回。
     */
    private fun filesToDownload(target: CameraFile): List<CameraFile> {
        val twin = pairs[target.handle] ?: return listOf(target)
        val raw = if (target.format == CameraFileFormat.RAW) target else twin
        val jpeg = if (target.format == CameraFileFormat.RAW) twin else target
        val plan = RawJpegPairing.Plan(
            hiddenJpegHandles = setOf(jpeg.handle),
            jpegOfRaw = mapOf(raw.handle to jpeg.handle),
            rawOfJpeg = mapOf(jpeg.handle to raw.handle)
        )
        val mode = when (settings.rawPairDownloadMode) {
            AppSettings.RAW_PAIR_MODE_RAW -> RawJpegPairing.DownloadMode.RAW_ONLY
            AppSettings.RAW_PAIR_MODE_JPEG -> RawJpegPairing.DownloadMode.JPEG_ONLY
            else -> RawJpegPairing.DownloadMode.BOTH
        }
        val byHandle = mapOf(raw.handle to raw, jpeg.handle to jpeg)
        return RawJpegPairing.expand(listOf(target), plan, mode) { byHandle[it] }
    }

    private fun setupViewPager() {
        binding.vpPreview.adapter = PreviewPagerAdapter()
        // 仅预载相邻 1 页，滑到才真正加载大图，避免一次性加载全部撑爆内存
        binding.vpPreview.offscreenPageLimit = 1
        binding.vpPreview.setCurrentItem(currentPosition, false)
        binding.vpPreview.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                // 删除尾部/最后一张时，ViewPager2 可能在 adapter 数量已缩小的瞬间
                // 仍回调旧下标。这里必须夹紧，不能让 files[position] 越界闪退。
                if (files.isEmpty()) return
                val safe = position.coerceIn(0, files.lastIndex)
                if (safe != position) binding.vpPreview.setCurrentItem(safe, false)
                currentPosition = safe
                file = files[safe]
                // ViewPager2 不直接暴露 findViewHolder，用绑定时登记的下标映射来取
                currentZoomView?.resetZoom()
                currentZoomView = zoomViews.get(safe)
                currentZoomView?.resetZoom()
                binding.vpPreview.isUserInputEnabled = true
                updateTopBar()
                // 换页 = 玻璃背后的整张图都变了，纹理必须作废重采
                previewGlass?.invalidate()
                refreshMarkState()   // 切页立即刷新标记态（不等待 mark 变化事件）
                subscribeProgress()  // 切到新文件 → 重订阅其下载进度，进度条跟随切换
            }
        })
    }

    private val keepControlsVisible: Boolean
        get() = GlassTokens.largeFont(this) || !UiFlags.glassEnabled(this) ||
            getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    private fun setupAccessibleChrome() {
        val target = resources.getDimensionPixelSize(
            if (GlassTokens.largeFont(this)) R.dimen.touch_target_primary
            else R.dimen.touch_target_min
        )
        listOf(binding.btnBack, binding.btnMore).forEach {
            it.layoutParams = it.layoutParams.apply {
                width = target
                height = target
            }
        }
        val actions = listOf(binding.btnMark, binding.btnDownload, binding.btnExif, binding.btnShare, binding.btnDelete)
        actions.forEach { button ->
            button.minimumHeight = target
            button.isFocusable = true
            ViewCompat.setAccessibilityDelegate(button, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            })
        }
        binding.btnMark.contentDescription = getString(R.string.album_preview_mark)
        binding.btnExif.contentDescription = getString(R.string.album_preview_info)
        binding.btnShare.contentDescription = getString(R.string.txt_分享)
        binding.btnDelete.contentDescription = getString(R.string.txt_删除)
        // 操作栏常驻时，让整张照片在两栏之间等比显示。进度条和系统栏都参与实测高度。
        if (keepControlsVisible) {
            listOf(binding.previewTopBar, binding.previewBottomBar).forEach { bar ->
                bar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    if (bottom - top != oldBottom - oldTop) {
                        val params = binding.vpPreview.layoutParams as FrameLayout.LayoutParams
                        params.topMargin = binding.previewTopBar.height
                        params.bottomMargin = binding.previewBottomBar.height
                        binding.vpPreview.layoutParams = params
                    }
                }
            }
        }
        updateDownloadAccessibility()
        // 画面延伸到系统栏下，交互控件按实际状态栏、导航栏和挖孔位置避让。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val topPadding = binding.previewTopBar.paddingTop
        val bottomPadding = binding.previewBottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { root, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(safe.left, 0, safe.right, 0)
            binding.previewTopBar.setPadding(
                binding.previewTopBar.paddingLeft, topPadding + safe.top,
                binding.previewTopBar.paddingRight, binding.previewTopBar.paddingBottom
            )
            binding.previewBottomBar.setPadding(
                binding.previewBottomBar.paddingLeft, binding.previewBottomBar.paddingTop,
                binding.previewBottomBar.paddingRight, bottomPadding + safe.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun updateDownloadAccessibility() {
        binding.btnDownload.contentDescription = getString(
            R.string.album_preview_download, binding.tvDownloadLabel.text
        )
    }

    private fun changePreviewPage(delta: Int): Boolean {
        val next = currentPosition + delta
        if (next !in files.indices) return false
        currentZoomView?.resetZoom()
        binding.vpPreview.setCurrentItem(next, false)
        return true
    }

    private fun setChromeVisible(requestedVisible: Boolean) {
        val visible = requestedVisible || keepControlsVisible
        chromeVisible = visible
        val bars = listOf(binding.previewTopBar, binding.previewBottomBar)
        val motion = UiFlags.motionEnabled(this)
        bars.forEach {
            it.animate().cancel()
            if (visible) it.visibility = View.VISIBLE
            it.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (!motion) {
                it.alpha = if (visible) 1f else 0f
                it.translationY = if (visible) 0f else
                    if (it.id == R.id.previewTopBar) -it.height.toFloat() else it.height.toFloat()
                it.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                return@forEach
            }
            val away = if (it.id == R.id.previewTopBar) -it.height.toFloat() else it.height.toFloat()
            it.animate()
                .alpha(if (visible) 1f else 0f)
                .translationY(if (visible) 0f else away)
                .setDuration(if (visible) Motion.BASE else Motion.BASE)
                .setInterpolator(
                    if (visible) android.view.animation.DecelerateInterpolator()
                    else android.view.animation.AccelerateInterpolator()
                )
                .withEndAction { it.visibility = if (visible) View.VISIBLE else View.INVISIBLE }
                .start()
        }
        // 隐藏时把系统栏一起收掉，才是真的沉浸
        WindowCompat.getInsetsController(window, binding.root)
            .apply {
                if (visible) show(WindowInsetsCompat.Type.systemBars())
                else hide(WindowInsetsCompat.Type.systemBars())
            }
    }

    /**
     * v2.6.4：大图浏览页**不做液态玻璃**。
     *
     * 原实现把顶栏/底栏做成玻璃（背后采样 ViewPager 里的整张大图）。实测观感不协调：
     * 玻璃要靠"背后有可透之物"才成立，而本页背后是**正在欣赏的那张照片本身** ——
     * 糊掉的是内容不是装饰，照片被自己的 UI 压掉一层细节；同时大图每翻一页都要
     * 作废重采纹理（`previewGlass?.invalidate()`），滚动/翻页时还要多背一份采集开销。
     *
     * 现在统一走与关玻璃时完全相同的那条路：不透明 scrim 底 + elevation 0 + 注销登记。
     * 监看页（LiveView）的 HUD 玻璃保持不变 —— 那里背后是实时视频流，玻璃是成立的。
     */
    private fun applyGlassBars() {
        val bars = listOf(binding.previewTopBar, binding.previewBottomBar)
        previewGlass = null
        bars.forEach {
            it.setBackgroundColor(ContextCompat.getColor(this, R.color.liveview_scrim))
            it.elevation = 0f
            GlassRegistry.unregister(it)
        }
    }

    private fun updateTopBar() {
        binding.tvFileName.text = file.fileName
        binding.tvPage.text = "${currentPosition + 1} / ${files.size}"
        binding.tvPage.contentDescription = getString(
            R.string.album_preview_page, currentPosition + 1, files.size
        )
    }

    /** ViewPager2 每页：代码构造 ImageView + 进度 + 失败提示（不新增 XML 布局文件） */
    private class PageViewHolder(val pv: PageViews) : RecyclerView.ViewHolder(pv.root)

    private data class PageViews(
        val root: FrameLayout,
        /** v2.6.4：换成可捏合缩放的 ImageView（双击放大、单指拖动、越界夹紧） */
        val iv: PreviewZoomImageView,
        val progress: ProgressBar,
        val error: TextView
    )

    private fun createPageViews(): PageViews {
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val iv = PreviewZoomImageView(this).apply {
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            val canToggleChrome = !keepControlsVisible
            isClickable = canToggleChrome
            if (canToggleChrome) {
                setOnClickListener { setChromeVisible(!chromeVisible) }
                ViewCompat.replaceAccessibilityAction(
                    this, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                    getString(R.string.album_preview_toggle_controls)
                ) { _, _ ->
                    setChromeVisible(!chromeVisible)
                    true
                }
            }
            ViewCompat.addAccessibilityAction(this, getString(R.string.album_preview_previous)) { _, _ ->
                changePreviewPage(-1)
            }
            ViewCompat.addAccessibilityAction(this, getString(R.string.album_preview_next)) { _, _ ->
                changePreviewPage(1)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { gravity = Gravity.CENTER }
            // 放大态必须关掉 ViewPager2 的横向滑动，否则"拖图"会变成"翻页"
            onZoomChanged = { zoomed ->
                if (currentZoomView === this) binding.vpPreview.isUserInputEnabled = !zoomed
            }
        }
        val progress = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.white))
            layoutParams = FrameLayout.LayoutParams(dp(32), dp(32)).apply { gravity = Gravity.CENTER }
        }
        val error = TextView(this).apply {
            setTextColor(getColor(R.color.white))
            textSize = 13f
            text = "预览加载失败"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(24), dp(12), dp(24), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        }
        root.addView(iv)
        root.addView(progress)
        root.addView(error)
        return PageViews(root, iv, progress, error)
    }

    private inner class PreviewPagerAdapter : RecyclerView.Adapter<PageViewHolder>() {
        override fun getItemCount(): Int = files.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder =
            PageViewHolder(createPageViews())

        override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
            // 数据源可能在布局批次之间被删除操作缩短：越界页清空后跳过，
            // 等下一次 notify 再绑定，不能让 RecyclerView 的绑定路径抛 IOOBE。
            val f = files.getOrNull(position) ?: run {
                holder.pv.iv.setImageBitmap(null)
                holder.pv.progress.visibility = View.GONE
                return
            }
            holder.pv.iv.contentDescription = getString(R.string.album_preview_image, f.fileName)
            holder.pv.error.visibility = View.GONE
            holder.pv.progress.visibility = View.VISIBLE
            holder.pv.iv.setImageBitmap(null)
            zoomViews.put(position, holder.pv.iv)
            if (position == currentPosition) currentZoomView = holder.pv.iv
            loadInto(f, holder, position)
        }
    }

    /**
     * 单页懒加载：内存 → 磁盘缓存 → PTP（与网格页共享缓存）。
     * 用 bindingAdapterPosition 校验，避免 ViewHolder 被回收复用到其他页后旧图串页。
     */
    private fun loadInto(f: CameraFile, holder: PageViewHolder, position: Int) {
        lifecycleScope.launch {
            var bitmap = withContext(Dispatchers.IO) {
                thumbnailCache.get(f.handle, ThumbnailCache.PREVIEW_EDGE_PX)
            }
            if (bitmap == null) {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching { transferManager.fetchThumbnail(f.handle) }.getOrNull()
                }
                if (bytes != null) {
                    bitmap = withContext(Dispatchers.IO) {
                        thumbnailCache.putBytes(f.handle, bytes, ThumbnailCache.PREVIEW_EDGE_PX)
                    }
                }
            }
            if (holder.bindingAdapterPosition != position) return@launch // 已被复用，丢弃结果
            if (bitmap != null) {
                holder.pv.iv.setImageBitmap(bitmap)
                holder.pv.progress.visibility = View.GONE
                upgradePreviewIfNeeded(f, holder, position, bitmap)
            } else {
                holder.pv.progress.visibility = View.GONE
                holder.pv.error.visibility = View.VISIBLE
            }
        }
    }

    /**
     * 预览页命中磁盘里的网格小图时，后台再换一次相机大预览（0x90C4 / STA 内嵌 1620）。
     * 只对相机源生效，且以“比当前图更大”为唯一替换条件——STA 没有大内嵌图时
     * fetchThumbnail 仍可能返回 640，不会把已经显示的图换成更糊的。
     */
    private fun upgradePreviewIfNeeded(
        f: CameraFile,
        holder: PageViewHolder,
        position: Int,
        current: android.graphics.Bitmap
    ) {
        if (f.handle < 0) return
        if (maxOf(current.width, current.height) >= PREVIEW_MIN_EDGE_PX) return
        if (!previewHdInFlight.add(f.handle)) return
        lifecycleScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching { transferManager.fetchThumbnail(f.handle) }.getOrNull()
                } ?: return@launch
                val hd = withContext(Dispatchers.IO) {
                    thumbnailCache.putBytes(f.handle, bytes, ThumbnailCache.PREVIEW_EDGE_PX)
                } ?: return@launch
                if (holder.bindingAdapterPosition != position) return@launch
                if (maxOf(hd.width, hd.height) > maxOf(current.width, current.height)) {
                    holder.pv.iv.setImageBitmap(hd)
                }
            } finally {
                previewHdInFlight.remove(f.handle)
            }
        }
    }

    // ---------- F1：标记 ----------

    /** 监听标记变化（实时反映当前页标记态） */
    private fun observeMarkState() {
        lifecycleScope.launch {
            photoMarkRepository.observeAll().collect {
                val marked = withContext(Dispatchers.Default) {
                    photoMarkRepository.isMarked(file)
                }
                binding.tvMarkLabel.text = if (marked) "已标记" else "标记"
                binding.iconMark.alpha = if (marked) 1f else 0.55f
                renderMarkAccessibility(marked)
            }
        }
    }

    /** 切页时立即刷新标记态（不依赖 mark 变化事件） */
    private fun refreshMarkState() {
        lifecycleScope.launch {
            val marked = photoMarkRepository.isMarked(file)
            binding.tvMarkLabel.text = if (marked) "已标记" else "标记"
            binding.iconMark.alpha = if (marked) 1f else 0.55f
            renderMarkAccessibility(marked)
        }
    }

    private fun renderMarkAccessibility(marked: Boolean) {
        binding.btnMark.isSelected = marked
        binding.btnMark.contentDescription = getString(
            if (marked) R.string.album_preview_unmark else R.string.album_preview_mark
        )
    }

    private fun toggleMark() {
        lifecycleScope.launch {
            val marked = photoMarkRepository.isMarked(file)
            runCatching {
                if (marked) {
                    photoMarkRepository.unmark(listOf(file))
                } else {
                    photoMarkRepository.mark(listOf(file))
                    if (settings.markAutoDownload && transferManager.hasActiveSession()) {
                        transferManager.enqueue(filesToDownload(file))
                    }
                }
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Toggle mark failed")
            }
        }
    }

    // ---------- F3：拍摄信息（底部抽屉 + 复制全部） ----------

    private fun showInfoSheet() {
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { collectInfo() }
            val sheet = NlGlass.sheet(this@PreviewActivity)
            val container = android.widget.LinearLayout(this@PreviewActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(20))
            }
            val title = android.widget.TextView(this@PreviewActivity).apply {
                text = "拍摄信息"
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_title).toFloat())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            container.addView(title)

            val body = android.widget.TextView(this@PreviewActivity).apply {
                text = info.text
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_caption).toFloat())
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(getColor(R.color.text_primary))
                setPadding(0, dp(12), 0, dp(12))
                setTextIsSelectable(true)
            }
            container.addView(body)

            val copyBtn = android.widget.TextView(this@PreviewActivity).apply {
                text = "复制全部"
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_chip_selected)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setTextColor(getColor(R.color.on_primary))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_caption).toFloat())
                pressEffect()
                setOnClickListener {
                    val clipboard = getSystemService(
                        ClipboardManager::class.java
                    )
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("N-Link 拍摄信息", info.text)
                    )
                    NlFeedback.show(this@PreviewActivity, "已复制拍摄信息")
                    sheet.dismiss()
                }
            }
            val copyWrap = android.widget.FrameLayout(this@PreviewActivity)
            container.addView(copyWrap)
            copyWrap.addView(copyBtn)
            val scroll = android.widget.ScrollView(this@PreviewActivity).apply {
                isFillViewport = true
                addView(container)
            }
            copyBtn.minHeight = resources.getDimensionPixelSize(R.dimen.touch_target_primary)
            copyBtn.minWidth = resources.getDimensionPixelSize(R.dimen.touch_target_min)
            copyBtn.isFocusable = true
            ViewCompat.setAccessibilityHeading(title, true)
            sheet.setContentView(scroll)
            sheet.show()
        }
    }

    private data class InfoText(val text: String)

    /**
     * 数据源分级（PRD F3）：ObjectInfo 基本区恒可显示；参数区先试缩略图缓存磁盘文件
     * 的内嵌 EXIF，再试已归档原图；都拿不到按「—」兜底，不报错。
     */
    private fun collectInfo(): InfoText {
        val base = buildString {
            append("文件名: ").append(file.fileName).append('\n')
            append("格式: ").append(file.format.name).append('\n')
            append("大小: ").append(formatSize(file.size)).append('\n')
            file.captureTimeMillis?.let {
                append(
                    "拍摄时间: ").append(
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                        .format(java.util.Date(it))
                ).append('\n')
            }
        }
        val exifSources = sequence<ExifInterface?> {
            val thumbFile = runCatching { thumbnailCache.diskFile(file.handle) }.getOrNull()
            yield(thumbFile?.let { path ->
                runCatching { java.io.FileInputStream(path).use { ExifInterface(it) } }.getOrNull()
            })
            val localPath = downloadResults[currentPosition]
            if (localPath != null) {
                yield(runCatching {
                    contentResolver.openInputStream(Uri.parse(localPath))
                        ?.use { stream -> ExifInterface(stream) }
                }.getOrNull())
            }
        }
        for (exif in exifSources) {
            if (exif == null) continue
            val fNumber = rational(exif.getAttribute(ExifInterface.TAG_F_NUMBER))
            val exposure = rational(exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME))
            val focal = rational(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH))
            val hasParams = fNumber != null || exposure != null ||
                exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) != null
            if (!hasParams) continue

            fun tag(name: String): String = exif.getAttribute(name)?.ifBlank { null } ?: "—"
            val detail = buildString {
                append("光圈: ").append(fNumber?.let { "f/${String.format("%.1f", it)}" } ?: "—").append('\n')
                append("快门: ").append(
                    exposure?.let { formatExposure(it) } ?: "—"
                ).append('\n')
                append("ISO: ").append(tag(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)).append('\n')
                append("焦距: ").append(
                    focal?.let { "${if (it == it.toLong().toDouble()) it.toLong() else String.format("%.0f", it)} mm" } ?: "—"
                ).append('\n')
                append("机身: ").append(tag(ExifInterface.TAG_MODEL)).append('\n')
                append("镜头: ").append(tag(ExifInterface.TAG_LENS_MODEL)).append('\n')
            }
            return InfoText(base + "\n" + detail)
        }
        return InfoText(
            base + "\n光圈 / 快门 / ISO 等参数将在下载原图后完整展示。"
        )
    }

    /** EXIF 快门口径：与 ShutterCatalog 的 1s 分界规则一致（<1s 显示分数，≥1s 显示秒） */
    private fun formatExposure(seconds: Double): String =
        if (seconds < 1) "1/${(1 / seconds).roundToInt()} s" else "$seconds s"

    private fun rational(v: String?): Double? {
        val parts = v?.split("/") ?: return null
        val num = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        val den = parts.getOrNull(1)?.toDoubleOrNull() ?: return null
        return if (den == 0.0) null else num / den
    }

    // ---------- F4：分享（独立分享页） ----------

    /**
     * 大图页分享也走 ShareActivity：相机源可选预览副本/原图，已下载的用本地 URI，
     * 未下载的在分享页内按需下载；不再先弹一个两选项对话框再等导出。
     */
    private fun openSharePage() {
        // 本地照片的 handle 是 MediaStore ID 的负数；不能塞进相机源，否则分享页会去相机
        // 下载一个不存在的 handle。
        val isLocal = file.handle < 0
        val item = if (isLocal) {
            ShareDraft.ShareItem(
                fileName = file.fileName,
                size = file.size,
                format = file.format,
                localUri = localContentUri(file.handle).toString()
            )
        } else {
            ShareDraft.ShareItem(
                fileName = file.fileName,
                size = file.size,
                format = file.format,
                cameraFile = file,
                localUri = downloadResults[currentPosition]
            )
        }
        val draft = ShareDraft(
            items = listOf(item),
            origin = if (isLocal) ShareDraft.Origin.LOCAL else ShareDraft.Origin.CAMERA
        )
        ShareActivity.start(this, shareDraftStore.put(draft))
    }

    private fun localContentUri(handle: Int): Uri = Uri.withAppendedPath(
        android.provider.MediaStore.Files.getContentUri("external"),
        (-handle).toString()
    )

    // ---------- 下载（按当前页维护状态） ----------

    /**
     * 下载当前页原图 —— 交给 TransferManager 的应用级队列，不再绑在本页生命周期上。
     *
     * 旧实现在 `lifecycleScope` 里直接调 `downloadPhoto()`：退出预览 → 协程取消 →
     * 传输被就地掐断，半截临时文件也没人续，只能重新进入这张、再点一次下载才保存成功。
     * 入队后传输挂在 ConnectionService 的 scope 上，切页 / 退后台 / 关掉预览页都继续跑完，
     * 按钮态与进度由 [TransferManager.observeDownloadProgress] 单一数据源驱动
     * （见 [subscribeProgress] / [renderDownloadProgress]）。
     */
    private fun download() {
        val pos = currentPosition
        if (downloadResults.containsKey(pos)) return // 已下载，避免重复
        if (!transferManager.hasActiveSession()) {
            NlFeedback.show(this, "相机未连接，无法下载")
            return
        }
        binding.progressDownload.visibility = View.VISIBLE
        binding.progressDownload.isIndeterminate = true
        binding.tvDownloadLabel.text = "排队中"
        updateDownloadAccessibility()
        transferManager.enqueue(filesToDownload(file))
    }

    /**
     * v2.6.4：删除当前这张（相机卡上的原文件）。
     *
     * 走 [TransferManager.deleteFiles] —— 与相册网格多选删除同一条链路，
     * 不新增删除实现。删掉后：① 从本页列表摘除并刷新 ViewPager2；
     * ② 同步清掉这一张的标记，避免「已标记」栏留下指向已删文件的残影
     * （与 F1 AC-6 同一条约定）；③ 列表空了就退出本页。
     *
     * **不删手机本地副本**：本页只承载相机源（见 `startPreview` 传的是 handle/name/size），
     * 用户在相册里已经下载的那一副本由「本地照片」栏单独管理，删卡上原片不该顺手删本地。
     */
    private fun deleteCurrent() {
        val pos = currentPosition
        if (pos !in files.indices) return
        val target = files[pos]
        NlGlass.dialog(this)
            .setTitle("删除照片")
            .setMessage(
                "将删除相机存储卡上的：${target.fileName}\n\n" +
                    "此操作不可撤销；手机上已下载的副本不受影响。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                if (!transferManager.hasActiveSession()) {
                    NlFeedback.show(this, "相机未连接，无法删除")
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val deleted = transferManager.deleteFiles(listOf(target))
                    if (deleted.isEmpty()) {
                        NlFeedback.show(this@PreviewActivity, "删除失败，相机可能不支持该操作")
                        return@launch
                    }
                    photoMarkRepository.unmark(listOf(target))
                    val remaining = files.toMutableList().also { it.removeAt(pos) }
                    if (remaining.isEmpty()) {
                        // 先收页面：空 adapter 时若再触发 onPageSelected，旧代码会
                        // 用 files[0] 访问空列表。这里不再先 notify 再 finish。
                        NlFeedback.show(this@PreviewActivity, "已删除")
                        finish()
                        return@launch
                    }
                    files = remaining
                    // 精确移除一格而不是全量刷新：ViewPager2 能据此把当前页
                    // 收敛到有效下标，删最后一张时不会短暂停在已不存在的尾页。
                    binding.vpPreview.adapter?.notifyItemRemoved(pos)
                    currentPosition = pos.coerceAtMost(remaining.lastIndex)
                    file = remaining[currentPosition]
                    binding.vpPreview.setCurrentItem(currentPosition, false)
                    updateTopBar()
                    refreshMarkState()
                    NlFeedback.show(this@PreviewActivity, "已删除 ${target.fileName}")
                }
            }
            .show()
    }

    /** 兼容旧逻辑：下载状态（当前页），主要由 downloadResults 维护 */
    private fun dp(value: Int): Int =
        android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024f / 1024f)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024f)
        else -> "$bytes B"
    }
}
