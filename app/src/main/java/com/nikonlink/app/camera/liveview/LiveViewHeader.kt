package com.nikonlink.app.camera.liveview

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 尼康监看帧头（厂商头 + JPEG）的只读解析。
 *
 * 字段布局按 versioned LiveViewObject 结构逐字段核对：
 * - 0/2 major/minor；8/12 头长度、JPEG 长度（帧头内容从 8 开始）
 * - 16/18 wholeSize（ChangeAfArea 的坐标域）
 * - **20/22 displayWidth/Height、24/26 displayCenterX/Y**（不是 x/y/w/h！）
 * - 28/30 JPEG 宽高；41 focusDrive、42 focusState
 * - 43 AF 模式；44 AF 区域个数；45 选中索引；46 跟踪状态
 * - 48 起每个 AF 区域 4×u16 = (width, height, centerX, centerY)
 * - v1 头 512 字节、42 槽、旋转字节在 403；v2 头 1024 字节、96 槽、旋转在 839
 *
 * **AF 坐标为什么要减 display 区域**：AF 区域记录在 whole 像素域，但监看 JPEG
 * 只呈现 display 区域（可能比 whole 小并带偏移）。回显换算应为
 * `(centerX - displayLeft) / displayWidth`，直接除以 whole 会在有裁切时系统性偏移。
 *
 * 解析失败返回 null，调用方回退旧行为（whole/帧比例 + 只画点击位置）。
 */
object LiveViewHeader {

    enum class AfRole {
        PRIMARY_CONTROL,
        SECONDARY_CONTROL,
        SUBJECT_DETECTION,
        TRACKING,
        UNKNOWN
    }

    data class AfArea(
        val width: Int,
        val height: Int,
        val centerX: Int,
        val centerY: Int,
        val role: AfRole = AfRole.UNKNOWN,
        val index: Int = 0
    ) {
        val isPlausible: Boolean get() = width > 0 && height > 0

        /** 记录必须完整落在 whole 像素域内；越界槽位多半是未使用槽的残留数据。 */
        fun fitsWhole(wholeWidth: Int, wholeHeight: Int): Boolean {
            if (!isPlausible || wholeWidth <= 0 || wholeHeight <= 0) return false
            val left = centerX - width / 2
            val top = centerY - height / 2
            val right = centerX + width / 2
            val bottom = centerY + height / 2
            return left >= 0 && top >= 0 && right <= wholeWidth && bottom <= wholeHeight
        }
    }

    /**
     * 相对**监看 JPEG 显示内容**的归一化矩形（0..1）。
     * 绘制侧直接乘 ImageView 里的图像矩形，不再关心 whole/display 的像素差。
     */
    data class NormalizedRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    data class Info(
        val majorVersion: Int,
        val minorVersion: Int,
        val headerBytes: Int,
        val jpegWidth: Int,
        val jpegHeight: Int,
        val wholeWidth: Int,
        val wholeHeight: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val displayCenterX: Int,
        val displayCenterY: Int,
        val rotation: Int,
        val focusAbilityState: Int,
        val focusDrive: Int,
        val focusState: Int,
        val afMode: Int,
        val afAreaCount: Int,
        val selectedAfIndex: Int,
        val trackingState: Int,
        val afAreas: List<AfArea>
    ) {
        val displayLeft: Int get() = displayCenterX - displayWidth / 2
        val displayTop: Int get() = displayCenterY - displayHeight / 2

        /** JPEG 区域在 whole 中居中放置；display 缺失时的回退域（基准实现同款）。 */
        private val hasUsableImageArea: Boolean
            get() = jpegWidth in 1..wholeWidth && jpegHeight in 1..wholeHeight
        private val imageLeft: Int get() = (wholeWidth - jpegWidth) / 2
        private val imageTop: Int get() = (wholeHeight - jpegHeight) / 2

        /** display 区域是否可用；不可用时所有换算退回 JPEG 居中域 */
        val hasUsableDisplayArea: Boolean
            get() = displayWidth > 0 && displayHeight > 0 &&
                displayLeft >= 0 && displayTop >= 0 &&
                displayLeft + displayWidth <= wholeWidth &&
                displayTop + displayHeight <= wholeHeight

        /**
         * 相机回显的 AF 区域 → 归一化显示矩形。
         *
         * 优先级为：tracking > subject > primary control >
         * secondary control > 未知。单点 AF 只有一个区域，走 primary 分支。
         */
        fun normalizedRect(area: AfArea): NormalizedRect? {
            if (!area.fitsWhole(wholeWidth, wholeHeight)) return null
            val domainW: Int
            val domainH: Int
            val originX: Int
            val originY: Int
            if (hasUsableDisplayArea) {
                domainW = displayWidth
                domainH = displayHeight
                originX = displayLeft
                originY = displayTop
            } else if (hasUsableImageArea) {
                domainW = jpegWidth
                domainH = jpegHeight
                originX = imageLeft
                originY = imageTop
            } else if (wholeWidth > 0 && wholeHeight > 0) {
                domainW = wholeWidth
                domainH = wholeHeight
                originX = 0
                originY = 0
            } else {
                return null
            }
            fun norm(value: Int, origin: Int, size: Int): Float =
                ((value - origin).toFloat() / size).coerceIn(0f, 1f)

            val left = norm(area.centerX - area.width / 2, originX, domainW)
            val top = norm(area.centerY - area.height / 2, originY, domainH)
            val right = norm(area.centerX + area.width / 2, originX, domainW)
            val bottom = norm(area.centerY + area.height / 2, originY, domainH)
            if (right <= left || bottom <= top) return null
            return NormalizedRect(left, top, right, bottom)
        }

        /**
         * 当前应回显的 AF 区域。
         *
         * 与基准实现一致：跟踪框 > 主体检测框 > 控制框；主体检测有多个时优先选中项，
         * 控制框优先 selected 索引对应的 primary，避免把机身边缘的次要框画成对焦点。
         */
        fun activeAfArea(): AfArea? {
            val plausible = afAreas.filter { it.fitsWhole(wholeWidth, wholeHeight) }
            if (plausible.isEmpty()) return null
            return plausible.firstOrNull { it.role == AfRole.TRACKING }
                ?: plausible.firstOrNull {
                    it.role == AfRole.SUBJECT_DETECTION && it.index == selectedAfIndex
                }
                ?: plausible.firstOrNull { it.role == AfRole.SUBJECT_DETECTION }
                ?: plausible.firstOrNull { it.role == AfRole.PRIMARY_CONTROL }
                ?: plausible.firstOrNull { it.role == AfRole.SECONDARY_CONTROL }
                ?: plausible.first()
        }

        /** whole 坐标 → 相对监看图像的归一化坐标；用于把下发点与回显点对齐比较。 */
        fun normalizedCoord(x: Int, y: Int): Pair<Float, Float>? {
            if (hasUsableDisplayArea) {
                val left = displayLeft.coerceIn(0, (wholeWidth - displayWidth).coerceAtLeast(0))
                val top = displayTop.coerceIn(0, (wholeHeight - displayHeight).coerceAtLeast(0))
                return ((x - left).toFloat() / displayWidth).coerceIn(0f, 1f) to
                    ((y - top).toFloat() / displayHeight).coerceIn(0f, 1f)
            }
            if (hasUsableImageArea) {
                return ((x - imageLeft).toFloat() / jpegWidth).coerceIn(0f, 1f) to
                    ((y - imageTop).toFloat() / jpegHeight).coerceIn(0f, 1f)
            }
            if (wholeWidth > 0 && wholeHeight > 0) {
                return (x.toFloat() / wholeWidth).coerceIn(0f, 1f) to
                    (y.toFloat() / wholeHeight).coerceIn(0f, 1f)
            }
            return null
        }

        /**
         * 点击位置（相对监看 JPEG 内容，0..1）→ ChangeAfArea 的 whole 坐标。
         * 与回显换算严格互逆：displayLeft + nx * displayWidth。
         *
         * display 原点按基准实现夹到 `[0, whole-display]`：displayCenter 报得比
         * 半个 display 还靠边时，相机实际会把画面贴边显示，而不是出现负原点。
         * display 缺失时按基准实现回退到「JPEG 居中放在 whole 中」的域。
         */
        fun afCoordFromNormalized(nx: Float, ny: Float): Pair<Int, Int>? {
            val x: Float
            val y: Float
            val maxX: Int
            val maxY: Int
            if (hasUsableDisplayArea) {
                val left = displayLeft.coerceIn(0, (wholeWidth - displayWidth).coerceAtLeast(0))
                val top = displayTop.coerceIn(0, (wholeHeight - displayHeight).coerceAtLeast(0))
                x = left + nx.coerceIn(0f, 1f) * displayWidth
                y = top + ny.coerceIn(0f, 1f) * displayHeight
                maxX = wholeWidth
                maxY = wholeHeight
            } else if (hasUsableImageArea) {
                // display 缺失时相机把 JPEG 居中放在 whole 中，坐标也要落在这个居中域
                x = imageLeft + nx.coerceIn(0f, 1f) * jpegWidth
                y = imageTop + ny.coerceIn(0f, 1f) * jpegHeight
                maxX = wholeWidth
                maxY = wholeHeight
            } else if (wholeWidth > 0 && wholeHeight > 0) {
                x = nx.coerceIn(0f, 1f) * wholeWidth
                y = ny.coerceIn(0f, 1f) * wholeHeight
                maxX = wholeWidth
                maxY = wholeHeight
            } else {
                return null
            }
            return x.coerceIn(0f, (maxX - 1).toFloat()).toInt() to
                y.coerceIn(0f, (maxY - 1).toFloat()).toInt()
        }
    }

    private const val AF_AREA_OFFSET = 48
    private const val MAX_AREAS_V2 = 64
    private const val MAX_AREAS_V1 = 42
    private const val ROTATION_OFFSET_V1 = 403
    private const val ROTATION_OFFSET_V2 = 839

    fun parse(
        data: ByteArray,
        actualJpegWidth: Int = 0,
        actualJpegHeight: Int = 0,
    ): Info? {
        if (data.size < AF_AREA_OFFSET + 8) return null
        return parseVersioned(data) ?: parseRawDisplayHeader(data, actualJpegWidth, actualJpegHeight)
    }

    /** 版本化帧头（前 8 字节含 major=1/2、minor，offset 16 起为 whole/display/jpeg 几何与 AF 槽）。 */
    private fun parseVersioned(data: ByteArray): Info? {
        return runCatching {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            val major = u16(buf, 0)
            val minor = u16(buf, 2)
            if (major !in 1..2) return null

            val wholeWidth = u16(buf, 16)
            val wholeHeight = u16(buf, 18)
            val displayWidth = u16(buf, 20)
            val displayHeight = u16(buf, 22)
            val displayCenterX = u16(buf, 24)
            val displayCenterY = u16(buf, 26)
            val jpegWidth = u16(buf, 28)
            val jpegHeight = u16(buf, 30)
            if (jpegWidth !in 1..20000 || jpegHeight !in 1..20000) return null
            if (wholeWidth !in 1..20000 || wholeHeight !in 1..20000) return null

            // 8/12 是「头长度 / JPEG 长度」。部分 mock/老固件不带长度前缀时按 major 取默认。
            val declaredHeaderBytes = u32(buf, 8)
            val headerBytes = when (declaredHeaderBytes) {
                512, 1024 -> declaredHeaderBytes
                else -> if (major == 1) 512 else 1024
            }
            val maxAreas = if (major == 2) MAX_AREAS_V2 else MAX_AREAS_V1
            val declaredCount = u8(buf, 44)
            // 基准实现只按声明 count 读取；旧版 v1 在 count 不可信时读满 42 槽，
            // 会把未使用槽的残留字节当成 AF 区域画到屏幕上，这里改为直接判无效。
            val count = if (declaredCount in 1..maxAreas) declaredCount else 0
            val headerEnd = 8 + headerBytes
            val required = AF_AREA_OFFSET + count * 8
            if (required > data.size || required > headerEnd) return null

            val afMode = u8(buf, 43)
            val selectedIndex = u8(buf, 45)
            val tracking = u8(buf, 46)
            val classificationReliable =
                count > 0 && selectedIndex in 0 until count &&
                    selectedIndex <= 34 && tracking in 0..2

            val areas = buildList {
                for (i in 0 until count) {
                    val off = AF_AREA_OFFSET + i * 8
                    val width = u16(buf, off)
                    val height = u16(buf, off + 2)
                    val centerX = u16(buf, off + 4)
                    val centerY = u16(buf, off + 6)
                    add(
                        AfArea(
                            width = width,
                            height = height,
                            centerX = centerX,
                            centerY = centerY,
                            role = classifyRole(
                                afMode = afMode,
                                index = i,
                                selectedIndex = selectedIndex,
                                trackingState = tracking,
                                reliable = classificationReliable
                            ),
                            index = i
                        )
                    )
                }
            }

            val rotationOffset = if (major == 1) ROTATION_OFFSET_V1 else ROTATION_OFFSET_V2
            val rotation = if (data.size > rotationOffset) u8(buf, rotationOffset) else 0

            Info(
                majorVersion = major,
                minorVersion = minor,
                headerBytes = headerBytes,
                jpegWidth = jpegWidth,
                jpegHeight = jpegHeight,
                wholeWidth = wholeWidth,
                wholeHeight = wholeHeight,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                displayCenterX = displayCenterX,
                displayCenterY = displayCenterY,
                rotation = rotation,
                focusAbilityState = u8(buf, 40),
                focusDrive = u8(buf, 41),
                focusState = u8(buf, 42),
                afMode = afMode,
                afAreaCount = count,
                selectedAfIndex = selectedIndex,
                trackingState = tracking,
                afAreas = areas
            )
        }.getOrNull()
    }

    /**
     * 兼容尼康原生 0x9203 GetLiveViewImage 无 8 字节版本前缀的显示信息头（384 / 512 / 1024 字节直连 JPEG）：
     * 尼康 Z5 II / Z6 / Z7 / Z8 / Z9 / Zf 等机身在 0x9203 数据相开头直接放 Big-Endian u16 尺寸表，
     * 通过实际 JPEG 宽高与宽高比交叉校验 B1 / B2 / B3 三种原生字段排布，防止触摸对焦退回 4000 标称半屏。
     */
    private fun parseRawDisplayHeader(
        data: ByteArray,
        actualJpegWidth: Int,
        actualJpegHeight: Int,
    ): Info? {
        // 无版本前缀的原始帧头必须依赖真实 JPEG 宽高交叉校验，防止在任意二进制载荷上误匹配
        if (actualJpegWidth <= 0 || actualJpegHeight <= 0) return null
        val jpegStart = LvFrame.findJpegStart(data)
        if (jpegStart !in 32..2048 || data.size < jpegStart + 4) return null
        val marker = data[jpegStart + 3].toInt() and 0xFF
        val validJpegMarker = (marker in 0xE0..0xEF) || marker == 0xDB ||
            (marker in 0xC0..0xC3) || marker == 0xC4 || marker == 0xDD || marker == 0xFE
        if (!validJpegMarker) return null

        return runCatching {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)

            fun tryCandidate(
                jpegOff: Int,
                wholeOff: Int,
                dispOff: Int,
                centerOff: Int,
                variantCode: Int,
            ): Info? {
                val maxNeeded = maxOf(jpegOff, wholeOff, dispOff, centerOff) + 4
                if (maxNeeded > jpegStart) return null
                val jw = u16(buf, jpegOff)
                val jh = u16(buf, jpegOff + 2)
                val ww = u16(buf, wholeOff)
                val wh = u16(buf, wholeOff + 2)
                val dw = u16(buf, dispOff)
                val dh = u16(buf, dispOff + 2)
                val dcx = u16(buf, centerOff)
                val dcy = u16(buf, centerOff + 2)

                if (jw !in 160..4096 || jh !in 120..4096) return null
                if (ww !in 1000..20000 || wh !in 600..20000) return null
                if (ww < jw || wh < jh) return null

                val directMatch = kotlin.math.abs(jw - actualJpegWidth) <= 8 &&
                    kotlin.math.abs(jh - actualJpegHeight) <= 8
                val swappedMatch = kotlin.math.abs(jw - actualJpegHeight) <= 8 &&
                    kotlin.math.abs(jh - actualJpegWidth) <= 8
                if (!directMatch && !swappedMatch) return null

                val jpegAspect = jw.toFloat() / jh.toFloat()
                val wholeAspect = ww.toFloat() / wh.toFloat()
                val ratioDiff = kotlin.math.abs(wholeAspect - jpegAspect) / maxOf(jpegAspect, 0.01f)
                val swappedRatioDiff = kotlin.math.abs(wholeAspect - (1f / jpegAspect)) / maxOf(1f / jpegAspect, 0.01f)
                if (ratioDiff > 0.18f && swappedRatioDiff > 0.18f) return null

                // 显示裁剪区必须落在全幅传感器范围内；无效显示区直接拒绝该候选，不悄悄用全幅替代
                val validDisp = dw in 1..ww && dh in 1..wh &&
                    dcx in (dw / 2)..(ww - dw / 2 + 1) &&
                    dcy in (dh / 2)..(wh - dh / 2 + 1)
                if (!validDisp) return null

                return Info(
                    majorVersion = 0,
                    minorVersion = variantCode,
                    headerBytes = jpegStart,
                    jpegWidth = jw,
                    jpegHeight = jh,
                    wholeWidth = ww,
                    wholeHeight = wh,
                    displayWidth = dw,
                    displayHeight = dh,
                    displayCenterX = dcx,
                    displayCenterY = dcy,
                    rotation = 0,
                    focusAbilityState = 0,
                    focusDrive = 0,
                    focusState = 0,
                    afMode = 0,
                    afAreaCount = 0,
                    selectedAfIndex = 0,
                    trackingState = 0,
                    afAreas = emptyList(),
                )
            }

            tryCandidate(jpegOff = 0, wholeOff = 4, dispOff = 8, centerOff = 12, variantCode = 1)
                ?: tryCandidate(jpegOff = 12, wholeOff = 0, dispOff = 4, centerOff = 8, variantCode = 2)
                ?: tryCandidate(jpegOff = 20, wholeOff = 8, dispOff = 12, centerOff = 16, variantCode = 3)
        }.getOrNull()
    }

    /**
     * 区域分类规则：0=OTHER / 1=SUBJECT / 2=AUTO_AREA；跟踪状态 0/1/2。
     * 字段不可信时全部标 UNKNOWN，由 [Info.activeAfArea] 退回「第一个有效区域」。
     */
    private fun classifyRole(
        afMode: Int,
        index: Int,
        selectedIndex: Int,
        trackingState: Int,
        reliable: Boolean
    ): AfRole {
        if (!reliable) return AfRole.UNKNOWN
        return when (afMode) {
            1 -> AfRole.SUBJECT_DETECTION
            2 -> if (index == selectedIndex && trackingState == 2) {
                AfRole.TRACKING
            } else {
                AfRole.SUBJECT_DETECTION
            }
            else -> if (index == selectedIndex) {
                AfRole.PRIMARY_CONTROL
            } else {
                AfRole.SECONDARY_CONTROL
            }
        }
    }

    private fun u16(buf: ByteBuffer, offset: Int): Int =
        buf.getShort(offset).toInt() and 0xFFFF

    private fun u32(buf: ByteBuffer, offset: Int): Int =
        buf.getInt(offset)

    private fun u8(buf: ByteBuffer, offset: Int): Int =
        buf.get(offset).toInt() and 0xFF
}
