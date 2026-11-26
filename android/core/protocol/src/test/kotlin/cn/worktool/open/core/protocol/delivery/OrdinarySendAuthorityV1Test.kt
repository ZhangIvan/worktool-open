/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.delivery

import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.crypto.Digests
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * OrdinarySendAuthorityV1.parse() 的逐条校验规则（2026-11-26 协议分支覆盖率补测）。
 * 合成输入；每条用例只破坏一处、对应源码里一条独立的拒绝条件。
 */
class OrdinarySendAuthorityV1Test {
    private val device = "synthetic-device"
    private val endpoint = "https://synthetic.invalid"
    private val owner = "a".repeat(64)
    private val now = 1_700_000_100_000L
    private val createdAt = now - 60_000L
    private val field = OrdinarySendAuthorityV1.FIELD

    private fun meta(tokenVersion: Int = 1, ts: Long = createdAt, commandId: String = "commd-1") =
        FrameMeta(ver = 2, ts = ts, nonce = "n", hmac = "h", seq = 1, eventId = "e", commandId = commandId, tokenVersion = tokenVersion)

    /** 摘要占位的指令载荷；传输字段（epoch/ts/originalCreatedAt/戳）不参与载荷摘要。 */
    private fun item(
        createdAt: Long = this.createdAt,
        expiresAt: Long = createdAt + OrdinarySendAuthorityV1.TTL_MILLIS,
        epoch: JsonPrimitive? = JsonPrimitive(1),
        ts: Long = createdAt,
        originalCreatedAt: JsonPrimitive? = JsonPrimitive(createdAt),
    ): JsonObject = buildJsonObject {
        put("type", 203); put("ts", ts)
        if (originalCreatedAt != null) put("originalCreatedAt", originalCreatedAt)
        if (epoch != null) put("epoch", epoch)
        put(field, buildJsonObject {
            put("version", 1); put("deviceId", device); put("tokenVersion", 1)
            put("ownerDigest", owner); put("createdAt", createdAt); put("expiresAt", expiresAt)
            put("payloadDigest", "0".repeat(64))
        })
    }

    private fun stampOf(item: JsonObject) = item.getValue(field) as JsonObject
    private fun withStamp(item: JsonObject, mutate: (JsonObject) -> JsonObject) = JsonObject(item + (field to mutate(stampOf(item))))

    /** 重算摘要，使「摘要不一致」以外的条件成为唯一被测条件。 */
    private fun seal(item: JsonObject): JsonObject =
        withStamp(item) { JsonObject(it + ("payloadDigest" to JsonPrimitive(OrdinarySendAuthorityV1.payloadDigest(item)))) }

    private fun sealed(mutate: (JsonObject) -> JsonObject = { it }) = seal(mutate(item()))
    private fun sealedStamp(mutate: (JsonObject) -> JsonObject) = seal(withStamp(item(), mutate))

    private fun parse(item: JsonObject, meta: FrameMeta = meta(), now: Long = this.now) =
        OrdinarySendAuthorityV1.parse(item, meta, device, endpoint, now)

    @Test fun validStampProducesClaimWithEndpointDigest() {
        val claim = parse(sealed())!!
        assertEquals("commd-1", claim.commandId)
        assertEquals(owner, claim.ownerDigest)
        assertEquals(1, claim.tokenVersion)
        assertEquals(createdAt, claim.createdAt)
        assertEquals(createdAt + OrdinarySendAuthorityV1.TTL_MILLIS, claim.expiresAt)
        assertEquals(Digests.sha256Hex(endpoint.toByteArray(Charsets.UTF_8)), claim.endpointDigest)
        assertEquals(OrdinarySendAuthorityV1.payloadDigest(item()), claim.payloadDigest)
    }

    @Test fun transportFieldsDoNotAffectPayloadDigestButBusinessFieldsDo() {
        val base = OrdinarySendAuthorityV1.payloadDigest(item())
        assertEquals(base, OrdinarySendAuthorityV1.payloadDigest(item(epoch = JsonPrimitive(9), ts = createdAt + 5, originalCreatedAt = JsonPrimitive(1))))
        assertEquals("epoch 缺失也不改变载荷摘要（传输字段）", base, OrdinarySendAuthorityV1.payloadDigest(item(epoch = null)))
        assertNotEquals(base, OrdinarySendAuthorityV1.payloadDigest(JsonObject(item() + ("titleList" to JsonPrimitive("x")))))
    }

    @Test fun missingOrNonObjectStampIsRejected() {
        assertNull(parse(JsonObject(item().filterKeys { it != field })))
        assertNull(parse(JsonObject(item() + (field to JsonPrimitive("x")))))
        assertNull(parse(JsonObject(item() + (field to kotlinx.serialization.json.JsonArray(emptyList())))))
    }

    @Test fun stampFieldSetMustMatchExactly() {
        assertNull(parse(sealedStamp { JsonObject(it + ("extra" to JsonPrimitive(1))) }))
        assertNull(parse(sealedStamp { JsonObject(it.filterKeys { k -> k != "expiresAt" }) }))
    }

    @Test fun stampVersionMustBeTheIntegerOne() {
        assertNull(parse(sealedStamp { JsonObject(it + ("version" to JsonPrimitive(2))) }))
        assertNull(parse(sealedStamp { JsonObject(it + ("version" to JsonPrimitive("1"))) }))
        assertNull(parse(sealedStamp { JsonObject(it.filterKeys { k -> k != "version" }) }))
    }

    @Test fun commandTypeMustBe203() {
        assertNull(parse(sealed { JsonObject(it + ("type" to JsonPrimitive(204))) }))
        assertNull(parse(sealed { JsonObject(it.filterKeys { k -> k != "type" }) }))
    }

    @Test fun deviceIdMustMatchTheVerifiedDevice() {
        assertNull(parse(sealedStamp { JsonObject(it + ("deviceId" to JsonPrimitive("other-device"))) }))
    }

    @Test fun tokenVersionMustMatchTheFrameAsANumber() {
        assertNull(parse(sealed(), meta = meta(tokenVersion = 2)))
        assertNull(parse(sealedStamp { JsonObject(it + ("tokenVersion" to JsonPrimitive("1"))) }))
    }

    @Test fun blankCommandIdIsRejected() {
        assertNull(parse(sealed(), meta = meta(commandId = "")))
    }

    @Test fun createdAtMustBePresentAsANumber() {
        assertNull(parse(sealedStamp { JsonObject(it.filterKeys { k -> k != "createdAt" }) }))
        assertNull(parse(sealedStamp { JsonObject(it + ("createdAt" to JsonNull)) }))
        assertNull(parse(sealedStamp { JsonObject(it + ("createdAt" to JsonPrimitive("1700000000000"))) }))
    }

    @Test fun expiresAtMustBePresentAsANumber() {
        assertNull(parse(sealedStamp { JsonObject(it.filterKeys { k -> k != "expiresAt" }) }))
        assertNull(parse(sealedStamp { JsonObject(it + ("expiresAt" to JsonPrimitive("x"))) }))
    }

    @Test fun timeWindowMustBeOpenAndNotAfterTheFrameTimestamp() {
        assertNull("createdAt <= 0", parse(sealed { item(createdAt = 0) }, now = now))
        assertNull("createdAt > now", parse(sealed { item(createdAt = now + 1) }, now = now))
        assertNull("createdAt > meta.ts", parse(sealed { item(createdAt = now - 1) }, meta = meta(ts = now - 2), now = now))
        assertNull("now >= expiresAt", parse(sealed(), now = createdAt + OrdinarySendAuthorityV1.TTL_MILLIS))
    }

    @Test fun ttlMustBeExactlyOneDay() {
        assertNull(parse(sealedStamp { JsonObject(it + ("expiresAt" to JsonPrimitive(createdAt + OrdinarySendAuthorityV1.TTL_MILLIS + 1))) }))
    }

    @Test fun transportTimestampsMustEchoTheStampCreatedAt() {
        assertNull("ts drift", parse(sealed { item(ts = createdAt + 1) }))
        assertNull("originalCreatedAt absent", parse(sealed { item(originalCreatedAt = null) }))
        assertNull("originalCreatedAt drift", parse(sealed { item(originalCreatedAt = JsonPrimitive(createdAt - 1)) }))
    }

    @Test fun epochMustBePresentAndPositive() {
        assertNull("absent", parse(sealed { item(epoch = null) }))
        assertNull("zero", parse(sealed { item(epoch = JsonPrimitive(0)) }))
        assertNull("negative", parse(sealed { item(epoch = JsonPrimitive(-3)) }))
        assertNull("string", parse(sealed { item(epoch = JsonPrimitive("1")) }))
    }

    @Test fun digestsMustBeLowercaseHexOf64Characters() {
        for (bad in listOf<JsonPrimitive>(JsonPrimitive("A".repeat(64)), JsonPrimitive("a".repeat(63)), JsonPrimitive("g".repeat(64)), JsonPrimitive(42))) {
            val ownerBroken = seal(withStamp(item()) { JsonObject(it + ("ownerDigest" to bad)) })
            assertNull("ownerDigest=$bad", parse(ownerBroken))
        }
        assertNull(parse(withStamp(item()) { JsonObject(it + ("payloadDigest" to JsonPrimitive("f".repeat(63)))) }))
    }

    @Test fun payloadDigestMustMatchTheWholeBusinessPayload() {
        // 戳内摘要仍是占位值（形似合法）→ 与载荷摘要不一致
        assertNull(parse(item()))
        // 封印之后再改业务载荷 → 摘要不一致
        assertNull(parse(JsonObject(sealed() + ("roomType" to JsonPrimitive(2)))))
    }
}
