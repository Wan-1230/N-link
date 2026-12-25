package com.nikonlink.app.camera.gallery.export

/**
 * 尼康 Picture Control 槽位（PRD v4.1 FR-64b，协议细节复用本地逆向样本的实测结论）。
 *
 * **来源与本仓库的关系**：本条的目的地是「把 .NP3 写进相机内置优化校准槽位」。
 * 本地逆向样本（ZTransfer 2.19）已把这条路走通并留下可核对的操作码/参数字节，
 * 本类只把那部分**协议事实**落成 N-Link 的类型系统；不复制它的 UI、不引入它的商业代码。
 *
 * 三个格式族（样本 `J80` 枚举）决定同一操作码的参数形状不同：
 * - `CLASSIC_Z`（Z 系新固件）：操作码 `0x90CD`，参数在机位编码后**末尾多一个字节**
 *   （样本 `J80.a(z, int...)`：`[slot, …, c?1:0]`）；
 * - `LEGACY_V2`（旧机身）：操作码 `0x940E`，参数原样。
 *
 * 本类纯 JVM，可单测；真正的收发在 `PtpSessionManager` 的既有 `sendCommand` 上（不改冻结区）。
 */
object PictureControlSlot {

    /** 默认写入槽位范围 C1–C9（样本 `G80.a` = `MN(1, 9, 1)`，异常文案 "Only C1–C9 are custom slots"）。 */
    val SLOT_RANGE = 1..9

    /** 格式族。枚举值顺序与样本一致（`CLASSIC_Z` / `LEGACY_V2`）。 */
    enum class Family(val label: String) {
        CLASSIC_Z("CLASSIC_Z"),
        LEGACY_V2("LEGACY_V2");

        companion object {
            fun of(raw: String?): Family = entries.firstOrNull { it.label == raw } ?: CLASSIC_Z
        }
    }

    /** 读当前选择的操作码（样本 `E80.o`：`0x1014 GetDevicePropDesc` 的入参就是该属性码）。 */
    const val PROP_SELECTION_CURRENT = 53760 // 0xD200
    /** 读「当前/默认」双槽快照的属性码（样本 `E80.d`：CLASSIC_Z 且为自定义槽时用 53815）。 */
    const val PROP_SELECTION_CUSTOM = 53815 // 0xD237

    /** 选择（激活）某个槽位的操作码（样本 `E80.n` 用 `0x1016 SetDevicePropValue`）。 */
    const val OP_SET_DEVICE_PROP = 4118 // 0x1016
    /** 读属性描述（枚举域，样本 `E80.o`）。 */
    const val OP_GET_DEVICE_PROP_DESC = 4116 // 0x1014
    /** 读属性值（样本 `E80.l`）。 */
    const val OP_GET_DEVICE_PROP_VALUE = 4117 // 0x1015

    /** 写入槽位内容（CLASSIC_Z）：样本 `E80.p` 的 `i4`。 */
    const val OP_WRITE_SLOT_CLASSIC_Z = 37069 // 0x90CD
    /** 写入槽位内容（LEGACY_V2）：样本 `E80.p` 的 `i4` 另一支。 */
    const val OP_WRITE_SLOT_LEGACY = 37902 // 0x940E
    /** 读槽位内容（样本 `E80.i` 用 `37068`）。 */
    const val OP_READ_SLOT = 37068 // 0x90CC
    /** 让相机把当前/默认槽登记生效（样本 `E80.g`/`b` 用 `37070`，删除槽用 `E80.b` 的 `37070`）。 */
    const val OP_COMMIT_SLOT = 37070 // 0x90CE
    /** 查询/切换「哪一个是当前」的第二个操作（样本 `E80.g`、`E80.p` 的 `37071`）。 */
    const val OP_SLOT_INDEX = 37071 // 0x90CF

    /**
     * 该格式族写槽位时用的操作码。
     * 样本 `E80.p`：`int i4 = j81 == h ? 37069 : 37902;`
     */
    fun writeOpcode(family: Family): Int = when (family) {
        Family.CLASSIC_Z -> OP_WRITE_SLOT_CLASSIC_Z
        Family.LEGACY_V2 -> OP_WRITE_SLOT_LEGACY
    }

    /**
     * 写槽位时的参数拼装（**这是本轮最关键的复用点**）。
     *
     * 样本 `J80.a(boolean z, int... iArr)` 的确切行为：
     * ```java
     * if (this != CLASSIC_Z) return iArr;              // LEGACY_V2 原样
     * int[] iArr2 = { z ? 1 : 0 };
     * int[] out = Arrays.copyOf(iArr, iArr.length + 1);
     * System.arraycopy(iArr2, 0, out, iArr.length, 1);  // 追加在**末尾**
     * return out;
     * ```
     * 也就是说 CLASSIC_Z 的参数是 `[slot, …, isDefault?1:0]`，`z` 的语义是「写当前槽还是写默认槽」。
     *
     * 样本里对应调用是 `j81.a(this.c, i3, 0)` → `[slot, 0, isDefault]`，
     * `this.c` 就是那个 boolean（对应「当前 / 默认」两个槽之一）。
     *
     * @param base 基础参数（LEGACY_V2 原样返回）
     * @param writeDefault 写默认槽（true）还是当前槽（false）
     */
    fun writeParams(family: Family, base: IntArray, writeDefault: Boolean): IntArray {
        if (family != Family.CLASSIC_Z) return base.copyOf()
        val out = IntArray(base.size + 1)
        System.arraycopy(base, 0, out, 0, base.size)
        out[base.size] = if (writeDefault) 1 else 0
        return out
    }

    /** 槽位号是否在允许范围（C1–C9）。 */
    fun isValidSlot(slot: Int): Boolean = slot in SLOT_RANGE

    /**
     * 槽位名（与样本的 UI 命名同构：`C1`…`C9`）。
     * 样本异常文案 `"Camera does not expose selectable C" + (slot-200)` 说明其内部还用过
     * 偏移 200 的显示编码，这里只产出稳定可读的名字，不参与协议。
     */
    fun slotName(slot: Int): String = "C$slot"
}
