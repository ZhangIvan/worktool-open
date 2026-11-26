/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.canonical

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** Jcs 的元素种类、字符串转义与 ECMAScript 数字文本分支（2026-11-26 协议分支覆盖率补测）。 */
class JcsBranchTest {
    @Test
    fun everyElementKindHasACanonicalForm() {
        val mixed = buildJsonObject {
            put("a", JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive("x"), JsonPrimitive(true), JsonPrimitive(false), JsonNull)))
            put("b", JsonObject(emptyMap()))
            put("c", JsonArray(emptyList()))
            put("d", buildJsonObject { put("e", "v") })
        }
        assertEquals("""{"a":[1,2,"x",true,false,null],"b":{},"c":[],"d":{"e":"v"}}""", Jcs.canonicalize(mixed))
        assertEquals("null", Jcs.canonicalize(JsonNull))
        assertEquals("[1,2]", Jcs.canonicalize(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))))
        assertEquals("[]", Jcs.canonicalize(JsonArray(emptyList())))
        assertEquals("{}", Jcs.canonicalize(JsonObject(emptyMap())))
    }

    @Test
    fun primitivesUseTheirJsonTextForms() {
        assertEquals("1", Jcs.canonicalize(JsonPrimitive(1)))
        assertEquals("2.5", Jcs.canonicalize(JsonPrimitive(2.5)))
        assertEquals("true", Jcs.canonicalize(JsonPrimitive(true)))
        assertEquals("false", Jcs.canonicalize(JsonPrimitive(false)))
        assertEquals("9007199254740991", Jcs.canonicalize(JsonPrimitive(9_007_199_254_740_991L)))
        // 指数写法的数字字面量被归一化为其数值的 ECMAScript 文本
        assertEquals("1000", Jcs.canonicalize(Json.parseToJsonElement("1e3")))
    }

    @Test
    fun stringEscapesFollowJsonWithShortFormsForControlCharacters() {
        val expected = "\"q\\\"\\\\\\b\\t\\n\\f\\r\\u0001\""
        assertEquals(expected, Jcs.canonicalize(JsonPrimitive("q\"\\\b\t\n\u000C\r\u0001")))
        assertEquals("\"\\u001f ~\"", Jcs.canonicalize(JsonPrimitive("\u001f ~")))
        assertEquals("\"😀\"", Jcs.canonicalize(JsonPrimitive("😀")))
    }

    @Test
    fun numberTextFollowsEcmascriptNumberToString() {
        for ((value, text) in listOf(-0.0 to "0", 1.0 to "1", 0.1 to "0.1", 123.456 to "123.456", 1e21 to "1e+21", 1.5e-7 to "1.5e-7", 1e-7 to "1e-7", -2.5 to "-2.5", 1e-6 to "0.000001")) {
            assertEquals(text, Jcs.esNumberToString(value))
        }
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            try { Jcs.esNumberToString(bad); fail("accepted $bad") } catch (_: IllegalArgumentException) {}
        }
    }
}
