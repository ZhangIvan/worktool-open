/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.pair

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Wave11 V9 协商面：RecoveryBindingGrant 解析（正例+字段缺失/多字段/坏形状负例）
 * 与 PairResponse 可空扩展（非协商响应无字段仍可解析——既有解析零回归）。
 * 全部合成 64hex 输入，不含真实身份字面量。
 */
class RecoveryBindingGrantTest {

    private val realm = "1a".repeat(32)
    private val incarnation = "2b".repeat(32)
    private val device = "synthetic-device"

    private fun grantJson(
        realm: String = this.realm,
        deviceId: String = device,
        pairingIncarnation: String = incarnation,
        tokenVersion: Int = 1,
        previousTokenVersion: Int = tokenVersion - 1,
        version: Int = 1,
    ): JsonObject = buildJsonObject {
        put("version", version)
        put("realm", realm)
        put("deviceId", deviceId)
        put("pairingIncarnation", pairingIncarnation)
        put("tokenVersion", tokenVersion)
        put("previousTokenVersion", previousTokenVersion)
    }

    private fun pairResponseJson(binding: JsonObject? = grantJson()): String {
        val base = buildJsonObject {
            put("deviceId", device)
            put("sessionId", "11111111-1111-4111-8111-111111111111")
            put("deviceToken", "c".repeat(64))
            put("tokenVersion", 1)
            put("serverX25519PublicKey", "d".repeat(64))
            put("heartbeatIntervalSeconds", 15)
            put("sessionTimeoutSeconds", 45)
            put("rotationIntervalDays", 30)
            put("issuedAt", 1_700_000_000_000L)
            put("wsPath", "/api/v2/device-sessions/11111111-1111-4111-8111-111111111111")
        }
        val merged = JsonObject(base + (binding?.let { "recoveryBinding" to it } ?: return base.toString()))
        return merged.toString()
    }

    @Test
    fun `正例-六字段精确解析`() {
        val grant = RecoveryBindingGrant.fromJsonElement(grantJson(tokenVersion = 3))
        assertEquals(realm, grant.realm)
        assertEquals(device, grant.deviceId)
        assertEquals(incarnation, grant.pairingIncarnation)
        assertEquals(3, grant.tokenVersion)
        assertEquals(2, grant.previousTokenVersion)
    }

    @Test
    fun `负例-字段缺失`() {
        for (missing in grantJson().keys) {
            val incomplete = JsonObject(grantJson().filterKeys { it != missing })
            assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
                RecoveryBindingGrant.fromJsonElement(incomplete)
            }
        }
    }

    @Test
    fun `负例-多余字段`() {
        val extra = JsonObject(grantJson() + ("extra" to kotlinx.serialization.json.JsonPrimitive(1)))
        assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
            RecoveryBindingGrant.fromJsonElement(extra)
        }
    }

    @Test
    fun versionContinuityAndWireTypesAreRequired() {
        val numericString = kotlinx.serialization.json.JsonPrimitive("1")
        for (body in listOf(
            grantJson(version = 2),
            grantJson(tokenVersion = 2, previousTokenVersion = 0),
            JsonObject(grantJson() + ("version" to numericString)),
            JsonObject(grantJson() + ("tokenVersion" to numericString)),
            JsonObject(grantJson() + ("previousTokenVersion" to numericString)),
        )) {
            assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
                RecoveryBindingGrant.fromJsonElement(body)
            }
        }
        for (binding in listOf(grantJson(deviceId = "other-device"), grantJson(tokenVersion = 2))) {
            assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
                PairResponse.fromJsonElement(Json.parseToJsonElement(pairResponseJson(binding)))
            }
        }
    }

    @Test
    fun `负例-形状非法-realm 非 64hex`() {
        for (bad in listOf("xy".repeat(32), "1a".repeat(31), realm.uppercase(), "")) {
            assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
                RecoveryBindingGrant.fromJsonElement(grantJson(realm = bad))
            }
        }
    }

    @Test
    fun `负例-形状非法-incarnation 非 64hex`() {
        assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
            RecoveryBindingGrant.fromJsonElement(grantJson(pairingIncarnation = "2b".repeat(63)))
        }
    }

    @Test
    fun `负例-形状非法-deviceId 与 tokenVersion`() {
        assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
            RecoveryBindingGrant.fromJsonElement(grantJson(deviceId = "short"))
        }
        assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
            RecoveryBindingGrant.fromJsonElement(grantJson(tokenVersion = 0))
        }
    }

    @Test
    fun `PairResponse-非协商响应无字段-recoveryBinding 为 null 且既有解析零回归`() {
        val response = PairResponse.fromJsonElement(Json.parseToJsonElement(pairResponseJson(binding = null)))
        assertNull(response.recoveryBinding)
        assertEquals(device, response.deviceId)
        assertEquals(1, response.tokenVersion)
        assertEquals(15, response.heartbeatIntervalSeconds)
        assertEquals(45, response.sessionTimeoutSeconds)
    }

    @Test
    fun `PairResponse-协商响应携带断言-解析成功`() {
        val response = PairResponse.fromJsonElement(Json.parseToJsonElement(pairResponseJson()))
        val grant = response.recoveryBinding!!
        assertEquals(realm, grant.realm)
        assertEquals(device, grant.deviceId)
        assertEquals(incarnation, grant.pairingIncarnation)
        assertEquals(1, grant.tokenVersion)
    }
}
