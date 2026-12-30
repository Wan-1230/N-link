package com.nikonlink.app.camera.gallery

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.nikonlink.app.R
import com.nikonlink.app.databinding.ItemPhotoDateHeaderBinding
import com.nikonlink.app.databinding.ItemPhotoGridBinding
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.ui.pressEffect
import java.util.Calendar
import java.util.Locale
import com.nikonlink.app.shared.ui.Motion

/**
 * 网格里的一行：要么是日期分组标题，要么是一张照片。
 *
 * 用密封接口而不是两套列表，是为了让 DiffUtil 对「标题 + 照片」这一整条
 * 扁平序列统一计算，避免分组变化时的下标错位。
 */
sealed interface PhotoGridItem {

    /** 日期分组标题行 */
    data class DateHeader(
        /** 分组稳定键（如 20260903 / unknown），DiffUtil 用 */
        val key: String,
        /** 展示用的日期文案（今天 / 昨天 / 2026年9月3日 / 未知日期） */
        val label: String,
        /** 该分组下全部照片的 handle，供整组全选 / 取消全选 */
        val handles: List<Int>
    ) : PhotoGridItem

    /** 一个照片格子 */
    data class Photo(val file: CameraFile) : PhotoGridItem
}

/**
 * 相册风格照片网格适配器（黑白设计语言）
 * 自适应网格 + 右上角黑色对勾 + 左下角格式角标
 * 交互：点击进入全屏预览，长按进入多选模式
 *
 * 性能优化: Bitmap 统一由 ThumbnailCache（内存 LRU + 磁盘）管理，
 * 不再持有自己的解码缓存；缩略图按可见性按需加载（onRequestThumb），
 * 解码全部在后台线程完成，主线程只做 setImageBitmap。
 *
 * Bug修复: 旧版 submit() 在 DiffUtil 计算前就把 selected 换成新集合，
 * 导致新旧内容比较永远相等、不触发重绑定 —— 表现为第二张起无选中反馈。
 * 现在保留 oldSelected 参与比较，并用 payload 对每次勾选/取消播放独立动画。
 *
 * 按日期分组: [submit] 传入 groupByDate = true 时，会在相邻同日的照片前插入
 * [PhotoGridItem.DateHeader] 标题行，标题右侧提供整组全选 / 取消全选。
 * 标题行需要在网格里按当前列数占满整行，由调用方给 GridLayoutManager 配
 * SpanSizeLookup（见 [isHeaderAt]）。
 */
class PhotoGridAdapter(
    private val cache: ThumbnailCache,
    private val onItemClick: (CameraFile, Int) -> Unit,
    /** 长按回调带 adapterPosition：模块 4.4 滑动多选以它为锚点 */
    private val onItemLongClick: (CameraFile, Int) -> Unit,
    private val onRequestThumb: (CameraFile) -> Unit,
    private val onToggleGroupSelection: (List<Int>) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"
        private const val PAYLOAD_THUMB = "payload_thumb"
        private const val PAYLOAD_MARK = "payload_mark"
        private const val PAYLOAD_DOWNLOADED = "payload_downloaded"

        private const val TYPE_PHOTO = 0
        private const val TYPE_DATE_HEADER = 1

        /** 取不到拍摄时间的文件的分组键与标题 */
        private const val KEY_UNKNOWN_DATE = "unknown"
        private const val UNKNOWN_DATE_LABEL = "未知日期"
    }

    private var items: List<PhotoGridItem> = emptyList()
    private var selected: Set<Int> = emptySet()
    private var loadedThumbs: Set<Int> = emptySet()
    private var marked: Set<Int> = emptySet()
    private var downloaded: Set<Int> = emptySet()

    /**
     * handle → 扁平位置。缩略图是按单张到达的，UI 只需要刷新那一格；
     * 没有这张表就只能先 `indexOfFirst` 扫全表，或者在每次到达时重绑整个可见范围。
     */
    private var positionByHandle: Map<Int, Int> = emptyMap()

    /** 当前展示的照片列表（不含日期标题）。排序变更后供 Fragment 定位锚点项用 */
    val currentList: List<CameraFile>
        get() = items.mapNotNull { (it as? PhotoGridItem.Photo)?.file }

    /**
     * B2：只重绘**单张**缩略图（局部 payload 刷新，不走全量 DiffUtil）。
     *
     * 缩略图是一张一张到达的。旧实现每到达一张就刷新整个可见范围，
     * 屏幕上十几二十个格子全部重绑；快速滑动时 PTP 队列接连落地，主线程被反复占满。
     *
     * 不按可见性过滤：RecyclerView 的 item cache 会保留刚滚出的 ViewHolder，
     * 漏发更新会让它带着"没图"的中间态再次进屏。更新操作只对已挂载的 holder
     * 产生实际绑定，屏幕外的位置几乎零成本。
     */
    fun notifyThumbChanged(handle: Int) {
        val position = positionByHandle[handle] ?: return
        notifyItemChanged(position, PAYLOAD_THUMB)
    }

    /** 多选模式：显示对勾容器 */
    var multiSelectMode: Boolean = false

    /**
     * 快速滑动中（拖拽/惯性滚动）标志。
     *
     * 花屏与动画堆叠的主因：网格高速滚动时 ViewHolder 被疯狂复用，
     * 每个复用都触发一次 150ms 的勾选 AnimatorSet；这些动画在复用瞬间被 cancel，
     * 但 `AnimatorListenerAdapter.onAnimationEnd` 在 cancel 后**仍会被调用**，
     * 于是"上一张照片的取消动画"把"这一张照片刚设好的对勾"又隐藏掉 ——
     * 表现为对勾闪烁、遮罩半透明残留、整块格子发灰（花屏）。
     *
     * 置 true 时：不再启动任何动画，直接把属性设到终值；同时暂停缩略图请求，
     * 滚动停止后由 Fragment 统一为可见项补请求。
     */
    @Volatile
    var fastScrolling: Boolean = false
        private set

    /** 供 Fragment 的滚动监听调用：快速滑动期间关动画 + 暂停缩略图请求。 */
    fun setFastScrolling(fast: Boolean) {
        fastScrolling = fast
    }

    fun submit(
        newItems: List<CameraFile>,
        newSelected: Set<Int>,
        newThumbs: Set<Int>,
        newMarked: Set<Int> = marked,
        newDownloaded: Set<Int> = downloaded,
        groupByDate: Boolean = false
    ) {
        val newFlat = buildItems(newItems, groupByDate)
        val oldItems = items
        // 关键: 先缓存旧状态，再赋值，DiffUtil 才能感知选中变化
        val oldSelected = selected
        val oldThumbs = loadedThumbs
        val oldMarked = marked
        val oldDownloaded = downloaded
        items = newFlat
        selected = newSelected
        loadedThumbs = newThumbs
        marked = newMarked
        downloaded = newDownloaded

        val positions = HashMap<Int, Int>(newFlat.size)
        newFlat.forEachIndexed { index, item ->
            if (item is PhotoGridItem.Photo) positions[item.file.handle] = index
        }
        positionByHandle = positions

        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldItems.size
            override fun getNewListSize() = items.size

            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val oldItem = oldItems[oldPos]
                val newItem = items[newPos]
                return when {
                    oldItem is PhotoGridItem.Photo && newItem is PhotoGridItem.Photo ->
                        oldItem.file.handle == newItem.file.handle
                    oldItem is PhotoGridItem.DateHeader && newItem is PhotoGridItem.DateHeader ->
                        oldItem.key == newItem.key
                    else -> false
                }
            }

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val oldItem = oldItems[oldPos]
                val newItem = items[newPos]
                return when {
                    oldItem is PhotoGridItem.Photo && newItem is PhotoGridItem.Photo -> {
                        val h = newItem.file.handle
                        val selChanged = (h in oldSelected) != (h in newSelected)
                        val thumbChanged = newThumbs.contains(h) && !oldThumbs.contains(h)
                        val markChanged = (h in oldMarked) != (h in newMarked)
                        val downloadedChanged = (h in oldDownloaded) != (h in newDownloaded)
                        !selChanged && !thumbChanged && !markChanged && !downloadedChanged &&
                            oldItem.file == newItem.file
                    }
                    oldItem is PhotoGridItem.DateHeader && newItem is PhotoGridItem.DateHeader ->
                        oldItem.label == newItem.label &&
                            oldItem.handles == newItem.handles &&
                            oldItem.handles.count { it in oldSelected } ==
                            newItem.handles.count { it in newSelected }
                    else -> false
                }
            }

            override fun getChangePayload(oldPos: Int, newPos: Int): Any? {
                val oldItem = oldItems[oldPos]
                val newItem = items[newPos]
                return when {
                    oldItem is PhotoGridItem.Photo && newItem is PhotoGridItem.Photo -> {
                        val h = newItem.file.handle
                        val selChanged = (h in oldSelected) != (h in newSelected)
                        val thumbChanged = newThumbs.contains(h) && !oldThumbs.contains(h)
                        val markChanged = (h in oldMarked) != (h in newMarked)
                        val downloadedChanged = (h in oldDownloaded) != (h in newDownloaded)
                        // 多维变化叠加时退化为全量重绑定（null payload）
                        val changed =
                            listOf(selChanged, thumbChanged, markChanged, downloadedChanged).count { it }
                        if (changed > 1) return null
                        when {
                            selChanged -> PAYLOAD_SELECTION
                            thumbChanged -> PAYLOAD_THUMB
                            markChanged -> PAYLOAD_MARK
                            downloadedChanged -> PAYLOAD_DOWNLOADED
                            else -> null
                        }
                    }
                    // 标题行的「全选 / 取消全选」文案随组内选中状态翻转
                    oldItem is PhotoGridItem.DateHeader && newItem is PhotoGridItem.DateHeader ->
                        if (oldItem.label == newItem.label && oldItem.handles == newItem.handles &&
                            oldItem.handles.count { it in oldSelected } !=
                            newItem.handles.count { it in newSelected }
                        ) PAYLOAD_SELECTION else null
                    else -> null
                }
            }
        }).dispatchUpdatesTo(this)
    }

    /** 该分组是否已整组选中 */
    private fun isGroupAllSelected(header: PhotoGridItem.DateHeader, from: Set<Int>): Boolean =
        header.handles.isNotEmpty() && header.handles.all { it in from }

    /** 该位置是否为日期标题行（供 SpanSizeLookup 判定占满整行） */
    fun isHeaderAt(position: Int): Boolean =
        items.getOrNull(position) is PhotoGridItem.DateHeader

    /** 该位置对应的照片；标题行返回 null（供滚动锚点定位） */
    fun itemAt(position: Int): CameraFile? =
        (items.getOrNull(position) as? PhotoGridItem.Photo)?.file

    /** 照片在扁平序列（含标题行）中的位置，找不到返回 -1 */
    fun indexOfHandle(handle: Int): Int = positionByHandle[handle] ?: -1

    /**
     * 构造扁平展示序列：按日期分组时在「相邻同日」的照片段前插入标题行。
     *
     * 只合并相邻同日的连续段，不整体重排 —— 这样既尊重用户选定的排序，
     * 又能在按拍摄时间排序（默认）时天然按日成块。
     */
    private fun buildItems(files: List<CameraFile>, groupByDate: Boolean): List<PhotoGridItem> {
        if (!groupByDate) return files.map { PhotoGridItem.Photo(it) }

        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        // 复用的临时 Calendar：单线程顺序执行，避免每个文件都新建实例
        val scratch = Calendar.getInstance()

        val keys = ArrayList<String>(files.size)
        val labels = ArrayList<String>(files.size)
        for (file in files) {
            val millis = file.captureTimeMillis
            if (millis == null) {
                keys += KEY_UNKNOWN_DATE
                labels += UNKNOWN_DATE_LABEL
            } else {
                scratch.timeInMillis = millis
                keys += String.format(
                    Locale.US, "%04d%02d%02d",
                    scratch.get(Calendar.YEAR),
                    scratch.get(Calendar.MONTH) + 1,
                    scratch.get(Calendar.DAY_OF_MONTH)
                )
                labels += formatDateLabel(scratch, today, yesterday)
            }
        }

        val result = ArrayList<PhotoGridItem>(files.size + 8)
        var i = 0
        while (i < files.size) {
            val key = keys[i]
            var j = i + 1
            while (j < files.size && keys[j] == key) j++
            val handles = ArrayList<Int>(j - i)
            for (k in i until j) handles += files[k].handle
            result += PhotoGridItem.DateHeader(key = key, label = labels[i], handles = handles)
            for (k in i until j) result += PhotoGridItem.Photo(files[k])
            i = j
        }
        return result
    }

    /** 日期标题文案：今天 / 昨天 / 同年省略年份 */
    private fun formatDateLabel(cal: Calendar, today: Calendar, yesterday: Calendar): String {
        if (isSameDay(cal, today)) return "今天"
        if (isSameDay(cal, yesterday)) return "昨天"
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        return if (year == today.get(Calendar.YEAR)) "${month}月${day}日"
        else "${year}年${month}月${day}日"
    }

    private fun isSameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    override fun getItemViewType(position: Int): Int =
        if (items[position] is PhotoGridItem.DateHeader) TYPE_DATE_HEADER else TYPE_PHOTO

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_DATE_HEADER) {
            DateHeaderViewHolder(
                ItemPhotoDateHeaderBinding.inflate(inflater, parent, false)
            )
        } else {
            GridViewHolder(ItemPhotoGridBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is PhotoGridItem.Photo -> {
                // 缩略图请求与占位态统一由 applyThumb 负责：滚动中不请求、只落占位，
                // 停稳后 Fragment 会按可见范围补一次
                (holder as GridViewHolder).bind(item.file, animate = false)
            }
            is PhotoGridItem.DateHeader -> (holder as DateHeaderViewHolder).bind(item)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        // 局部刷新: 选中变化播放勾选动画，缩略图变化只更新图片
        when (val item = items[position]) {
            is PhotoGridItem.Photo -> {
                val viewHolder = holder as GridViewHolder
                payloads.forEach { payload ->
                    when (payload) {
                        PAYLOAD_SELECTION -> viewHolder.applySelection(
                            item.file.handle in selected,
                            animate = true
                        )
                        PAYLOAD_THUMB -> viewHolder.applyThumb(item.file)
                        PAYLOAD_MARK -> viewHolder.applyMark(item.file.handle in marked)
                        PAYLOAD_DOWNLOADED -> viewHolder.applyDownloaded(item.file.handle in downloaded)
                    }
                }
            }
            is PhotoGridItem.DateHeader -> {
                val viewHolder = holder as DateHeaderViewHolder
                if (payloads.contains(PAYLOAD_SELECTION)) {
                    viewHolder.applySelection(isGroupAllSelected(item, selected))
                }
            }
        }
    }

    override fun getItemCount(): Int = items.size

    /**
     * 放大 ViewHolder 回收池。默认每种类型只留 5 个，三列网格快速甩动时回收池
     * 周转不过来，会不停走 onCreateViewHolder（inflate 一整棵树）——这是滑动中
     * 另一处明显的主线程尖峰。
     */
    fun configureRecycledViewPool(pool: RecyclerView.RecycledViewPool) {
        pool.setMaxRecycledViews(TYPE_PHOTO, 24)
        pool.setMaxRecycledViews(TYPE_DATE_HEADER, 6)
    }

    /** 日期分组标题行 */
    inner class DateHeaderViewHolder(
        private val binding: ItemPhotoDateHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        /** 当前标题行对应的整组 handle；点击监听只装一次，绑定只换数据 */
        private var handles: List<Int> = emptyList()

        /** 上次渲染的全选态：同一状态重复 bind 不再重新取 drawable / ColorStateList */
        private var renderedAllSelected: Boolean? = null

        init {
            binding.tvSelectGroup.minHeight = itemView.resources.getDimensionPixelSize(
                if (GlassTokens.largeFont(itemView.context)) R.dimen.touch_target_primary
                else R.dimen.touch_target_min
            )
            ViewCompat.setAccessibilityDelegate(binding.tvSelectGroup, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            })
            binding.tvSelectGroup.pressEffect()
            binding.tvSelectGroup.setOnClickListener { onToggleGroupSelection(handles) }
        }

        fun bind(header: PhotoGridItem.DateHeader) {
            handles = header.handles
            if (binding.tvDate.text?.toString() != header.label) {
                binding.tvDate.text = header.label
            }
            applySelection(isGroupAllSelected(header, selected))
        }

        /** 组内全选时按钮反色，文案切成「取消全选」 */
        fun applySelection(allSelected: Boolean) {
            val context = itemView.context
            val action = context.getString(
                if (allSelected) R.string.album_group_deselect_all else R.string.album_group_select_all
            )
            binding.tvSelectGroup.contentDescription = context.getString(
                R.string.album_group_description, binding.tvDate.text, handles.size, action
            )
            binding.tvSelectGroup.isSelected = allSelected
            ViewCompat.setStateDescription(binding.tvSelectGroup, context.getString(
                R.string.album_group_partial, handles.count { it in selected }
            ))
            if (renderedAllSelected == allSelected) return
            renderedAllSelected = allSelected
            binding.tvSelectGroup.text = action
            binding.tvSelectGroup.setBackgroundResource(
                if (allSelected) R.drawable.bg_chip_selected else R.drawable.bg_chip
            )
            binding.tvSelectGroup.setTextColor(
                ContextCompat.getColor(
                    itemView.context,
                    if (allSelected) R.color.on_primary else R.color.text_primary
                )
            )
        }
    }

    inner class GridViewHolder(
        private val binding: ItemPhotoGridBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var currentAnimators: AnimatorSet? = null

        /**
         * 当前绑定的 handle。动画结束回调里用它做"身份校验"：
         * ViewHolder 已被复用到别的照片时，旧动画的收尾动作必须作废，
         * 否则会把新照片的 UI 状态改掉（对勾消失/遮罩残留 = 花屏）。
         */
        private var boundHandle: Int = -1

        /** 当前格子的文件；点击回调在绑定后按 `bindingAdapterPosition` 取值 */
        private var boundFile: CameraFile? = null

        init {
            // 监听器只装一次：每次 bind 都 new 两个 lambda 会在快速滑动时持续制造垃圾
            if (GlassTokens.largeFont(itemView.context)) {
                val size = (32 * itemView.resources.displayMetrics.density).toInt()
                binding.checkContainer.layoutParams = binding.checkContainer.layoutParams.apply {
                    width = size
                    height = size
                }
            }
            ViewCompat.setAccessibilityDelegate(binding.root, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    val checked = boundHandle in selected
                    info.className = if (multiSelectMode) android.widget.CheckBox::class.java.name
                        else android.widget.Button::class.java.name
                    info.isCheckable = multiSelectMode
                    info.isChecked = checked
                    val action = when {
                        !multiSelectMode -> R.string.album_photo_open
                        checked -> R.string.album_photo_deselect
                        else -> R.string.album_photo_select
                    }
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_CLICK, itemView.context.getString(action)
                    ))
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK,
                        itemView.context.getString(R.string.album_photo_start_selection)
                    ))
                }
            })
            binding.root.setOnClickListener {
                val file = boundFile ?: return@setOnClickListener
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onItemClick(file, position)
            }
            binding.root.setOnLongClickListener {
                val file = boundFile ?: return@setOnLongClickListener false
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                onItemLongClick(file, position)
                true
            }
        }

        /** 取消在途动画并摘掉监听器，杜绝 cancel 后的残留回调。 */
        private fun cancelAnimators() {
            currentAnimators?.let { animator ->
                animator.removeAllListeners()
                animator.cancel()
            }
            currentAnimators = null
        }

        /** 只在真正变化时赋值：避免重复 invalidate / 属性动画调度 */
        private fun setVisibility(view: View, visibility: Int) {
            if (view.visibility != visibility) view.visibility = visibility
        }

        /** 把所有可能被动画改写的属性一次性复位，消除复用带来的中间态残影。 */
        private fun resetAnimatableProperties() {
            if (binding.root.alpha != 1f) binding.root.alpha = 1f
            if (binding.checkContainer.alpha != 1f) binding.checkContainer.alpha = 1f
            if (binding.checkContainer.scaleX != 1f) binding.checkContainer.scaleX = 1f
            if (binding.checkContainer.scaleY != 1f) binding.checkContainer.scaleY = 1f
            if (binding.viewSelectedMask.alpha != 1f) binding.viewSelectedMask.alpha = 1f
        }

        fun bind(file: CameraFile, animate: Boolean) {
            cancelAnimators()
            resetAnimatableProperties()
            boundHandle = file.handle
            boundFile = file
            val badge = when (file.format) {
                // FR-17：合并后这一格代表"这一次拍摄"，角标必须说清里面有两张——
                // 否则界面看着是一张 NEF、实际排队是两个文件，用户无从核对
                CameraFileFormat.RAW -> if (file.pairedJpegHandle != null) "RAW+JPG" else "RAW"
                CameraFileFormat.JPEG -> "JPG"
                CameraFileFormat.VIDEO -> "视频"
                else -> "文件"
            }
            if (binding.tvFormatBadge.text?.toString() != badge) {
                binding.tvFormatBadge.text = badge
            }
            applySelection(file.handle in selected, animate)
            applyThumb(file)
            applyMark(file.handle in marked)
            applyDownloaded(file.handle in downloaded)
        }

        private fun updateAccessibility() {
            val file = boundFile ?: return
            val context = itemView.context
            val labels = mutableListOf(context.getString(
                R.string.album_photo_description, file.fileName, binding.tvFormatBadge.text
            ))
            if (file.handle in marked) labels += context.getString(R.string.album_photo_marked)
            if (file.handle in downloaded) labels += context.getString(R.string.album_photo_downloaded)
            binding.root.contentDescription = labels.joinToString("，")
            binding.root.isSelected = file.handle in selected
        }

        /** F1：星形标记角标（常驻，非多选态也可见） */
        fun applyMark(isMarked: Boolean) {
            setVisibility(binding.ivMarkBadge, if (isMarked) View.VISIBLE else View.GONE)
            updateAccessibility()
        }

        /** F2：已下载角标（右下角对勾胶囊） */
        fun applyDownloaded(isDownloaded: Boolean) {
            setVisibility(binding.tvDownloadedBadge, if (isDownloaded) View.VISIBLE else View.GONE)
            updateAccessibility()
        }

        /** 当前画着的是实心圈还是空心圈：null = 还没画过。只在变化时换背景，滚动重绑不重复设置 */
        private var renderedRingFilled: Boolean? = null

        /** 选择圈：实心带勾 = 已选；空心 = 多选态下未选 */
        private fun showRing(filled: Boolean) {
            if (renderedRingFilled != filled) {
                renderedRingFilled = filled
                binding.checkImage.setBackgroundResource(
                    if (filled) R.drawable.bg_select_filled else R.drawable.bg_select_ring
                )
            }
            setVisibility(binding.checkTick, if (filled) View.VISIBLE else View.GONE)
        }

        /** 未选中的终态：多选态留一个空心圈提示「可选」，非多选态整个隐藏 */
        private fun showIdle() {
            setVisibility(binding.viewSelectedMask, View.GONE)
            if (multiSelectMode) {
                showRing(filled = false)
                setVisibility(binding.checkContainer, View.VISIBLE)
                if (binding.checkContainer.alpha != 1f) binding.checkContainer.alpha = 1f
                if (binding.checkContainer.scaleX != 1f) binding.checkContainer.scaleX = 1f
                if (binding.checkContainer.scaleY != 1f) binding.checkContainer.scaleY = 1f
            } else {
                setVisibility(binding.checkContainer, View.GONE)
            }
        }

        /** 选中状态渲染 + 勾选/取消动画（每次切换都触发） */
        fun applySelection(isSelected: Boolean, animate: Boolean) {
            updateAccessibility()
            // 取消在途动画并摘监听：cancel 后 onAnimationEnd 仍会回调的时代结束
            cancelAnimators()
            resetAnimatableProperties()
            // 快速滑动中一律走无动画直设终值，动画留到滚动停止后再播
            val shouldAnimate = animate && !fastScrolling && UiFlags.pressMotionEnabled(itemView.context)
            val handleAtStart = boundHandle

            if (isSelected) {
                showRing(filled = true)
                setVisibility(binding.checkContainer, View.VISIBLE)
                setVisibility(binding.viewSelectedMask, View.VISIBLE)
                if (binding.root.alpha != 0.92f) binding.root.alpha = 0.92f
                if (shouldAnimate) {
                    // 对勾: 缩放+淡入 0.15s；遮罩: 淡入
                    binding.checkContainer.scaleX = 0.5f
                    binding.checkContainer.scaleY = 0.5f
                    binding.checkContainer.alpha = 0f
                    binding.viewSelectedMask.alpha = 0f
                    currentAnimators = AnimatorSet().apply {
                        playTogether(
                            ObjectAnimator.ofFloat(binding.checkContainer, View.SCALE_X, 0.5f, 1f),
                            ObjectAnimator.ofFloat(binding.checkContainer, View.SCALE_Y, 0.5f, 1f),
                            ObjectAnimator.ofFloat(binding.checkContainer, View.ALPHA, 0f, 1f),
                            ObjectAnimator.ofFloat(binding.viewSelectedMask, View.ALPHA, 0f, 1f),
                            ObjectAnimator.ofFloat(binding.root, View.ALPHA, 1f, 0.92f)
                        )
                        duration = Motion.FAST
                        start()
                    }
                } else {
                    binding.checkContainer.scaleX = 1f
                    binding.checkContainer.scaleY = 1f
                    binding.checkContainer.alpha = 1f
                    binding.viewSelectedMask.alpha = 1f
                }
            } else {
                // 只有从「实心带勾」退回时才播收起动画；本来就是空心圈的格子直接落终态，
                // 否则每次刷新都会看到空心圈缩一下又弹回来
                val wasFilled = binding.checkContainer.visibility == View.VISIBLE &&
                    binding.checkTick.visibility == View.VISIBLE
                if (shouldAnimate && wasFilled) {
                    // 取消勾选: 对勾淡出缩小后回到空心圈 / 隐藏
                    currentAnimators = AnimatorSet().apply {
                        playTogether(
                            ObjectAnimator.ofFloat(binding.checkContainer, View.SCALE_X, 1f, 0.5f),
                            ObjectAnimator.ofFloat(binding.checkContainer, View.SCALE_Y, 1f, 0.5f),
                            ObjectAnimator.ofFloat(binding.checkContainer, View.ALPHA, 1f, 0f),
                            ObjectAnimator.ofFloat(binding.viewSelectedMask, View.ALPHA, 1f, 0f),
                            ObjectAnimator.ofFloat(binding.root, View.ALPHA, 0.92f, 1f)
                        )
                        duration = Motion.FAST
                        addListener(object : android.animation.AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: android.animation.Animator) {
                                // 身份校验：ViewHolder 已被复用到别的照片时，
                                // 这张旧照片的收尾动作必须作废，否则会把新格子的
                                // 对勾/遮罩改掉（快速滑动花屏的直接来源）
                                if (boundHandle != handleAtStart) return
                                showIdle()
                            }
                        })
                        start()
                    }
                } else {
                    showIdle()
                    binding.checkContainer.alpha = 1f
                    binding.viewSelectedMask.alpha = 1f
                    if (binding.root.alpha != 1f) binding.root.alpha = 1f
                }
            }
        }

        /** 缩略图渲染：缓存命中直接展示，未命中显示进度占位并等待 payload 刷新 */
        fun applyThumb(file: CameraFile) {
            val bmp = cache.fromMemory(file.handle)
            if (bmp != null) {
                setVisibility(binding.progressThumb, View.GONE)
                // 用位图实例本身做去重：同一张图重复 bind 不再触发一次纹理上传；
                // 高清替换时是新 Bitmap，tag 不同，自然会换上去。
                if (binding.ivThumb.tag !== bmp) {
                    binding.ivThumb.setImageBitmap(bmp)
                    binding.ivThumb.tag = bmp
                }
            } else {
                if (binding.ivThumb.tag != null) {
                    binding.ivThumb.setImageDrawable(null)
                    binding.ivThumb.tag = null
                }
                // 滚动中不启动 indeterminate：一屏十几二十个转圈各自 60fps 重绘，
                // 而快速滑动时没人看得清；停稳后可见范围刷新会恢复。
                setVisibility(
                    binding.progressThumb,
                    if (fastScrolling) View.GONE else View.VISIBLE
                )
                // 局部 payload 刷新也要能自愈：内存被 LruCache 驱逐后，只重绘不补请求
                // 会把这个格子永远留在转圈态。requestThumbnail 内部按 handle 去重，
                // 与可见范围补请求重复调用不会多发一次网络请求。
                if (!fastScrolling) onRequestThumb(file)
            }
        }
    }
}
