/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.task

import cn.worktool.open.core.protocol.MessageTypes
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * FR-53 分级对照（2026-11-26）：唯一事实源 = protocol/fixtures/risk-levels.json（服务端
 * scheduler ClassifyRisk 用同一夹具对照）。静态兜底表 RiskLevels.of 必须逐型一致；夹具外的类型
 * 一律 L2 fail-closed。任一端单独改表即红，直到夹具被有意更新（服务端先改）。
 */
class RiskLevelsFixtureTest {
    private fun fixture(): Map<String, List<Int>> {
        val file = File("../../../protocol/fixtures/risk-levels.json")
        if (!file.isFile) fail("fixture missing: ${file.absolutePath}")
        val obj = Json.parseToJsonElement(file.readText()).jsonObject
        return obj.filterKeys { it != "_comment" }.mapValues { (_, v) -> (v as JsonArray).map { it.jsonPrimitive.content.toInt() } }
    }

    @Test
    fun `静态兜底表与夹具逐型一致`() {
        val f = fixture()
        val levelOf = mapOf("L0" to RiskLevel.L0, "L1" to RiskLevel.L1, "L2" to RiskLevel.L2)
        val seen = HashSet<Int>()
        for ((level, types) in f) {
            for (t in types) {
                if (!seen.add(t)) fail("type=$t 在夹具里出现两次")
                assertEquals("type=$t", levelOf.getValue(level), RiskLevels.of(t))
            }
        }
        assertEquals("夹具应覆盖服务端全部已登记类型(59)", 59, seen.size)
    }

    @Test
    fun `夹具外类型一律L2`() {
        val registered = fixture().values.flatten().toSet()
        // 设备扩展但服务端未登记 / 刻意不登记 / 未实现 / 不存在的类型
        for (t in listOf(215, 216, 217, 231, 232, 235, 243, 305, 506 + 100, 999, 0, -1)) {
            if (t in registered) continue
            assertEquals("type=$t 未登记须 L2", RiskLevel.L2, RiskLevels.of(t))
        }
    }

    @Test
    fun `L1 与 L2 清单就是 FR-53 裁决的那几型`() {
        val f = fixture()
        assertEquals(
            setOf(206, 207, 213, 220, 227, 228, 229, 230), f.getValue("L1").toSet())
        assertEquals(
            setOf(219, 234, 236, 237, 238, 239, 240, 244, 304), f.getValue("L2").toSet())
        // 发送族 203/204/205/208/209 与查询面 503~515、设备配置 601 都是 L0
        for (t in listOf(203, 204, 205, 208, 209, 214, 223, 224, 226, 233, 503, 510, 515, 601)) {
            assertEquals("type=$t", RiskLevel.L0, RiskLevels.of(t))
        }
    }
}
