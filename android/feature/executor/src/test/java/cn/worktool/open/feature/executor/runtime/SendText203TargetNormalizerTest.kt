/*
 * Copyright 2026 WorkTool-Open contributors (Apache-2.0, see root LICENSE).
 */
package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.IntentNormalizer
import cn.worktool.open.feature.executor.intent.NormalizedIntent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Pure 203 validation: no envelope codec, fixture, adapter, device or service. */
@RunWith(Parameterized::class)
class SendText203TargetNormalizerTest(
    private val label: String,
    private val canonical: JsonElement?,
    private val alias: JsonElement?,
    private val expectedTarget: String?,
) {
    @Test
    fun validatesOriginalTargetWithoutFilteringOrAliasRescue() {
        val extras = mutableMapOf<String, JsonElement>("receivedContent" to JsonPrimitive("notice"))
        canonical?.let { extras["titleList"] = it }
        alias?.let { extras["targetRoom"] = it }
        val result = IntentNormalizer(setOf(MessageTypes.SEND_MESSAGE)).normalize(
            WeworkMessageBean(type = MessageTypes.SEND_MESSAGE, extras = extras),
        )
        if (expectedTarget == null) {
            assertTrue("$label must reject the original target: $result", result is NormalizedIntent.Invalid)
            result as NormalizedIntent.Invalid
            assertEquals(MessageTypes.SEND_MESSAGE, result.commandType)
            assertEquals("titleList", result.field)
        } else {
            assertTrue("$label must retain the valid target: $result", result is NormalizedIntent.Valid)
            val intent = (result as NormalizedIntent.Valid).intent as CommandIntent.SendText
            assertEquals(expectedTarget, intent.targetRoom)
            assertEquals("notice", intent.content)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): Collection<Array<Any?>> {
            val cases = mutableListOf<Array<Any?>>()
            val invalidCanonical = listOf(
                "null" to "null",
                "string" to "\"room-a\"",
                "number" to "42",
                "boolean" to "true",
                "object" to "{}",
                "empty-array" to "[]",
                "null-member" to "[null]",
                "number-member" to "[42]",
                "boolean-member" to "[true]",
                "object-member" to "[{}]",
                "array-member" to "[[]]",
                "empty-string" to "[\"\"]",
                "whitespace" to """[" \t\r\n"]""",
                "unicode-whitespace" to """["\u3000"]""",
                "multiple-targets" to "[\"room-a\",\"room-b\"]",
                "duplicate-targets" to "[\"room-a\",\"room-a\"]",
                "mixed-number" to "[\"room-a\",42]",
                "mixed-null" to "[null,\"room-a\"]",
                "mixed-blank" to "[\" \",\"room-a\"]",
                "mixed-object" to "[\"room-a\",{}]",
            )
            for ((name, raw) in invalidCanonical) {
                val value = Json.parseToJsonElement(raw)
                cases.add(arrayOf("$name-without-alias", value, null, null))
                cases.add(arrayOf("$name-with-alias", value, JsonPrimitive("alias-room"), null))
            }
            val canonical = Json.parseToJsonElement("[\"room-a\"]")
            cases.add(arrayOf("valid-canonical", canonical, null, "room-a"))
            cases.add(arrayOf("canonical-wins", canonical, JsonPrimitive("alias-room"), "room-a"))
            cases.add(arrayOf("canonical-ignores-invalid-alias", canonical, JsonPrimitive(42), "room-a"))
            cases.add(arrayOf("canonical-preserves-exact-name", Json.parseToJsonElement("[\" room-a \"]"), null, " room-a "))
            cases.add(arrayOf("missing-canonical-allows-alias", null, JsonPrimitive("alias-room"), "alias-room"))
            cases.add(arrayOf("alias-preserves-exact-name", null, JsonPrimitive(" alias-room "), " alias-room "))
            cases.add(arrayOf("missing-target", null, null, null))
            for (raw in listOf("null", "42", "true", "{}", "[]", "\"\"", """" \t"""")) {
                cases.add(arrayOf("missing-canonical-invalid-alias-$raw", null, Json.parseToJsonElement(raw), null))
            }
            return cases
        }
    }
}
