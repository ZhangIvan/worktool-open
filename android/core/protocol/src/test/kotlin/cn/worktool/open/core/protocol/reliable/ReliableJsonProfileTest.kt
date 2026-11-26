/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.reliable

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** ReliableJson 窄配置的词法规则（2026-11-26 协议分支覆盖率补测）：深度、代理项、数字词法、重复键。 */
class ReliableJsonProfileTest {
    // 词法不合法 → IllegalArgumentException(require);超出 Long 的数字 → IllegalStateException(error)
    private fun rejected(label: String = "", block: () -> Unit) { try { block(); fail("accepted") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }
    private fun nested(depth: Int): JsonElement { var v: JsonElement = JsonPrimitive(1); repeat(depth) { v = JsonArray(listOf(v)) }; return v }
    private fun raw(content: String): JsonElement = Json.parseToJsonElement(content)

    @Test fun depthIsBoundedAt32() { ReliableJson.validate(nested(32)); rejected { ReliableJson.validate(nested(33)) } }

    @Test fun stringsRejectReplacementCharactersAndUnpairedSurrogates() {
        ReliableJson.validate(JsonPrimitive("ok 😀 pair"))
        ReliableJson.validate(buildJsonObject { put("key😀", "v") })
        rejected { ReliableJson.validate(JsonPrimitive("�")) }
        rejected { ReliableJson.validate(JsonPrimitive("a\uD83D")) }
        rejected { ReliableJson.validate(JsonPrimitive("\uD83Db")) }
        rejected { ReliableJson.validate(JsonPrimitive("\uDE00")) }
        rejected { ReliableJson.validate(buildJsonObject { put("k\uD83D", "v") }) }
    }

    @Test fun numbersAreIntegersOnlyWithinTheSafeRange() {
        for (ok in listOf("0", "-0", "42", "-7", "9007199254740991", "-9007199254740991")) ReliableJson.validate(raw(ok))
        for (bad in listOf("01", "1.0", "1e3", "9007199254740992", "-9007199254740992", "99999999999999999999")) rejected(bad) { ReliableJson.validate(raw(bad)) }
        ReliableJson.validate(JsonPrimitive(true)); ReliableJson.validate(JsonPrimitive(false)); ReliableJson.validate(JsonNull)
        ReliableJson.validate(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive("x"), JsonNull, buildJsonObject { put("a", raw("1")) })))
    }

    @Test fun parseReturnsTheElementForTheNarrowProfile() {
        val v = ReliableJson.parse(""" {"a":1,"b":[1,2,"x",true,null],"c":{"d":"y"}} """)
        assertEquals(JsonPrimitive(1), v.jsonObject["a"])
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive("x"), JsonPrimitive(true), JsonNull)), v.jsonObject["b"])
        ReliableJson.parse("[]"); ReliableJson.parse("{}"); ReliableJson.parse("1"); ReliableJson.parse("\"s\"")
        ReliableJson.parse("""{"a":"x\"y","b":"y"}""")
    }

    @Test fun parseRejectsDuplicateKeysAtAnyDepth() {
        rejected { ReliableJson.parse("""{"a":1,"a":2}""") }
        rejected { ReliableJson.parse("""{"a":{"b":1,"b":2}}""") }
        rejected { ReliableJson.parse("""{"a":1,"B":2,"B":3}""") }
    }

    @Test fun parseStillAppliesTheLexicalProfile() {
        rejected { ReliableJson.parse("""{"a":1.5}""") }
        rejected { ReliableJson.parse("""{"a":1e3}""") }
        rejected { ReliableJson.parse("""{"a":"�"}""") }
    }
}
