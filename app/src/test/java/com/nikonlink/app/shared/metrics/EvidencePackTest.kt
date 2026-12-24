package com.nikonlink.app.shared.metrics

import com.nikonlink.app.camera.liveview.AfCalibration
import com.nikonlink.app.camera.liveview.AfConsistency
import com.nikonlink.app.camera.liveview.LvProfileTier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-79 证据包：缺数据必须显式暴露，不能留空被误读成"通过"。 */
class EvidencePackTest {

    @Test
    fun `五段全空时每段都写未采集`() {
        val text = EvidencePack.render(EvidencePack.Input())
        assertTrue(text.contains("## 1. AF 属性标定"))
        assertTrue(text.contains("**未采集**：本会话没有触摸对焦样本"))
        assertTrue(text.contains("## 3. 监看档位"))
        assertTrue(text.contains("**未采集**：没有回读到取值域"))
        assertTrue(text.contains("## 4. 新操作码宣告情况"))
        assertTrue(text.contains("**未采集**：没有拿到 `SupportedOperations`"))
        assertTrue(text.contains("**未采集**：本次没有 AP 监看或图传数据"))
        // 待补清单必须把每一项都列出来
        assertTrue(text.contains("未采集"))
        assertTrue(text.contains("AF 属性标定"))
        assertTrue(text.contains("AF 一致性矩阵"))
        assertTrue(text.contains("0xD1AC 档位域回读"))
        assertTrue(text.contains("新操作码宣告清单"))
        assertTrue(text.contains("AP 监看与图传观测"))
    }

    @Test
    fun `矩阵段即使无数据也要打出 54 格的未跑结论`() {
        val text = EvidencePack.render(EvidencePack.Input())
        assertTrue(text.contains("合计 54 格"))
        assertTrue(text.contains("未跑 54"))
        assertTrue(text.contains("不得声称"))
    }

    @Test
    fun `档位已回读时输出取值域与方向警示`() {
        val text = EvidencePack.render(
            EvidencePack.Input(
                lvProfile = LvProfileTier.Profile(current = 3, writable = true, values = listOf(1, 2, 3, 4))
            )
        )
        assertTrue(text.contains("| 当前档 | 3 |"))
        assertTrue(text.contains("| 可写 | 是 |"))
        assertTrue(text.contains("1, 2, 3, 4"))
        assertTrue(text.contains("| 有更小档 | 是 |"))
        // 方向必须写清楚：ORDER 假设反了要改 ORDER，不是改判定
        assertTrue(text.contains("若本机实测相反"))
    }

    @Test
    fun `档位只有一档时不谎称可降`() {
        val text = EvidencePack.render(
            EvidencePack.Input(lvProfile = LvProfileTier.Profile(current = 1, values = listOf(1)))
        )
        assertTrue(text.contains("| 有更小档 | 否 |"))
    }

    @Test
    fun `AP 分诊有结论时输出原因与建议`() {
        val text = EvidencePack.render(
            EvidencePack.Input(
                apVerdict = ApLvDiag.diagnose(ApLvDiag.Sample(msFrame = 200.0, kbFrame = 300.0)),
                decodeMs = 55.0
            )
        )
        assertTrue(text.contains("`BANDWIDTH`"))
        assertTrue(text.contains("0xD1AC"))
        assertTrue(text.contains("单帧解码：55.0ms"))
        assertFalse(text.contains("**未采集**：本次没有 AP 监看或图传数据"))
    }

    @Test
    fun `操作码清单已给时输出逐条状态`() {
        val text = EvidencePack.render(
            EvidencePack.Input(advertisedOpcodes = setOf(0x941C, 0x9431))
        )
        assertTrue(text.contains("0x941C"))
        assertTrue(text.contains("宣告"))
        // 未宣告的码必须点明不该发
        assertTrue(text.contains("未宣告则一定不该发"))
    }

    @Test
    fun `AF 标定有样本时并入报告并保留边界`() {
        val samples = (1..6).map { i ->
            AfCalibration.Sample(
                readings = mapOf(0x500A to byteArrayOf((i * 20).toByte())),
                tapX = i / 6f,
                echoX = i / 6f
            )
        }
        val verdicts = listOf(AfCalibration.evaluate(0x500A, "AF 区域 X", samples))
        val text = EvidencePack.render(EvidencePack.Input(afCalibration = verdicts))
        assertTrue(text.contains("| 0x500A |"))
        assertTrue(text.contains("能证明"))
        assertTrue(text.contains("不能证明"))
        assertFalse(text.contains("**未采集**：本会话没有触摸对焦样本"))
    }

    @Test
    fun `元信息缺失写未填而不是留空`() {
        val text = EvidencePack.render(EvidencePack.Input())
        assertTrue(text.contains("| 机型 | 未填 |"))
        assertTrue(text.contains("| 固件 | 未填 |"))
        assertTrue(text.contains("| 采集时间 | 未填 |"))
    }

    @Test
    fun `全采齐时待补清单说全采到`() {
        val all = AfConsistency.matrix()
        val ok = AfConsistency.evaluate(
            listOf(
                AfConsistency.Pair(
                    0.5f, 0.5f,
                    com.nikonlink.app.camera.liveview.LiveViewHeader.NormalizedRect(0.45f, 0.45f, 0.55f, 0.55f)
                )
            )
        )
        val text = EvidencePack.render(
            EvidencePack.Input(
                device = "Z8",
                firmware = "2.10",
                capturedAt = "2026-12-25 14:00",
                afCalibration = listOf(AfCalibration.evaluate(0x500A, "x", emptyList())),
                afMatrix = all.associate { it.label to ok },
                lvProfile = LvProfileTier.Profile(current = 3, values = listOf(1, 2, 3)),
                advertisedOpcodes = setOf(0x941C),
                apVerdict = ApLvDiag.diagnose(ApLvDiag.Sample(msFrame = 65.0, kbFrame = 40.0)),
                transferNotes = listOf("5GHz 单文件 12.4MB/s"),
                linkNotes = listOf("让路生效：进监看前暂停于当前项")
            )
        )
        assertTrue(text.contains("本次窗口五段全部采到"))
        assertTrue(text.contains("| 机型 | Z8 |"))
        assertFalse(text.contains("- [ ]"))
    }

    @Test
    fun `不输出敏感字段值`() {
        val text = EvidencePack.render(
            EvidencePack.Input(device = "Z8", transferNotes = listOf("ok"))
        )
        // 声明里的「不含 SSID / IP」是承诺本身，这里要验的是**没有真实值**漏出来
        assertFalse(text.contains("192.168"))
        assertFalse(text.contains("wlan"))
        assertFalse(text.contains("NIKON_"))
    }
}
