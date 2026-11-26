/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.reliable

import kotlinx.serialization.json.*
import org.junit.Assert.fail
import org.junit.Test

/** ReliablePayload.validate() 的逐条形状规则（2026-11-26 协议分支覆盖率补测）：与计数无关，每条用例对应一条规则。 */
class ReliablePayloadTest {
    private fun result(type: Int = 503, errorCode: Int? = 0) = buildJsonObject {
        put("type", type); errorCode?.let { put("errorCode", it) }
    }
    private fun report(type: Int) = buildJsonObject { put("type", type) }
    private fun arr(vararg items: JsonObject) = JsonArray(items.toList())
    private fun rejected(label: String = "", block: () -> Unit) {
        try { block(); fail("untrusted reliable payload accepted") }
        catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {}
    }

    @Test fun validResultPassesWithOrWithoutExpectedType() {
        ReliablePayload.validate("result", arr(result()), 503)
        ReliablePayload.validate("result", arr(result()), null)
        ReliablePayload.validate("result", arr(JsonObject(result() + mapOf(
            "errorReason" to JsonPrimitive("x"), "runTime" to JsonPrimitive(""), "metaJson" to JsonNull, "rawMsg" to JsonNull,
            "timeCost" to JsonPrimitive(12), "successList" to JsonArray(listOf(JsonPrimitive("a"))), "failList" to JsonNull))))
    }

    @Test fun emptyArrayIsRejected() { rejected { ReliablePayload.validate("report", JsonArray(emptyList())) } }

    @Test fun nonObjectElementIsRejected() { rejected { ReliablePayload.validate("report", JsonArray(listOf(JsonPrimitive(1)))) } }

    @Test fun missingOrStringTypeIsRejected() {
        rejected { ReliablePayload.validate("report", arr(buildJsonObject {})) }
        rejected { ReliablePayload.validate("report", arr(buildJsonObject { put("type", "301") })) }
    }

    @Test fun everyReportClassIsAccepted() {
        for (t in listOf(101, 301, 302, 904, 102, 103, 104, 105, 511, 512, 513, 515)) ReliablePayload.validate("report", arr(report(t)))
    }

    @Test fun reportRejectsUnknownAndResultShapedItems() {
        rejected { ReliablePayload.validate("report", arr(report(203))) }
        rejected { ReliablePayload.validate("report", arr(report(600))) }
        rejected { ReliablePayload.validate("report", arr(result())) }
        rejected { ReliablePayload.validate("report", arr(report(301), result())) }
    }

    @Test fun unknownPurposeIsRejected() {
        rejected { ReliablePayload.validate("other", arr(report(301))) }
        rejected { ReliablePayload.validate("", arr(result())) }
    }

    @Test fun resultRequiresExactlyOneItem() { rejected { ReliablePayload.validate("result", arr(result(), result())) } }

    @Test fun resultRequiresAnIntegerErrorCode() {
        rejected { ReliablePayload.validate("result", arr(buildJsonObject { put("type", 503); put("errorCode", "0") })) }
        rejected { ReliablePayload.validate("result", arr(buildJsonObject { put("type", 503); put("errorCode", JsonNull) })) }
    }

    @Test fun resultTypeMustBeIn201To509() {
        rejected { ReliablePayload.validate("result", arr(result(600))) }
        rejected { ReliablePayload.validate("result", arr(result(200))) }
        ReliablePayload.validate("result", arr(result(201)))
        ReliablePayload.validate("result", arr(result(509)))
    }

    @Test fun expectedCommandTypeMustMatchTheItem() { rejected { ReliablePayload.validate("result", arr(result(503)), 505) } }

    @Test fun resultStringFieldsMustBeStringsOrNull() {
        for (k in listOf("errorReason", "runTime", "metaJson", "rawMsg")) {
            rejected("$k as number") { ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonPrimitive(1))))) }
            ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonNull))))
            ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonPrimitive("x")))))
        }
    }

    @Test fun timeCostMustBeALongNumberOrNull() {
        rejected { ReliablePayload.validate("result", arr(JsonObject(result() + ("timeCost" to JsonPrimitive("1"))))) }
        rejected { ReliablePayload.validate("result", arr(JsonObject(result() + ("timeCost" to Json.parseToJsonElement("99999999999999999999"))))) }
        ReliablePayload.validate("result", arr(JsonObject(result() + ("timeCost" to JsonNull))))
        ReliablePayload.validate("result", arr(JsonObject(result() + ("timeCost" to JsonPrimitive(0)))))
    }

    @Test fun nameListsMustBeStringArraysOrNull() {
        for (k in listOf("successList", "failList")) {
            rejected("$k as string") { ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonPrimitive("a"))))) }
            rejected("$k with non-string") { ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonArray(listOf(JsonPrimitive(1))))))) }
            ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonArray(listOf(JsonPrimitive("a")))))))
            ReliablePayload.validate("result", arr(JsonObject(result() + (k to JsonNull))))
        }
    }
}
