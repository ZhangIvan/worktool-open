/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.pair

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * RecoveryGrantDecoder / RecoveryPairingClient 中不经网络的分支（2026-11-26 协议分支覆盖率补测）：
 * 凭据字段形状、断言形状、续期栅栏、origin 规则。合成输入；不替代 HTTPS 测试。
 */
class RecoveryGrantDecoderBranchTest {
    private val origin = "https://synthetic.invalid"
    private val device = "synthetic-device"
    private val session = "11111111-1111-4111-8111-111111111111"

    private fun binding(version: Int = 1, realm: String = "a".repeat(64), pair: String = "b".repeat(64),
                        id: String = device, prev: Long? = (version - 1).toLong()) = buildJsonObject {
        put("version", 1); put("realm", realm); put("deviceId", id); put("pairingIncarnation", pair)
        put("tokenVersion", version); prev?.let { put("previousTokenVersion", it) }
    }

    private fun response(version: Int = 1, identity: JsonElement? = binding(version), renew: Boolean = false,
                         mutate: (JsonObject) -> JsonObject = { it }): JsonObject {
        val base = buildJsonObject {
            put("sessionId", session); put("wsPath", "/api/v2/device-sessions/$session")
            put("deviceToken", "c".repeat(64)); put("tokenVersion", version); put("serverX25519PublicKey", "d".repeat(64))
            put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
            if (renew) put("credentialRotated", true) else { put("deviceId", device); put("rotationIntervalDays", 30); put("issuedAt", 1_700_000_000_000L) }
            identity?.let { put("recoveryBinding", it) }
        }
        return mutate(base)
    }

    private fun initial(key: String? = null) = RecoveryGrantDecoder.pair(origin, device, response(), key)
    private fun rejected(label: String = "", block: () -> Unit) { try { block(); fail("untrusted/inconsistent binding accepted") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }
    private fun signingKey() = Ed25519Keys.resolve(persistedFallbackSeedHex = "11".repeat(32))

    // ---- credentials(): 每个字段形状 ----
    @Test fun credentialFieldShapesAreEnforced() {
        for ((k, v) in listOf("deviceToken" to JsonPrimitive("short"), "serverX25519PublicKey" to JsonPrimitive("z".repeat(64)),
            "tokenVersion" to JsonPrimitive(0), "wsPath" to JsonPrimitive("/api/v2/other"), "heartbeatIntervalSeconds" to JsonPrimitive(14),
            "sessionTimeoutSeconds" to JsonPrimitive(44), "deviceToken" to JsonNull, "tokenVersion" to JsonPrimitive("1"))) {
            rejected("$k=$v") { RecoveryGrantDecoder.pair(origin, device, response(mutate = { JsonObject(it + (k to v)) })) }
        }
    }

    // ---- assertion(): 断言形状 ----
    @Test fun assertionShapeIsEnforced() {
        for (bad in listOf<JsonElement>(
            binding(realm = "short"), binding(pair = "ZZ".repeat(32)), binding(id = "other-device"),
            binding(prev = -1), binding(prev = 1), binding(version = 2), binding(version = 0),
            JsonObject(binding() + ("extra" to JsonPrimitive(1))), JsonObject(binding().filterKeys { it != "realm" }),
            JsonObject(binding() + ("version" to JsonPrimitive(2))), JsonObject(binding() + ("version" to JsonPrimitive("1"))),
            JsonObject(binding() + ("realm" to JsonPrimitive(1))), JsonObject(binding() + ("previousTokenVersion" to JsonPrimitive("0"))),
            JsonPrimitive("not-an-object"), JsonNull,
        )) {
            rejected("binding=$bad") { RecoveryGrantDecoder.pair(origin, device, response(identity = bad)) }
        }
    }

    // ---- pair(): 入参门 ----
    @Test fun pairRejectsBadSigningKeyOriginDeviceAndVersion() {
        rejected { RecoveryGrantDecoder.pair(origin, device, response(), "not-hex") }
        rejected { RecoveryGrantDecoder.pair(origin, device, response(), "A".repeat(64)) }
        // 解码器只要求 origin 本身是合法 HTTPS 源(来源一致性由客户端保证)
        rejected { RecoveryGrantDecoder.pair("http://synthetic.invalid", device, response()) }
        rejected { RecoveryGrantDecoder.pair(origin, device, response(mutate = { JsonObject(it + ("deviceId" to JsonPrimitive("other"))) })) }
        rejected { RecoveryGrantDecoder.pair(origin, device, response(mutate = { JsonObject(it + ("deviceId" to JsonPrimitive(1))) })) }
        rejected { RecoveryGrantDecoder.pair(origin, device, response(version = 2, identity = binding(2))) }
        assertEquals("e".repeat(64), initial("e".repeat(64)).credentials.pairedSigningPublicKeyHex)
        assertNull(initial().credentials.pairedSigningPublicKeyHex)
    }

    // ---- renew(): 入参门与凭据轮换 ----
    @Test fun renewRejectsOriginShapeAndRotationMismatch() {
        val prev = initial()
        rejected("origin drift") { RecoveryGrantDecoder.renew("https://other.invalid", prev, response(2, renew = true)) }
        rejected("extra key") { RecoveryGrantDecoder.renew(origin, prev, response(2, renew = true) { JsonObject(it + ("extra" to JsonPrimitive(1))) }) }
        rejected("credentialRotated absent") { RecoveryGrantDecoder.renew(origin, prev, response(2) { JsonObject(it.filterKeys { k -> k != "credentialRotated" && k != "deviceId" && k != "rotationIntervalDays" && k != "issuedAt" }) }) }
        rejected("credentialRotated string") { RecoveryGrantDecoder.renew(origin, prev, response(2, renew = true) { JsonObject(it + ("credentialRotated" to JsonPrimitive("true"))) }) }
        rejected("credentialRotated false") { RecoveryGrantDecoder.renew(origin, prev, response(2, renew = true) { JsonObject(it + ("credentialRotated" to JsonPrimitive(false))) }) }
        rejected("version not +1") { RecoveryGrantDecoder.renew(origin, prev, response(3, renew = true)) }
        val next = RecoveryGrantDecoder.renew(origin, prev, response(2, renew = true))
        assertEquals(2, next.credentials.tokenVersion); assertEquals(1, next.assertion!!.previousTokenVersion)
    }

    @Test fun renewRejectsAssertionThatDoesNotContinueThePredecessor() {
        val prev = initial()
        for (bad in listOf(binding(2, realm = "c".repeat(64)), binding(2, pair = "c".repeat(64)), binding(2, id = "other-device"), binding(2, prev = 5))) {
            rejected("binding=$bad") { RecoveryGrantDecoder.renew(origin, prev, response(2, identity = bad, renew = true)) }
        }
        // 凭据版本必须恰为前序 +1——这条校验独立于断言连续性:响应不带绑定时只能靠它拦下跳号
        //(变异抽查发现:此前只有带绑定的跳号用例,实际是被断言连续性拦下的,本校验一度无真实覆盖)
        for (jump in listOf(3, 1, 0)) {
            rejected("credentials tokenVersion=$jump") { RecoveryGrantDecoder.renew(origin, prev, response(jump, identity = null, renew = true)) }
        }
        // 恰为 +1 且不带绑定 → 凭据续期成立,但没有历史断言可继承
        assertEquals(2, RecoveryGrantDecoder.renew(origin, prev, response(2, identity = null, renew = true)).credentials.tokenVersion)
        // 前序授权没有断言 → 新响应不得凭空获得历史资格
        val fresh = RecoveryGrantDecoder.pair(origin, device, response(identity = null))
        rejected { RecoveryGrantDecoder.renew(origin, fresh, response(2, renew = true)) }
        // 前序 tokenVersion 已到 Int.MAX_VALUE → 不能再 +1
        val exhausted = AuthenticatedRecoveryGrant(origin, prev.credentials.copy(tokenVersion = Int.MAX_VALUE), prev.assertion)
        rejected { RecoveryGrantDecoder.renew(origin, exhausted, response(2, renew = true)) }
        assertNull(RecoveryGrantDecoder.renew(origin, prev, response(2, identity = null, renew = true)).assertion)
    }

    // ---- recoveryOrigin(): 精确 HTTPS 源 ----
    @Test fun originMustBeAnExactHttpsOrigin() {
        assertEquals("https://synthetic.invalid", recoveryOrigin("https://synthetic.invalid").toString().removeSuffix("/"))
        for (bad in listOf("http://synthetic.invalid", "https://u:p@synthetic.invalid", "https://synthetic.invalid/api",
            "https://synthetic.invalid?x=1", "https://synthetic.invalid#f", "wss://synthetic.invalid", "synthetic.invalid")) rejected(bad) { recoveryOrigin(bad) }
        // 回环主机名本身是合法的 HTTPS 源（裸 IP 才被端点策略拒绝）
        assertEquals("https://localhost", recoveryOrigin("https://localhost").toString().removeSuffix("/"))
    }

    // ---- RecoveryPairingClient: 不触网的入参门 ----
    @Test fun clientConstructorRejectsNonExactOrigins() {
        for (bad in listOf("http://synthetic.invalid", "https://u:p@synthetic.invalid", "https://synthetic.invalid/api", "https://synthetic.invalid?x=1")) rejected(bad) { RecoveryPairingClient(bad) }
        assertEquals("https://synthetic.invalid", RecoveryPairingClient("https://synthetic.invalid").canonicalOrigin)
    }

    @Test fun clientRejectsInvalidPairingRequestBeforeAnyNetworkCall() {
        val client = RecoveryPairingClient(origin)
        rejected { client.pair(PairRequest("12", device, ed25519PublicKeyHex = "e".repeat(64), x25519EphemeralPublicKeyHex = "f".repeat(64))) }
        rejected { client.pair(PairRequest("123456", "x", ed25519PublicKeyHex = "e".repeat(64), x25519EphemeralPublicKeyHex = "f".repeat(64))) }
    }

    @Test fun clientRenewRefusesUnboundSigningIdentityOrOriginBeforeAnyNetworkCall() {
        val client = RecoveryPairingClient(origin)
        val key = signingKey()
        val bound = initial(key.publicHex)
        rejected("identity binding unavailable") { client.renew(initial("e".repeat(64)), key) }
        rejected("origin or signing key mismatch") {
            val elsewhere = AuthenticatedRecoveryGrant("https://other.invalid", bound.credentials, bound.assertion)
            client.renew(elsewhere, key)
        }
        // 栅栏形态的前序：tokenVersion / realm / incarnation 形状不合法 → 在发请求前拒绝
        val creds = bound.credentials
        for (fence in listOf(
            object : RecoveryRenewalPredecessor { override val origin = this@RecoveryGrantDecoderBranchTest.origin; override val credentials = creds.copy(tokenVersion = 0); override val realm = "a".repeat(64); override val pairingIncarnation = "b".repeat(64) },
            object : RecoveryRenewalPredecessor { override val origin = this@RecoveryGrantDecoderBranchTest.origin; override val credentials = creds; override val realm = "short"; override val pairingIncarnation = "b".repeat(64) },
            object : RecoveryRenewalPredecessor { override val origin = this@RecoveryGrantDecoderBranchTest.origin; override val credentials = creds; override val realm = "a".repeat(64); override val pairingIncarnation = "" },
        )) rejected("fence") { client.renew(fence, key) }
    }
}
