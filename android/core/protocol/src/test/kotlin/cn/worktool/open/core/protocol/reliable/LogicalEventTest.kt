/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.reliable

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** LogicalEvent 的创建门、正文不变量与 ack 匹配（2026-11-26 协议分支覆盖率补测）。 */
class LogicalEventTest {
    private val scope = ReliableScope("synthetic-review", "synthetic-device", "pair-incarnation", 1)
    private val id = "11111111-1111-4111-8111-111111111111"
    private val reportPayload = JsonArray(listOf(buildJsonObject { put("type", 301) }))

    private fun event(purpose: String = "report", command: String = "", payload: JsonArray = reportPayload) =
        LogicalEvent.create(scope, id, command, purpose, payload, 1_700_000_000_000L)
    private fun rejected(label: String = "", block: () -> Unit) { try { block(); fail("accepted") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }
    private fun rewrapped(e: LogicalEvent, mutate: (JsonObject) -> JsonObject) = LogicalEvent(mutate(e.body))
    private fun ack(e: LogicalEvent) = JsonObject(
        e.body.filterKeys { it != "payload" && it != "kind" } + mapOf("kind" to JsonPrimitive("reliable_ack"), "disposition" to JsonPrimitive("DURABLE_INGESTED")))

    @Test fun createdReportEventExposesIdentityAndCanonicalForm() {
        val e = event()
        assertEquals(id, e.id); assertEquals("", e.commandId); assertTrue(e.bytes > 0)
        assertEquals(e.body, ReliableJson.parse(e.canonical))
        assertEquals(2, e.body["socketType"]!!.jsonPrimitive.int); assertEquals(0, e.body["apiSend"]!!.jsonPrimitive.int)
    }

    @Test fun createRejectsBlankIdBadPurposeAndEmptyPayload() {
        rejected { LogicalEvent.create(scope, "", "", "report", reportPayload, 1) }
        rejected { LogicalEvent.create(scope, " ", "", "report", reportPayload, 1) }
        rejected { LogicalEvent.create(scope, id, "", "other", reportPayload, 1) }
        rejected { LogicalEvent.create(scope, id, "", "report", JsonArray(emptyList()), 1) }
    }

    @Test fun createRejectsPayloadOutsideTheNarrowProfile() {
        rejected { LogicalEvent.create(scope, id, "", "report", JsonArray(listOf(JsonPrimitive(1))), 1) }
        rejected { LogicalEvent.create(scope, id, "", "report", JsonArray(listOf(buildJsonObject { put("n", Json.parseToJsonElement("1.5")) })), 1) }
    }

    @Test fun createRejectsNonUuidIdentifiers() {
        rejected { LogicalEvent.create(scope, "not-a-uuid", "", "report", reportPayload, 1) }
        rejected { LogicalEvent.create(scope, id, "not-a-uuid", "report", reportPayload, 1) }
    }

    @Test fun resultPurposeRequiresACommandIdAndExactlyOneItem() {
        rejected { LogicalEvent.create(scope, id, "", "result", reportPayload, 1) }
        rejected { LogicalEvent.create(scope, id, id, "result", JsonArray(listOf(buildJsonObject { put("type", 503) }, buildJsonObject { put("type", 503) })), 1) }
        val r = LogicalEvent.create(scope, id, id, "result", JsonArray(listOf(buildJsonObject { put("type", 503); put("errorCode", 0) })), 1)
        assertEquals(3, r.body["socketType"]!!.jsonPrimitive.int); assertEquals(1, r.body["apiSend"]!!.jsonPrimitive.int)
    }

    @Test fun bodyFieldSetKindAndProtocolAreEnforced() {
        val e = event()
        rejected { rewrapped(e) { JsonObject(it + ("extra" to JsonPrimitive(1))) } }
        rejected { rewrapped(e) { JsonObject(it.filterKeys { k -> k != "kind" }) } }
        rejected { rewrapped(e) { JsonObject(it + ("kind" to JsonPrimitive("x"))) } }
        rejected { rewrapped(e) { JsonObject(it + ("protocol" to JsonPrimitive("x"))) } }
    }

    @Test fun bodyTextFieldsMustBeStrings() {
        val e = event()
        for (key in listOf("scope", "deviceId", "pairingIncarnation", "logicalEventId", "commandId", "purpose")) {
            rejected(key) { rewrapped(e) { JsonObject(it + (key to JsonPrimitive(1))) } }
            rejected("$key null") { rewrapped(e) { JsonObject(it + (key to JsonNull)) } }
        }
    }

    @Test fun bodyNumberFieldsMustBeNumbers() {
        val e = event()
        for (key in listOf("tokenVersion", "socketType", "apiSend", "encryptType", "createdAt")) rejected(key) { rewrapped(e) { JsonObject(it + (key to JsonPrimitive("1"))) } }
    }

    @Test fun bodyValuesAreEnforced() {
        val e = event()
        rejected("tokenVersion 0") { rewrapped(e) { JsonObject(it + ("tokenVersion" to JsonPrimitive(0))) } }
        rejected("report with socketType 3") { rewrapped(e) { JsonObject(it + ("socketType" to JsonPrimitive(3))) } }
        rejected("apiSend 2") { rewrapped(e) { JsonObject(it + ("apiSend" to JsonPrimitive(2))) } }
        rejected("encryptType 1") { rewrapped(e) { JsonObject(it + ("encryptType" to JsonPrimitive(1))) } }
        rejected("createdAt 0") { rewrapped(e) { JsonObject(it + ("createdAt" to JsonPrimitive(0))) } }
    }

    @Test fun payloadAndDigestAreEnforced() {
        val e = event()
        rejected("payload not array") { rewrapped(e) { JsonObject(it + ("payload" to JsonPrimitive("x"))) } }
        rejected("payload empty") { rewrapped(e) { JsonObject(it + ("payload" to JsonArray(emptyList()))) } }
        rejected("payload non-object item") { rewrapped(e) { JsonObject(it + ("payload" to JsonArray(listOf(JsonPrimitive(1))))) } }
        rejected("digest drift") { rewrapped(e) { JsonObject(it + ("payloadDigest" to JsonPrimitive("0".repeat(64)))) } }
    }

    @Test fun ackMustEchoEveryNonPayloadFieldWithDurableDisposition() {
        val e = event()
        assertTrue(e.ackMatches(ack(e)))
        assertFalse(e.ackMatches(JsonObject(ack(e) + ("disposition" to JsonPrimitive("PENDING")))))
        assertFalse(e.ackMatches(JsonObject(ack(e).filterKeys { it != "disposition" })))
        assertFalse(e.ackMatches(JsonObject(ack(e) + ("logicalEventId" to JsonPrimitive("22222222-2222-4222-8222-222222222222")))))
        assertFalse(e.ackMatches(JsonObject(ack(e) + ("extra" to JsonPrimitive(1)))))
        assertFalse(e.ackMatches(JsonObject(ack(e) + ("payload" to e.body["payload"]!!))))
    }
}
