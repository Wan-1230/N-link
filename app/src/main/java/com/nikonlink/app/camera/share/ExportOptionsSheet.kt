package com.nikonlink.app.camera.share

import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.glass.NlGlass

/**
 * 出片设置面板（PRD v4.1 FR-60/61/63）：
 * 相框模板（自产 ≥10 套）· 自定义水印 · 颗粒 · LUT 库（分类/强度/旁路）。
 *
 * 复用 `NlGlass.sheet` 与 `TransferQueueSheet` 的编程式布局风格；
 * 只改 `AppSettings` 与回调，不直接碰导出（由 ShareActivity 触发重新准备）。
 */
internal class ExportOptionsSheet(
    private val activity: AppCompatActivity,
    private val settings: AppSettings,
    private val store: LutStore,
    private val onChanged: () -> Unit,
    /** FR-64a：由 ShareActivity 提供文件选择（面板本身不持有 ActivityResult）。 */
    private val onPickNp3: (() -> Unit)? = null
) {

    private val ctx get() = activity
    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    private fun captionPx(): Float = ctx.resources.getDimensionPixelSize(R.dimen.font_caption).toFloat()
    private fun bodyPx(): Float = ctx.resources.getDimensionPixelSize(R.dimen.font_body).toFloat()

    fun show() {
        val sheet = NlGlass.sheet(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(ctx).apply {
            text = "出片设置"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyPx())
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
        })
        root.addView(TextView(ctx).apply {
            text = "只作用于预览副本；原图始终按原始文件分享。改动后会自动重新准备。"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setTextColor(ctx.getColor(R.color.text_tertiary))
            setPadding(0, dp(4), 0, dp(8))
        })

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)

        val ui = com.nikonlink.app.shared.ui.glass.UiFlags
        if (ui.exportTemplatesEnabled(ctx)) {
            body.addView(sectionTitle("相框模板"))
            body.addView(buildTemplateRow())
        }
        if (ui.exportCustomWatermarkEnabled(ctx)) {
            body.addView(sectionTitle("自定义水印"))
            body.addView(buildWatermarkSection())
        }
        if (ui.exportGrainEnabled(ctx)) {
            body.addView(sectionTitle("颗粒"))
            body.addView(buildGrainSection())
        }

        if (com.nikonlink.app.shared.ui.glass.UiFlags.cropExportEnabled(ctx)) {
            body.addView(sectionTitle("裁剪 / 校正"))
            body.addView(buildCropSection())
        }

        body.addView(sectionTitle("LUT 库"))
        body.addView(buildLutSection())

        body.addView(sectionTitle("NP3 优化校准（用户自有文件）"))
        body.addView(buildNp3Section())

        root.addView(TextView(ctx).apply {
            text = "完成"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setBackgroundResource(R.drawable.bg_chip_selected)
            setTextColor(ctx.getColor(R.color.on_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                onChanged()
                sheet.dismiss()
            }
        })

        sheet.setContentView(root)
        sheet.show()
    }

    private fun sectionTitle(t: String) = TextView(ctx).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text_primary))
        setPadding(0, dp(12), 0, dp(6))
    }

    private fun chip(label: String, selected: Boolean, onTap: () -> Unit) = TextView(ctx).apply {
        text = label
        gravity = Gravity.CENTER
        minHeight = dp(36)
        setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip)
        setTextColor(ctx.getColor(if (selected) R.color.on_primary else R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
        setPadding(dp(12), dp(8), dp(12), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) }
        setOnClickListener { onTap() }
    }

    private fun row(vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    private fun hScroll(v: View) = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(v)
    }

    // ─── 模板 ───

    private fun buildTemplateRow(): View {
        val current = settings.exportTemplateId
        val flow = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val all = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        all.addView(chip("不用模板", current.isBlank()) {
            settings.exportTemplateId = ""
            rebuild()
        })
        ExportTemplates.ALL.forEach { t ->
            all.addView(chip(t.displayName, current == t.id) {
                settings.exportTemplateId = t.id
                rebuild()
            })
        }
        flow.addView(hScroll(all))
        return flow
    }

    private fun rebuild() {
        onChanged()
        show()
    }

    // ─── 水印 ───

    private fun buildWatermarkSection(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val edit = android.widget.EditText(ctx).apply {
            hint = "水印文字（留空则不用）"
            setText(settings.exportWatermarkText)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setTextColor(ctx.getColor(R.color.text_primary))
            setHintTextColor(ctx.getColor(R.color.text_tertiary))
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    settings.exportWatermarkText = s?.toString().orEmpty()
                }
            })
        }
        col.addView(edit, LinearLayout.LayoutParams(MatchParent, WrapContent).apply { topMargin = dp(4) })

        val anchors = listOf(
            "TOP_LEFT" to "左上", "TOP_CENTER" to "上中", "TOP_RIGHT" to "右上",
            "MIDDLE_LEFT" to "左", "MIDDLE_CENTER" to "中", "MIDDLE_RIGHT" to "右",
            "BOTTOM_LEFT" to "左下", "BOTTOM_CENTER" to "下中", "BOTTOM_RIGHT" to "右下"
        )
        val anchorRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        anchors.forEach { (name, label) ->
            anchorRow.addView(chip(label, settings.exportWatermarkAnchor == name) {
                settings.exportWatermarkAnchor = name
                rebuild()
            })
        }
        col.addView(hScroll(anchorRow).apply {
            layoutParams = LinearLayout.LayoutParams(MatchParent, WrapContent).apply { topMargin = dp(6) }
        })
        col.addView(seekRow("不透明度", settings.exportWatermarkOpacity, 0..100) {
            settings.exportWatermarkOpacity = it
        })
        return col
    }

    // ─── 颗粒 ───

    private fun buildGrainSection(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(seekRow("强度（0 = 关）", settings.exportGrain, 0..100) {
            settings.exportGrain = it
        })
        col.addView(seekRow("粗度（1 细 · 4 粗）", settings.exportGrainCoarseness, 1..4) {
            settings.exportGrainCoarseness = it
        })
        col.addView(seekRow("亮部权重（0 无 · 100 同暗部）", settings.exportGrainHighlightShare, 0..100) {
            settings.exportGrainHighlightShare = it
        })
        return col
    }

    private fun seekRow(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MatchParent, WrapContent).apply { topMargin = dp(4) }
        }
        val tv = TextView(ctx).apply {
            text = "$label：$value"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setTextColor(ctx.getColor(R.color.text_secondary))
            minWidth = dp(96)
        }
        val bar = SeekBar(ctx).apply {
            max = (range.last - range.first).coerceAtLeast(1)
            progress = (value - range.first).coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(0, WrapContent, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = range.first + p
                    tv.text = "$label：$v"
                    onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        row.addView(tv)
        row.addView(bar)
        return row
    }

    // ─── 裁剪 / 校正 ───

    private fun buildCropSection(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // 比例选择：写入 CropMath.Aspect 名 + 自动按源图比例修正（导出时按源图尺寸算）
        val aspects = CropMath.Aspect.entries
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        aspects.forEach { a ->
            row.addView(chip(a.label, settings.exportCropAspect == a.name) {
                settings.exportCropAspect = if (settings.exportCropAspect == a.name) "" else a.name
                rebuild()
            })
        }
        col.addView(hScroll(row))
        col.addView(seekRow("直线校正（度）", ((settings.exportStraighten + 45) ).coerceIn(0, 90), 0..90) {
            settings.exportStraighten = it - 45
        })
        col.addView(TextView(ctx).apply {
            text = "裁剪比例与校正在导出时按源图尺寸换算；90° 整倍数且 16 像素对齐时走 JPEG 无损裁剪（原分辨率原量化表），否则重新编码（长边 2048）。"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setTextColor(ctx.getColor(R.color.text_tertiary))
            setPadding(0, dp(4), 0, 0)
        })
        return col
    }

    // ─── NP3 ───

    private fun buildNp3Section(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val current = settings.exportNp3Name
        col.addView(TextView(ctx).apply {
            text = if (current.isNullOrBlank()) "未导入（只支持用户自有 .NP3）" else "已选：$current"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
            setTextColor(ctx.getColor(R.color.text_secondary))
        })
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(chip("导入 NP3", false) { onPickNp3?.invoke() })
        if (!current.isNullOrBlank()) {
            row.addView(chip("清除", false) {
                settings.exportNp3Name = null
                settings.exportNp3Curve = null
                rebuild()
            })
        }
        col.addView(row)
        col.addView(seekRow("曲线强度", settings.exportNp3Strength, 0..100) {
            settings.exportNp3Strength = it
        })
        return col
    }

    // ─── LUT 库 ───

    private fun buildLutSection(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val currentId = settings.exportLutId
        val entries = store.list()
        if (entries.isEmpty()) {
            col.addView(TextView(ctx).apply {
                text = "库里还没有 LUT。用分享页的「导入 LUT / 导入文件夹」添加。"
                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
                setTextColor(ctx.getColor(R.color.text_tertiary))
            })
        } else {
            LutLibrary.byCategory(entries).forEach { (category, list) ->
                col.addView(TextView(ctx).apply {
                    text = category
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx())
                    setTextColor(ctx.getColor(R.color.text_secondary))
                    setPadding(0, dp(6), 0, dp(2))
                })
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                list.forEach { e ->
                    row.addView(chip(e.name, currentId == e.id) {
                        settings.exportLutId = if (settings.exportLutId == e.id) "" else e.id
                        rebuild()
                    })
                }
                col.addView(hScroll(row))
            }
            col.addView(chip("清除选择", currentId.isNullOrBlank()) {
                settings.exportLutId = ""
                rebuild()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(WrapContent, WrapContent).apply { topMargin = dp(6) }
            })
        }
        col.addView(seekRow("强度（0 = 旁路）", settings.exportLutStrength, 0..100) {
            settings.exportLutStrength = it
        })
        return col
    }

    companion object {
        private const val MatchParent = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WrapContent = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
