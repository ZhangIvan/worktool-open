/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TerminalDetailsProjection.accept()/attach() 的逐条拒绝条件（2026-11-26 协议分支覆盖率补测；直接调用，不经反射）。 */
class TerminalDetailsProjectionBranchTest {
    private val field = TerminalDetailsProjection.FIELD

    private fun cell(target: Int, unit: Int, state: String, code: Int) = buildJsonObject {
        put("targetIndex", target); put("unitIndex", unit); put("state", state); put("errorCode", code)
    }

    private fun valid(t: Int = 1, u: Int = 2): JsonObject = buildJsonObject {
        put("version", 1); put("commandType", 238); put("targetCount", t); put("unitCount", u); put("coverage", "COMPLETE")
        put("cells", JsonArray((0 until t * u).map { cell(it / u, it % u, "LOCAL_COMPLETED", 0) }))
    }

    private fun change(base: JsonObject, key: String, value: JsonElement) = JsonObject(base + (key to value))
    private fun withCells(base: JsonObject, cells: JsonArray) = change(base, "cells", cells)
    private fun accept(v: JsonElement?, type: Int = 238, t: Int? = 1, u: Int? = 2) = TerminalDetailsProjection.accept(v, type, t, u)

    @Test
    fun validDetailRoundTripsToTheSameFiniteShape() {
        assertEquals(valid(), accept(valid()))
        assertEquals(valid(2, 3), accept(valid(2, 3), t = 2, u = 3))
        // 维数可选：不传则不校验
        assertEquals(valid(), accept(valid(), t = null, u = null))
        // 调用方给的维数与详情不一致
        assertNull(accept(valid(), t = 2))
        assertNull(accept(valid(), u = 3))
    }

    @Test
    fun nonObjectAndWrongTopLevelShapeAreRejected() {
        assertNull(accept(null))
        assertNull(accept(JsonArray(emptyList())))
        assertNull(accept(JsonPrimitive("x")))
        assertNull(accept(change(valid(), "extra", JsonPrimitive(1))))
        assertNull(accept(JsonObject(valid().filterKeys { it != "cells" })))
        // 超过 MAX_BYTES
        assertNull(accept(change(valid(), "coverage", JsonPrimitive("x".repeat(40_000)))))
    }

    @Test
    fun headerFieldsAreBoundToTheCallingPlan() {
        assertNull(accept(valid(), type = 203))
        assertNull(accept(change(valid(), "version", JsonPrimitive(2))))
        assertNull(accept(change(valid(), "version", JsonPrimitive("1"))))
        assertNull(accept(change(valid(), "commandType", JsonPrimitive(229))))
        assertNull(accept(change(valid(), "coverage", JsonPrimitive("PARTIAL"))))
        assertNull(accept(change(valid(), "coverage", JsonPrimitive(1))))
    }

    @Test
    fun dimensionsArePositiveBoundedAndConsistent() {
        assertNull(accept(JsonObject(valid().filterKeys { it != "targetCount" })))
        assertNull(accept(change(valid(), "unitCount", JsonPrimitive("2"))))
        assertNull(accept(valid(0, 0)))
        assertNull(accept(valid(257, 1), t = 257, u = 1))
        // 16*17 > MAX_CELLS
        assertNull(accept(valid(16, 17), t = 16, u = 17))
        assertNull(accept(change(valid(), "targetCount", JsonPrimitive(-1))))
    }

    @Test
    fun cellsMustMatchDimensionsOrderAndStateSemantics() {
        val ok0 = cell(0, 0, "LOCAL_COMPLETED", 0)
        val ok1 = cell(0, 1, "LOCAL_COMPLETED", 0)
        fun rejects(cells: JsonArray, why: String) { assertNull(why, accept(withCells(valid(), cells))) }
        assertNull("cells not an array", accept(change(valid(), "cells", JsonPrimitive("x"))))
        rejects(JsonArray(listOf(ok0)), "too few cells")
        rejects(JsonArray(listOf(JsonPrimitive(1), ok1)), "cell not an object")
        rejects(JsonArray(listOf(JsonObject(ok0 + ("extra" to JsonPrimitive(1))), ok1)), "cell extra key")
        rejects(JsonArray(listOf(cell(1, 0, "LOCAL_COMPLETED", 0), ok1)), "targetIndex drift")
        rejects(JsonArray(listOf(ok0, ok0)), "unitIndex drift")
        val numericState = buildJsonObject { put("targetIndex", 0); put("unitIndex", 0); put("state", 1); put("errorCode", 0) }
        rejects(JsonArray(listOf(numericState, ok1)), "state not a string")
        rejects(JsonArray(listOf(cell(0, 0, "LOCAL_COMPLETED", 1), ok1)), "LOCAL_COMPLETED with errorCode")
        rejects(JsonArray(listOf(cell(0, 0, "LOCAL_FAILED", 0), ok1)), "LOCAL_FAILED with errorCode 0")
        rejects(JsonArray(listOf(cell(0, 0, "DELIVERED", 0), ok1)), "state outside the vocabulary")
        val noCode = buildJsonObject { put("targetIndex", 0); put("unitIndex", 0); put("state", "UNKNOWN") }
        rejects(JsonArray(listOf(noCode, ok1)), "errorCode missing")
        // UNKNOWN / NOT_ATTEMPTED 对 errorCode 不设额外约束
        val lenient = withCells(valid(), JsonArray(listOf(cell(0, 0, "UNKNOWN", 7), cell(0, 1, "NOT_ATTEMPTED", 0))))
        assertNotNull(accept(lenient))
    }

    @Test
    fun attachDropsStaleExtrasAndOnlyAttachesValidatedDetail() {
        val stale = mapOf(field to JsonPrimitive("stale"))
        val ok = TerminalDetailsProjection.attach(WeworkMessageBean(type = 238, errorCode = 0, extras = stale), valid())
        assertEquals(valid(), ok.extras[field])
        val absent = TerminalDetailsProjection.attach(WeworkMessageBean(type = 238, errorCode = 0, extras = stale), null)
        assertFalse(absent.extras.containsKey(field))
        // 203 不在 229/238 内
        val wrongType = TerminalDetailsProjection.attach(WeworkMessageBean(type = 203, errorCode = 0, extras = stale), valid())
        assertFalse(wrongType.extras.containsKey(field))
        // 没有 errorCode 的旧结果不附带
        val noError = TerminalDetailsProjection.attach(WeworkMessageBean(type = 238, extras = stale), valid())
        assertFalse(noError.extras.containsKey(field))
        val fresh = TerminalDetailsProjection.attach(WeworkMessageBean(type = 238, errorCode = 0), valid())
        assertTrue(fresh.extras.containsKey(field))
    }
}
