/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** EnvelopeCodec 的解码拒绝条件、可靠包装识别与再编码的 list/extras 规则（2026-11-26 协议分支覆盖率补测）。 */
class EnvelopeCodecBranchTest {
    private fun rejected(text: String, why: String) {
        try { EnvelopeCodec().decode(text); fail("accepted: $why") } catch (_: EnvelopeDecodeException) {}
    }

    /** 解码成功则返回 V2 帧，否则(严格解码拒绝)返回 null。 */
    private fun decodeV2(text: String, allowReliable: Boolean = false): V2Frame? =
        try { (EnvelopeCodec(allowReliableWrappers = allowReliable).decode(text) as WireMessage.V2).frame } catch (_: EnvelopeDecodeException) { null }

    private fun meta(commandId: String = "command-1"): JsonObject = buildJsonObject {
        put("ver", 2); put("ts", 1L); put("nonce", "n"); put("hmac", "h"); put("seq", 1L); put("eventId", "e")
        put("commandId", commandId); put("tokenVersion", 1)
    }

    private fun v2(list: String, extra: String = "") =
        """{"socketType":2,"messageId":"m","meta":${meta()},"list":$list$extra}"""

    @Test
    fun bareHeartbeatAndConnectionHelloRequireIntegerBodies() {
        rejected("""{"type":"11"}""", "string heartbeat")
        rejected("""{"td":"1700000000000"}""", "string td")
        rejected("""{"type":null}""", "null heartbeat")
        assertEquals(WireMessage.BareHeartbeat(11), EnvelopeCodec().decode("""{"type":11}"""))
        assertEquals(WireMessage.ConnectionHello(5L), EnvelopeCodec().decode("""{"td":5}"""))
    }

    @Test
    fun listPresenceAndEncryptTypeDefaultArePreserved() {
        val withNullList = decodeV2(v2("null"))!!
        assertEquals(false, withNullList.listPresent)
        assertEquals(0, withNullList.encryptType)
        val explicit = decodeV2(v2("[]", ""","encryptType":2,"encryptedList":"ab""""))!!
        assertEquals(true, explicit.listPresent)
        assertEquals(2, explicit.encryptType)
        assertEquals("ab", explicit.encryptedList)
    }

    @Test
    fun reliableWrappersAreOnlyRecognizedWhenEnabled() {
        val wrapper = """[{"kind":"reliable_event","payload":[]}]"""
        // 开关关闭时按普通列表解码(严格解码下可能直接以信封异常拒绝)——两种结果都不得产出可靠包装
        val off = decodeV2(v2(wrapper))
        if (off != null) { assertNull(off.reliableRawList); assertEquals(1, off.list.size) }
        val on = decodeV2(v2(wrapper), allowReliable = true)!!
        assertEquals(JsonArray(listOf(buildJsonObject { put("kind", "reliable_event"); put("payload", JsonArray(emptyList())) })), on.reliableRawList)
        assertTrue(on.list.isEmpty())
        // 两项、或 kind 不以 reliable_ 开头、或 kind 不是字符串、或缺 kind → 不按可靠包装处理
        for (notWrapper in listOf(
            """[{"kind":"reliable_event","payload":[]},{"type":301}]""",
            """[{"kind":"other","payload":[]}]""",
            """[{"kind":1}]""",
            """[{"payload":[]}]""",
        )) {
            val decoded = decodeV2(v2(notWrapper), allowReliable = true)
            if (decoded != null) assertNull(notWrapper, decoded.reliableRawList)
        }
    }

    @Test
    fun listMustBeAnArrayWhenPresent() {
        rejected(v2("""{"type":301}"""), "object instead of array")
        assertEquals(0, decodeV2(v2("[]"))!!.list.size)
    }

    @Test
    fun reEncodingFollowsListPresenceAndDropsReservedExtras() {
        val codec = EnvelopeCodec(allowReliableWrappers = true)
        val metaObj = decodeV2(v2("[]"))!!.meta
        // listPresent=false 且无加密串 → 仍写出空 list（encryptType=0 时 schema required）
        val bare = codec.v2Element(V2Frame(2, "m", metaObj))
        assertTrue(bare.containsKey("list")); assertTrue(bare["list"] is JsonArray)
        // listPresent=false 且有加密串 → 省略 list
        val sealed = codec.v2Element(V2Frame(2, "m", metaObj, encryptedList = "ab", encryptType = 2))
        assertEquals(false, sealed.containsKey("list")); assertEquals("ab", sealed["encryptedList"]!!.jsonPrimitive.content)
        // 保留字段名出现在 extras 里时不得覆盖规范字段
        val extras = codec.v2Element(V2Frame(2, "m", metaObj, extras = mapOf("x-Trace" to JsonPrimitive("t"), "socketType" to JsonPrimitive(9))))
        assertEquals("t", extras["x-Trace"]!!.jsonPrimitive.content); assertEquals(2, extras["socketType"]!!.jsonPrimitive.int)
        val raw = codec.v2Element(V2Frame(2, "m", metaObj, reliableRawList = JsonArray(listOf(buildJsonObject { put("kind", "reliable_event") }))))
        assertEquals("reliable_event", raw["list"]!!.jsonArray[0].jsonObject["kind"]!!.jsonPrimitive.content)
        // v1 同规则
        val v1 = codec.v1Element(V1Envelope(2, messageId = "id", meta = "meta", extras = mapOf("x-Trace" to JsonPrimitive("v"), "meta" to JsonPrimitive("overridden"))))
        assertEquals("v", v1["x-Trace"]!!.jsonPrimitive.content); assertEquals("meta", v1["meta"]!!.jsonPrimitive.content)
        val v1Sealed = codec.v1Element(V1Envelope(3, encryptedList = "cd", encryptType = 2))
        assertEquals(false, v1Sealed.containsKey("list"))
        val v1Bare = codec.v1Element(V1Envelope(3))
        assertTrue(v1Bare.containsKey("list"))
    }

    @Test
    fun controlShapeNeedsAStringTypeAndAnObjectMeta() {
        // meta 不是对象 → 走普通信封路径(缺 socketType 即拒绝)
        rejected("""{"type":"hello_ack","meta":"x"}""", "control with string meta")
        rejected("""{"type":12,"meta":{},"list":[]}""", "numeric type with meta object")
        // type 为字符串 + meta 为对象 → 独立控制帧(既不是普通信封也不是裸心跳/建连帧)
        val control = EnvelopeCodec().decode("""{"type":"hello_ack","meta":${meta()},"result":"ok"}""")
        assertFalse(control is WireMessage.V1 || control is WireMessage.V2 || control is WireMessage.BareHeartbeat || control is WireMessage.ConnectionHello)
    }
}
