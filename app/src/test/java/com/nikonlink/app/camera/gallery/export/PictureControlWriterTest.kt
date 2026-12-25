package com.nikonlink.app.camera.gallery.export

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FR-64b：Picture Control 写入编排（描述符解析 / 写前快照 / 写后校验 / 回滚）。
 *
 * 用假传输（记录每次调用）验证协议顺序与字节，不需要真机也不需要 Android。
 */
class PictureControlWriterTest {

    /** 记录调用的假传输，可按操作码配置返回。 */
    private class FakeOp(
        private val slotContent: ByteArray = ByteArray(4) { 'A'.code.toByte() },
        private val failWrite: Boolean = false,
        private val writeReturnsDifferent: Boolean = false
    ) : PictureControlWriter.Op {
        val calls = mutableListOf<Triple<Int, List<Int>, Int>>() // opcode, params, dataLen

        override suspend fun invoke(
            opcode: Int,
            params: IntArray,
            dataIn: ByteArray?
        ): Pair<Int, ByteArray?> {
            calls += Triple(opcode, params.toList(), dataIn?.size ?: 0)
            return when (opcode) {
                PictureControlSlot.OP_GET_DEVICE_PROP_DESC ->
                    0x2001 to descriptor(PictureControlSlot.PROP_SELECTION_CURRENT, 1, 3, listOf(1, 2, 3))
                PictureControlSlot.OP_READ_SLOT ->
                    0x2001 to slotContent
                PictureControlSlot.OP_WRITE_SLOT_CLASSIC_Z,
                PictureControlSlot.OP_WRITE_SLOT_LEGACY -> {
                    if (failWrite) 0x2005 to null
                    else 0x2001 to null
                }
                else -> 0x2001 to null
            }
        }

        fun opcodes() = calls.map { it.first }
    }

    @Test
    fun `描述符解析出可写 当前槽 与可选列表`() {
        val sel = PictureControlWriter.parseSelectionDescriptor(
            PictureControlSlot.PROP_SELECTION_CURRENT,
            descriptor(PictureControlSlot.PROP_SELECTION_CURRENT, 1, 3, listOf(1, 2, 3, 4))
        )
        assertTrue(sel.writable)
        assertEquals(3, sel.current)
        assertEquals(listOf(1, 2, 3, 4), sel.choices)
        assertTrue(sel.isUsable)
    }

    @Test
    fun `只读属性判不可用`() {
        val sel = PictureControlWriter.parseSelectionDescriptor(
            PictureControlSlot.PROP_SELECTION_CUSTOM,
            descriptor(PictureControlSlot.PROP_SELECTION_CUSTOM, 0, 1, listOf(1))
        )
        assertFalse(sel.writable)
        assertFalse(sel.isUsable)
    }

    @Test
    fun `脏描述符一律拒绝 不猜`() {
        val prop = PictureControlSlot.PROP_SELECTION_CURRENT
        // 属性码不匹配
        runCatching {
            PictureControlWriter.parseSelectionDescriptor(prop, descriptor(0xD237, 1, 1, listOf(1)))
        }.let { assertTrue("属性码不符必须拒绝", it.isFailure) }
        // 截断
        runCatching { PictureControlWriter.parseSelectionDescriptor(prop, ByteArray(6)) }
            .let { assertTrue("截断必须拒绝", it.isFailure) }
        // 枚举个数与剩余长度不符：声明 3 项但只给 2 项
        val bad = java.nio.ByteBuffer.allocate(12 + 2 * 2)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                putShort(prop.toShort()); putShort(4); put(1); putShort(0)
                putShort(1); put(2); putShort(3)          // count 声明 3
                putShort(1); putShort(2)                  // 实际只给 2 项
            }.array()
        runCatching { PictureControlWriter.parseSelectionDescriptor(prop, bad) }
            .let { assertTrue("枚举长度不符必须拒绝", it.isFailure) }
    }

    @Test
    fun `重复槽位视为脏数据`() {
        val prop = PictureControlSlot.PROP_SELECTION_CURRENT
        runCatching {
            PictureControlWriter.parseSelectionDescriptor(prop, descriptor(prop, 1, 1, listOf(1, 1, 2)))
        }.let { assertTrue("重复项必须拒绝", it.isFailure) }
    }

    @Test
    fun `写入顺序是 读快照 写内容 提交 登记 再读校验`() = runBlocking {
        val fake = FakeOp()
        val sel = PictureControlWriter.probe(PictureControlSlot.PROP_SELECTION_CURRENT, fake)
        PictureControlWriter.writeSlot(
            sel, PictureControlSlot.Family.CLASSIC_Z, 2,
            payload = ByteArray(4) { 'A'.code.toByte() },
            writeDefault = false, op = fake
        )
        assertEquals(
            listOf(
                PictureControlSlot.OP_GET_DEVICE_PROP_DESC,
                PictureControlSlot.OP_READ_SLOT,
                PictureControlSlot.OP_WRITE_SLOT_CLASSIC_Z,
                PictureControlSlot.OP_COMMIT_SLOT,
                PictureControlSlot.OP_SLOT_INDEX,
                PictureControlSlot.OP_READ_SLOT
            ),
            fake.opcodes()
        )
    }

    @Test
    fun `写入参数按格式族追加字节`() = runBlocking {
        val fake = FakeOp()
        val sel = PictureControlWriter.probe(PictureControlSlot.PROP_SELECTION_CURRENT, fake)
        PictureControlWriter.writeSlot(
            sel, PictureControlSlot.Family.CLASSIC_Z, 2,
            ByteArray(4) { 'A'.code.toByte() }, writeDefault = false, op = fake
        )
        val writeCall = fake.calls.first { it.first == PictureControlSlot.OP_WRITE_SLOT_CLASSIC_Z }
        assertEquals(listOf(2, 0), writeCall.second) // [slot, isDefault=0]
        assertEquals(4, writeCall.third)             // 内容原样送出
    }

    @Test
    fun `只读属性拒绝写入`() = runBlocking {
        val fake = FakeOp()
        val readOnly = PictureControlWriter.Selection(writable = false, current = 1, choices = listOf(1))
        val err = runCatching {
            PictureControlWriter.writeSlot(
                readOnly, PictureControlSlot.Family.CLASSIC_Z, 1, ByteArray(2), false, fake
            )
        }.exceptionOrNull()
        assertTrue(err is PictureControlWriter.FailureException)
        assertEquals(
            PictureControlWriter.Failure.NOT_WRITABLE,
            (err as PictureControlWriter.FailureException).reason
        )
        // 一次传输都不该发
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun `槽号越界拒绝`() = runBlocking {
        val fake = FakeOp()
        val sel = PictureControlWriter.Selection(true, 1, listOf(1, 2))
        runCatching {
            PictureControlWriter.writeSlot(
                sel, PictureControlSlot.Family.CLASSIC_Z, 7, ByteArray(2), false, fake
            )
        }.let {
            assertEquals(
                PictureControlWriter.Failure.SLOT_INVALID,
                (it.exceptionOrNull() as PictureControlWriter.FailureException).reason
            )
        }
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun `内容不一致判校验失败并回滚`() = runBlocking {
        // 读快照给 A，写后回读仍给 A，但这次写入的内容是 B → 不一致
        val fake = FakeOp(slotContent = ByteArray(2) { 'A'.code.toByte() })
        val sel = PictureControlWriter.Selection(true, 1, listOf(1))
        val err = runCatching {
            PictureControlWriter.writeSlot(
                sel, PictureControlSlot.Family.CLASSIC_Z, 1,
                ByteArray(2) { 'B'.code.toByte() }, false, fake
            )
        }.exceptionOrNull()
        assertEquals(
            PictureControlWriter.Failure.VERIFY_MISMATCH,
            (err as PictureControlWriter.FailureException).reason
        )
        // 回滚动作发生：写入操作码至少出现两次（原始写 + 回滚写）
        assertTrue(fake.opcodes().count { it == PictureControlSlot.OP_WRITE_SLOT_CLASSIC_Z } >= 2)
    }

    @Test
    fun `传输失败不谎报成功`() = runBlocking {
        val fake = FakeOp(failWrite = true)
        val sel = PictureControlWriter.Selection(true, 1, listOf(1))
        val err = runCatching {
            PictureControlWriter.writeSlot(
                sel, PictureControlSlot.Family.CLASSIC_Z, 1, ByteArray(2), false, fake
            )
        }.exceptionOrNull()
        assertEquals(
            PictureControlWriter.Failure.TRANSPORT,
            (err as PictureControlWriter.FailureException).reason
        )
    }

    @Test
    fun `激活槽位写两字节小端`() = runBlocking {
        val fake = FakeOp()
        val sel = PictureControlWriter.Selection(true, 1, listOf(1, 2))
        PictureControlWriter.activate(sel, 2, fake)
        val call = fake.calls.single()
        assertEquals(PictureControlSlot.OP_SET_DEVICE_PROP, call.first)
        assertEquals(listOf(PictureControlSlot.PROP_SELECTION_CURRENT), call.second)
        assertEquals(2, call.third)
    }

    @Test
    fun `回滚空快照是空操作`() = runBlocking {
        val fake = FakeOp()
        PictureControlWriter.restore(1, PictureControlSlot.Family.CLASSIC_Z, ByteArray(0), fake)
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun `读槽位失败返回空数组不抛`() = runBlocking {
        val failing = PictureControlWriter.Op { _, _, _ -> 0x2005 to null }
        val out = PictureControlWriter.readSlotContent(1, PictureControlSlot.Family.LEGACY_V2, failing)
        assertArrayEquals(ByteArray(0), out)
    }
}

/**
 * 构造 Picture Control 选择属性描述符（小端）。
 * 布局与样本 `XR.x(int, byte[])` 一致：
 * `prop(u16) type(u16=4) access(u8) skip(u16) current(u16) form(u8) [count(u16) items...]`
 */
private fun descriptor(
    prop: Int,
    access: Int,
    current: Int,
    choices: List<Int>
): ByteArray {
    // prop(2) + type(2) + access(1) + skip(2) + current(2) + form(1) + count(2) + items(2n)
    val buf = java.nio.ByteBuffer.allocate(12 + choices.size * 2)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
    buf.putShort(prop.toShort())
    buf.putShort(4)             // 类型 = UINT16 枚举
    buf.put(access.toByte())
    buf.putShort(0)             // 跳过
    buf.putShort(current.toShort())
    buf.put(2)                  // 形式 = 有枚举
    buf.putShort(choices.size.toShort())
    choices.forEach { buf.putShort(it.toShort()) }
    return buf.array()
}
