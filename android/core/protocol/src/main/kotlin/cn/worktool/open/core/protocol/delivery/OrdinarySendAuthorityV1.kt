/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.delivery

import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.canonical.Jcs
import cn.worktool.open.core.protocol.crypto.Digests
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

data class OrdinarySendClaim(
    val commandId: String,
    val endpointDigest: String,
    val ownerDigest: String,
    val payloadDigest: String,
    val tokenVersion: Int,
    val createdAt: Long,
    val expiresAt: Long,
)

enum class OrdinarySendOutcome { UNKNOWN, NOT_ATTEMPTED, LOCAL_SENT }

/** Only CAPACITY_EXHAUSTED proves that this command has no retained claim. */
enum class OrdinarySendBeginResult { STARTED, RETAINED_OR_UNAVAILABLE, CAPACITY_EXHAUSTED }

interface OrdinarySendClaimStore {
    fun recoverStarted()
    fun begin(claim: OrdinarySendClaim, now: Long): Boolean
    fun beginResult(claim: OrdinarySendClaim, now: Long): OrdinarySendBeginResult =
        if (begin(claim, now)) OrdinarySendBeginResult.STARTED else OrdinarySendBeginResult.RETAINED_OR_UNAVAILABLE
    fun isStarted(claim: OrdinarySendClaim): Boolean
    fun finish(claim: OrdinarySendClaim, outcome: OrdinarySendOutcome): Boolean
}

object OrdinarySendAuthorityV1 {
    const val FIELD = "sendAuthorityV1"
    const val TTL_MILLIS = 86_400_000L
    private val hashes = Regex("[0-9a-f]{64}")
    private val fields = setOf("version", "deviceId", "tokenVersion", "ownerDigest",
        "createdAt", "expiresAt", "payloadDigest")
    private val transportFields = setOf(FIELD, "epoch", "ts", "originalCreatedAt")

    fun payloadDigest(item: JsonObject): String = sha(Jcs.canonicalize(JsonObject(item.filterKeys { it !in transportFields })))
    private fun sha(value: String) = Digests.sha256Hex(value.toByteArray(Charsets.UTF_8))

    /** Called only on the verified, strictly decoded encrypted command path. */
    fun parse(item: JsonObject, meta: FrameMeta, deviceId: String, endpoint: String, now: Long): OrdinarySendClaim? {
        val stamp = item[FIELD] as? JsonObject ?: return null
        if (stamp.keys != fields || number(stamp, "version") != 1L || number(item, "type") != 203L ||
            text(stamp, "deviceId") != deviceId || number(stamp, "tokenVersion") != meta.tokenVersion.toLong() ||
            meta.commandId.isBlank()
        ) return null
        val createdAt = number(stamp, "createdAt") ?: return null
        val expiresAt = number(stamp, "expiresAt") ?: return null
        if (createdAt <= 0 || createdAt > now || createdAt > meta.ts || now >= expiresAt ||
            expiresAt - createdAt != TTL_MILLIS ||
            number(item, "ts") != createdAt || number(item, "originalCreatedAt") != createdAt ||
            (number(item, "epoch") ?: 0) <= 0
        ) return null
        val owner = text(stamp, "ownerDigest")?.takeIf(hashes::matches) ?: return null
        val digest = text(stamp, "payloadDigest")?.takeIf(hashes::matches) ?: return null
        if (digest != payloadDigest(item)) return null
        return OrdinarySendClaim(meta.commandId, sha(endpoint), owner, digest, meta.tokenVersion, createdAt, expiresAt)
    }

    private fun text(value: JsonObject, key: String) =
        (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun number(value: JsonObject, key: String): Long? =
        (value[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
}
