package com.nikonlink.app.camera.gallery.export

import androidx.annotation.DrawableRes
import com.nikonlink.app.R

/** 只将 id 写入偏好和出片任务。资源编号会随 APK 版本变化。 */
data class BrandLogo(
    val id: String,
    val brand: String,
    val variant: String,
    @DrawableRes val drawable: Int
) {
    val label get() = "$brand · $variant"
    val white get() = id.endsWith("_white")
    val black get() = id.endsWith("_black")
}

object BrandLogos {
    const val AUTO = "auto"

    // 每组第一款为品牌主标。只有自动模式会依相框底色切换黑白款。
    val all = listOf(
        BrandLogo("nikon_yellow", "Nikon", "黄标", R.drawable.brand_nikon_yellow),
        BrandLogo("nikon_black", "Nikon", "黑色", R.drawable.brand_nikon_black),
        BrandLogo("nikon_white", "Nikon", "白色", R.drawable.brand_nikon_white),
        BrandLogo("canon_red", "Canon", "红色", R.drawable.brand_canon_red),
        BrandLogo("canon_black", "Canon", "黑色", R.drawable.brand_canon_black),
        BrandLogo("canon_white", "Canon", "白色", R.drawable.brand_canon_white),
        BrandLogo("canon_eos", "Canon", "EOS", R.drawable.brand_canon_eos),
        BrandLogo("canon", "Canon", "感动常在", R.drawable.brand_canon),
        BrandLogo("sony_black", "Sony", "黑色", R.drawable.brand_sony_black),
        BrandLogo("sony_white", "Sony", "白色", R.drawable.brand_sony_white),
        BrandLogo("fushi_black", "FUJIFILM", "黑色", R.drawable.brand_fushi_black),
        BrandLogo("fushi_white", "FUJIFILM", "白色", R.drawable.brand_fushi_white),
        BrandLogo("laika", "Leica", "红标", R.drawable.brand_laika),
        BrandLogo("laika_long", "Leica", "横版", R.drawable.brand_laika_long),
        BrandLogo("laika2", "Leica", "显微系统", R.drawable.brand_laika2),
        BrandLogo("hasu_black", "Hasselblad", "黑标", R.drawable.brand_hasu_black),
        BrandLogo("hasu_white", "Hasselblad", "白标", R.drawable.brand_hasu_white),
        BrandLogo("hasu_long_black", "Hasselblad", "黑色长标", R.drawable.brand_hasu_long_black),
        BrandLogo("hasu_long_white", "Hasselblad", "白色长标", R.drawable.brand_hasu_long_white),
        BrandLogo("dji_black", "DJI", "黑色", R.drawable.brand_dji_black),
        BrandLogo("dji_white", "DJI", "白色", R.drawable.brand_dji_white),
        BrandLogo("insta360_black", "Insta360", "黑色", R.drawable.brand_insta360_black),
        BrandLogo("insta360_white", "Insta360", "白色", R.drawable.brand_insta360_white),
        BrandLogo("lumix_black", "LUMIX", "黑色", R.drawable.brand_lumix_black),
        BrandLogo("lumix_white", "LUMIX", "白色", R.drawable.brand_lumix_white),
        BrandLogo("panasionic_black", "Panasonic", "黑色", R.drawable.brand_panasionic_black),
        BrandLogo("panasionic_white", "Panasonic", "白色", R.drawable.brand_panasionic_white),
        BrandLogo("aolinbasi", "OLYMPUS", "彩色", R.drawable.brand_aolinbasi),
        BrandLogo("aolinbasi_black", "OLYMPUS", "黑色", R.drawable.brand_aolinbasi_black),
        BrandLogo("aolinbasi_white", "OLYMPUS", "白色", R.drawable.brand_aolinbasi_white),
        BrandLogo("binde", "PENTAX", "红色", R.drawable.brand_binde),
        BrandLogo("binde_black", "PENTAX", "黑色", R.drawable.brand_binde_black),
        BrandLogo("binde_white", "PENTAX", "白色", R.drawable.brand_binde_white),
        BrandLogo("ricoh_red", "RICOH", "红色", R.drawable.brand_ricoh_red),
        BrandLogo("ricoh_black", "RICOH", "黑色", R.drawable.brand_ricoh_black),
        BrandLogo("ricoh_white", "RICOH", "白色", R.drawable.brand_ricoh_white),
        BrandLogo("zeiss", "ZEISS", "经典蓝", R.drawable.brand_zeiss),
        BrandLogo("caisi", "ZEISS", "深蓝", R.drawable.brand_caisi),
        BrandLogo("apple", "Apple", "银灰", R.drawable.brand_apple),
        BrandLogo("apple_black", "Apple", "黑色", R.drawable.brand_apple_black),
        BrandLogo("apple_white", "Apple", "白色", R.drawable.brand_apple_white),
        BrandLogo("huawei", "华为", "彩色", R.drawable.brand_huawei),
        BrandLogo("huawe_black", "华为", "黑色", R.drawable.brand_huawe_black),
        BrandLogo("huawei_white", "华为", "白色", R.drawable.brand_huawei_white),
        BrandLogo("xiaomi", "小米", "橙标", R.drawable.brand_xiaomi),
        BrandLogo("xiaomi_loing", "小米", "横版", R.drawable.brand_xiaomi_loing),
        BrandLogo("honor", "荣耀", "渐变", R.drawable.brand_honor),
        BrandLogo("honor_black", "荣耀", "黑色", R.drawable.brand_honor_black),
        BrandLogo("honor_white", "荣耀", "白色", R.drawable.brand_honor_white),
        BrandLogo("oppo_green", "OPPO", "绿色", R.drawable.brand_oppo_green),
        BrandLogo("oppo_black", "OPPO", "黑色", R.drawable.brand_oppo_black),
        BrandLogo("oppo_white", "OPPO", "白色", R.drawable.brand_oppo_white),
        BrandLogo("vivo_blue", "vivo", "蓝色", R.drawable.brand_vivo_blue),
        BrandLogo("vivo_black", "vivo", "黑色", R.drawable.brand_vivo_black),
        BrandLogo("vivo_white", "vivo", "白色", R.drawable.brand_vivo_white),
        BrandLogo("iqoo_black", "iQOO", "黑色", R.drawable.brand_iqoo_black),
        BrandLogo("iqoo_white", "iQOO", "白色", R.drawable.brand_iqoo_white),
        BrandLogo("yijia_red", "一加", "红色", R.drawable.brand_yijia_red),
        BrandLogo("yijia_black", "一加", "黑色", R.drawable.brand_yijia_black),
        BrandLogo("yijia_white", "一加", "白色", R.drawable.brand_yijia_white),
        BrandLogo("samsung_blue", "三星", "蓝色", R.drawable.brand_samsung_blue),
        BrandLogo("samsung_black", "三星", "黑色", R.drawable.brand_samsung_black),
        BrandLogo("samsung_white", "三星", "白色", R.drawable.brand_samsung_white),
        BrandLogo("meizu_blue", "魅族", "蓝色", R.drawable.brand_meizu_blue),
        BrandLogo("meizu_black", "魅族", "黑色", R.drawable.brand_meizu_black),
        BrandLogo("meizu_white", "魅族", "白色", R.drawable.brand_meizu_white)
    )
    val byBrand = all.groupBy { it.brand }
    private val byId = all.associateBy { it.id }

    fun validId(id: String): String = id.takeIf { it == AUTO || it in byId }.orEmpty()

    fun selected(id: String): BrandLogo? = byId[id]

    /** 在渲染每张照片时识别，不能将第一张的品牌套到整批。 */
    fun resolve(id: String, exif: ExportFrame.ExifSummary, dark: Boolean): BrandLogo? {
        if (id != AUTO) return selected(id)
        val brand = identify(exif.make) ?: identify(exif.camera) ?: return null
        val variants = byBrand[brand] ?: return null
        val primary = variants.first()
        return if (dark && primary.black) variants.firstOrNull { it.white } ?: primary else primary
    }

    private fun identify(raw: String?): String? {
        val name = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        val key = name.substringBefore(' ').substringBefore(',').substringBefore('-')
        return when (key) {
            "NIKON", "尼康" -> "Nikon"
            "CANON", "EOS", "佳能" -> "Canon"
            "SONY", "ILCE", "ILME", "索尼" -> "Sony"
            "FUJIFILM", "FUJI", "富士" -> "FUJIFILM"
            "LEICA", "徕卡" -> "Leica"
            "HASSELBLAD", "哈苏" -> "Hasselblad"
            "DJI", "大疆" -> "DJI"
            "INSTA360", "ARASHI" -> "Insta360"
            "LUMIX" -> "LUMIX"
            "PANASONIC", "松下" -> "Panasonic"
            "OLYMPUS", "奥林巴斯" -> "OLYMPUS"
            "PENTAX", "宾得" -> "PENTAX"
            "RICOH", "理光" -> "RICOH"
            "ZEISS", "蔡司" -> "ZEISS"
            "APPLE", "IPHONE", "IPAD" -> "Apple"
            "HUAWEI", "华为" -> "华为"
            "XIAOMI", "REDMI", "小米" -> "小米"
            "HONOR", "荣耀" -> "荣耀"
            "OPPO" -> "OPPO"
            "VIVO" -> "vivo"
            "IQOO" -> "iQOO"
            "ONEPLUS", "一加" -> "一加"
            "SAMSUNG", "三星" -> "三星"
            "MEIZU", "魅族" -> "魅族"
            else -> null
        }
    }
}
