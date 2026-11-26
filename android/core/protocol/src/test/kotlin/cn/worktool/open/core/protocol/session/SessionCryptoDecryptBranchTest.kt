/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.session

import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.crypto.X25519
import cn.worktool.open.core.protocol.delivery.OrdinarySendAuthorityV1
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** SessionCrypto.decryptList 的载荷分类分支（2026-11-26 协议分支覆盖率补测）：非数组明文、capture 载荷、ordinary 授权载荷、strict 模式。 */
class SessionCryptoDecryptBranchTest {
    private val aliceSeed = Hex.decode("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
    private val bobPub = Hex.decode("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
    private val crypto: SessionCrypto = SessionCrypto.derive(
        deviceEphemeralPrivate = X25519.decodePrivatePkcs8(Hex.decode("302e020100300506032b656e04220420") + aliceSeed),
        serverX25519PublicKeyRaw = bobPub,
        sessionId = "5f0f6e58-7a9b-4c1d-8e2f-3a4b5c6d7e80",
    )
    private val eventId = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"

    private fun roundTrip(element: JsonElement, strict: Boolean = false): JsonElement =
        crypto.decryptList(crypto.encryptList(element, seq = 7, eventId = eventId, ts = 1_793_613_605_000L),
            seq = 7, eventId = eventId, ts = 1_793_613_605_000L, strictReliable = strict)

    private val narrowViolation = Json.parseToJsonElement("1.5")

    @Test
    fun nonArrayPlaintextIsReturnedAsParsed() {
        assertEquals(JsonObject(emptyMap()), roundTrip(JsonObject(emptyMap())))
        assertEquals(JsonPrimitive("s"), roundTrip(JsonPrimitive("s")))
    }

    @Test
    fun captureScopePayloadsAreReparsedWithTheNarrowProfile() {
        val capture = JsonArray(listOf(buildJsonObject { put("request", "capture_scope_v1"); put("a", 1) }))
        assertEquals(capture, roundTrip(capture))
        assertEquals(capture, roundTrip(capture, strict = true))
    }

    @Test
    fun ordinaryAuthorityPayloadsAreReparsedWithTheNarrowProfile() {
        val stamped = JsonArray(listOf(buildJsonObject { put("type", 203); put(OrdinarySendAuthorityV1.FIELD, buildJsonObject { put("version", 1) }) }))
        assertEquals(stamped, roundTrip(stamped))
    }

    @Test
    fun capturePayloadsOutsideTheNarrowProfileGetTheGenericError() {
        val badCapture = JsonArray(listOf(buildJsonObject { put("request", "capture_scope_v1"); put("n", narrowViolation) }))
        try { roundTrip(badCapture); fail("accepted") } catch (e: IllegalArgumentException) { assertEquals("Invalid capture scope JSON", e.message) }
    }

    @Test
    fun ordinaryAuthorityPayloadsOutsideTheNarrowProfileAlsoGetTheGenericError() {
        val badAuthority = JsonArray(listOf(buildJsonObject { put(OrdinarySendAuthorityV1.FIELD, buildJsonObject { put("version", 1) }); put("n", narrowViolation) }))
        try { roundTrip(badAuthority); fail("accepted") } catch (e: IllegalArgumentException) { assertEquals("Invalid capture scope JSON", e.message) }
    }

    @Test
    fun strictModeParsesEverythingWithTheNarrowProfile() {
        val report = JsonArray(listOf(buildJsonObject { put("type", 301) }))
        assertEquals(report, roundTrip(report, strict = true))
        try { roundTrip(JsonArray(listOf(buildJsonObject { put("n", narrowViolation) })), strict = true); fail("accepted") } catch (_: IllegalArgumentException) {}
    }
}
