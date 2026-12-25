package com.nikonlink.app.camera.gallery.export

import com.nikonlink.app.device.ptp.PtpDataResult
import com.nikonlink.app.device.ptp.PtpSessionManager

/**
 * FR-64b：把 [PictureControlWriter] 接到真实链路上。
 *
 * **不碰冻结区**：只用 `PtpSessionManager` 已有的三个公开方法
 * （`sendCommand` / `sendCommandWithData` / `sendCommandWithDataOut`），
 * 属于 PRD §1.2 的「在已建立会话上新增一次操作码调用」，不是"修改链路"。
 *
 * 三条护栏（与 PRD FR-64b 一致）：
 * 1. 闸门 `ConnFlags.NP3_WRITE` 默认关，且只在 debug/Lab 出现（调用方判断）；
 * 2. 每次写入前后各读一次槽位内容做校验（`PictureControlWriter` 内建）；
 * 3. 写失败回滚到写前快照，回滚也失败则明确告知"需手动恢复"。
 */
class PtpPictureControlChannel(private val session: PtpSessionManager) {

    /** 适配成 [PictureControlWriter.Op]。 */
    fun asOp(): PictureControlWriter.Op = PictureControlWriter.Op { opcode, params, dataIn ->
        if (dataIn == null) {
            // 无数据阶段：读描述/读属性/提交/登记
            val response = session.sendCommand(opcode, params.toList())
            val payload = if (isDataCarrying(opcode)) readData(opcode, params) else null
            response.responseCode to payload
        } else {
            // 有数据阶段：写槽位内容 / 写属性值
            val response = session.sendCommandWithDataOut(opcode, params.toList(), dataIn)
            response.responseCode to (null as ByteArray?)
        }
    }

    /** 哪些操作码的数据从「数据阶段」取（其余靠响应码）。 */
    private fun isDataCarrying(opcode: Int): Boolean = when (opcode) {
        PictureControlSlot.OP_GET_DEVICE_PROP_DESC,
        PictureControlSlot.OP_GET_DEVICE_PROP_VALUE,
        PictureControlSlot.OP_READ_SLOT -> true
        else -> false
    }

    private suspend fun readData(opcode: Int, params: IntArray): ByteArray? {
        val result = session.sendCommandWithData(opcode, params.toList())
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 只读探测（安全，可无条件调用）：返回 null 表示这台机身走不通这条路。
     *
     * 先试 `0xD200`（普遍可用），失败再试 `0xD237`（自定义槽专用），
     * 与样本 `E80.d` 的分支一致（CLASSIC_Z 且写自定义槽时用 0xD237）。
     */
    suspend fun probe(): Pair<PictureControlSlot.Family, PictureControlWriter.Selection>? {
        val op = asOp()
        for ((prop, family) in listOf(
            PictureControlSlot.PROP_SELECTION_CUSTOM to PictureControlSlot.Family.CLASSIC_Z,
            PictureControlSlot.PROP_SELECTION_CURRENT to PictureControlSlot.Family.LEGACY_V2
        )) {
            val sel = runCatching { PictureControlWriter.probe(prop, op) }.getOrNull()
            if (sel != null) return family to sel
        }
        return null
    }
}
