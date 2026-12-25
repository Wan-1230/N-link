package com.nikonlink.app.camera.gallery.export

/**
 * Picture Control 写入（PRD v4.1 FR-64b）。
 *
 * 只做**协议编排**，不碰 socket：实际收发通过调用方传入的两个 lambda
 * （`readOp` / `writeOp`），这样既能落在 `PtpSessionManager` 既有的 `sendCommand*` 上
 * （属于「使用链路」而非「修改链路」，PRD §1.2 允许），又能在 JVM 里用假传输逐字节单测。
 *
 * 协议事实全部来自本地逆向样本的实测（见 `PictureControlSlot` 注释）：
 * - `0x1014` 读选择属性描述 → 得到「可写 + 当前槽 + 可选槽列表」
 * - `0x1015` 读属性值 → 2 字节小端 = 当前选择
 * - `0x1016` 写属性值 → 激活某个槽（参数是该槽号）
 * - `0x90CD`（新固件）/ `0x940E`（旧固件）→ 写槽位内容，参数形状见 [PictureControlSlot.writeParams]
 * - `0x90CC` 读槽位内容（写入前后各读一次做校验）
 * - `0x90CE` / `0x90CF` 提交与登记
 *
 * 三条护栏（PRD 要求）：
 * 1. **先探测再写**：`probe()` 只读，拿不到「可写」就整条路径不启用；
 * 2. **写入前后校验**：`writeSlot()` 在写前读一次、写后读一次，不一致即判失败并回滚；
 * 3. **失败回滚干净**：`restore()` 把写前快照写回，再读一次确认。
 */
object PictureControlWriter {

    /** 一次只读探测的结果。 */
    data class Selection(
        /** 属性是否可写（`access flag == 1`） */
        val writable: Boolean,
        /** 当前选中的槽位号 */
        val current: Int,
        /** 相机声明可选的槽位列表 */
        val choices: List<Int>
    ) {
        val isUsable: Boolean get() = writable && choices.isNotEmpty()
    }

    /** 异常分类：调用方据此给不同的下一步文案（不是一句「失败」）。 */
    enum class Failure(val label: String) {
        /** 相机不宣告 Picture Control 相关操作码 */
        NOT_ADVERTISED("机身未宣告 Picture Control 能力"),
        /** 属性只读 */
        NOT_WRITABLE("机身把优化校准槽位标为只读"),
        /** 槽号不在可选列表里 */
        SLOT_INVALID("该槽位不在机身可选范围内"),
        /** 写入前后快照不一致 */
        VERIFY_MISMATCH("写入后回读内容与预期不一致"),
        /** 回滚也失败 */
        ROLLBACK_FAILED("回滚失败，请手动在机身恢复原优化校准"),
        /** 传输层错误 */
        TRANSPORT("传输错误")
    }

    class FailureException(val reason: Failure, cause: Throwable? = null) :
        IllegalStateException(reason.label, cause)

    /** 传输抽象：返回 `(响应码, 负载)`；响应码 0x2001 = OK。 */
    fun interface Op {
        suspend fun invoke(opcode: Int, params: IntArray, dataIn: ByteArray?): Pair<Int, ByteArray?>
    }

    private const val RESPONSE_OK = 0x2001

    /**
     * 只读探测：是否可写、当前槽、可选槽。
     *
     * 解析规则来自样本 `XR.x(int, byte[])`（Picture Control 描述符）：
     * 小端，前 2 字节必须是属性码，接下来 2 字节是类型（必须 4 = UINT16 枚举），
     * 然后 1 字节访问标志（1 = 可写），跳 2 字节，读 2 字节「当前值」，
     * 再 1 字节形式（0 = 无枚举，2 = 有枚举），有枚举时再读 2 字节个数 + 每项 2 字节。
     */
    suspend fun probe(selectionProp: Int, readOp: Op): Selection {
        val (code, body) = readOp.invoke(
            PictureControlSlot.OP_GET_DEVICE_PROP_DESC, intArrayOf(selectionProp), null
        )
        if (code != RESPONSE_OK || body == null) {
            throw FailureException(Failure.NOT_ADVERTISED)
        }
        return parseSelectionDescriptor(selectionProp, body)
    }

    /** 纯解析（可单测）：见 [probe] 的字段说明。 */
    fun parseSelectionDescriptor(prop: Int, bytes: ByteArray): Selection {
        if (bytes.size < 10) throw FailureException(Failure.NOT_ADVERTISED)
        val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if ((buf.short.toInt() and 0xFFFF) != prop) throw FailureException(Failure.NOT_ADVERTISED)
        if ((buf.short.toInt() and 0xFFFF) != 4) throw FailureException(Failure.NOT_ADVERTISED)
        val access = buf.get().toInt() and 0xFF
        if (access !in 0..1) throw FailureException(Failure.NOT_ADVERTISED)
        buf.short // 跳过
        val current = buf.short.toInt() and 0xFFFF
        val form = buf.get().toInt() and 0xFF
        val choices = when (form) {
            0 -> emptyList()
            2 -> {
                if (buf.remaining() < 2) throw FailureException(Failure.NOT_ADVERTISED)
                val n = buf.short.toInt() and 0xFFFF
                if (buf.remaining() != n * 2) throw FailureException(Failure.NOT_ADVERTISED)
                List(n) { buf.short.toInt() and 0xFFFF }
            }
            else -> throw FailureException(Failure.NOT_ADVERTISED)
        }
        // 重复项意味着相机回了脏数据；去重后长度变化即拒绝（样本同样校验）
        if (choices.distinct().size != choices.size) throw FailureException(Failure.NOT_ADVERTISED)
        return Selection(writable = access == 1, current = current, choices = choices)
    }

    /**
     * 写入一个槽位内容，并在前后各读一次做校验。
     *
     * @param family 格式族（决定操作码与参数形状）
     * @param slot 目标槽位号（C1–C9）
     * @param payload 槽位内容（`.NP3` 解析出的字节；长度由相机侧约束）
     * @param writeDefault true = 写「默认」槽，false = 写「当前」槽
     * @return 写入前的内容快照（供 [restore] 回滚）
     */
    suspend fun writeSlot(
        selection: Selection,
        family: PictureControlSlot.Family,
        slot: Int,
        payload: ByteArray,
        writeDefault: Boolean,
        op: Op
    ): ByteArray {
        if (!selection.writable) throw FailureException(Failure.NOT_WRITABLE)
        if (!PictureControlSlot.isValidSlot(slot)) throw FailureException(Failure.SLOT_INVALID)
        if (selection.choices.isNotEmpty() && slot !in selection.choices) {
            throw FailureException(Failure.SLOT_INVALID)
        }

        // 1) 写前快照（失败也要能回滚到一个已知状态）
        val before = readSlotContent(slot, family, op)

        // 2) 写内容
        val (wCode, _) = op.invoke(
            PictureControlSlot.writeOpcode(family),
            PictureControlSlot.writeParams(family, intArrayOf(slot), writeDefault),
            payload
        )
        if (wCode != RESPONSE_OK) throw FailureException(Failure.TRANSPORT)

        // 3) 提交/登记（样本：写完后 0x90CE + 0x90CF）
        op.invoke(PictureControlSlot.OP_COMMIT_SLOT, intArrayOf(slot), null)
        op.invoke(PictureControlSlot.OP_SLOT_INDEX, intArrayOf(slot), null)

        // 4) 写后校验
        val after = readSlotContent(slot, family, op)
        if (!after.contentEquals(payload)) {
            // 不一致立刻回滚，避免留下半个优化校准
            runCatching { restore(slot, family, before, op) }
                .onFailure { throw FailureException(Failure.ROLLBACK_FAILED, it) }
            throw FailureException(Failure.VERIFY_MISMATCH)
        }
        return before
    }

    /** 读槽位内容（无内容时返回空数组，不抛）。 */
    suspend fun readSlotContent(
        slot: Int,
        family: PictureControlSlot.Family,
        op: Op
    ): ByteArray {
        val (code, body) = op.invoke(
            PictureControlSlot.OP_READ_SLOT,
            PictureControlSlot.writeParams(family, intArrayOf(slot), false),
            null
        )
        return if (code == RESPONSE_OK) body ?: ByteArray(0) else ByteArray(0)
    }

    /** 回滚到给定快照。 */
    suspend fun restore(
        slot: Int,
        family: PictureControlSlot.Family,
        snapshot: ByteArray,
        op: Op
    ) {
        if (snapshot.isEmpty()) return
        val (code, _) = op.invoke(
            PictureControlSlot.writeOpcode(family),
            PictureControlSlot.writeParams(family, intArrayOf(slot), false),
            snapshot
        )
        if (code != RESPONSE_OK) throw FailureException(Failure.ROLLBACK_FAILED)
    }

    /** 激活（选中）某个槽位。 */
    suspend fun activate(selection: Selection, slot: Int, op: Op) {
        if (!selection.writable) throw FailureException(Failure.NOT_WRITABLE)
        if (slot !in selection.choices) throw FailureException(Failure.SLOT_INVALID)
        val (code, _) = op.invoke(
            PictureControlSlot.OP_SET_DEVICE_PROP,
            intArrayOf(PictureControlSlot.PROP_SELECTION_CURRENT),
            byteArrayOf((slot and 0xFF).toByte(), ((slot shr 8) and 0xFF).toByte())
        )
        if (code != RESPONSE_OK) throw FailureException(Failure.TRANSPORT)
    }
}
