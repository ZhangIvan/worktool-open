/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.pair

import cn.worktool.open.core.protocol.EnvelopeDecodeException
import cn.worktool.open.core.protocol.validation.PairRequestValidator
import cn.worktool.open.core.protocol.validation.PairResponseValidator
import cn.worktool.open.core.protocol.validation.Patterns
import cn.worktool.open.core.protocol.validation.SchemaViolation
import cn.worktool.open.core.protocol.validation.intOf
import cn.worktool.open.core.protocol.validation.longOf
import cn.worktool.open.core.protocol.validation.stringOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 配对请求（pair-request.schema.json，spec §5.1.2）。 */
data class PairRequest(
    val pairingCode: String,
    val deviceId: String,
    val deviceName: String? = null,
    /** Ed25519 签名公钥（32 字节小写 hex；与临时公钥分列两字段，docs/02 §5 冻结）。 */
    val ed25519PublicKeyHex: String,
    /** X25519 临时公钥（32 字节小写 hex；每次配对/重协商新生成）。 */
    val x25519EphemeralPublicKeyHex: String,
) {
    fun toJsonElement(): JsonObject = buildJsonObject {
        put("pairingCode", pairingCode)
        put("deviceId", deviceId)
        deviceName?.let { put("deviceName", it) }
        put("ed25519PublicKey", ed25519PublicKeyHex)
        put("x25519EphemeralPublicKey", x25519EphemeralPublicKeyHex)
    }

    companion object {
        fun fromJsonElement(element: JsonElement): PairRequest {
            val obj = element as? JsonObject
                ?: throw EnvelopeDecodeException("配对请求必须是 JSON 对象")
            return PairRequest(
                pairingCode = obj.stringOf("pairingCode")
                    ?: throw EnvelopeDecodeException("pairingCode 必含"),
                deviceId = obj.stringOf("deviceId") ?: throw EnvelopeDecodeException("deviceId 必含"),
                deviceName = obj.stringOf("deviceName"),
                ed25519PublicKeyHex = obj.stringOf("ed25519PublicKey")
                    ?: throw EnvelopeDecodeException("ed25519PublicKey 必含"),
                x25519EphemeralPublicKeyHex = obj.stringOf("x25519EphemeralPublicKey")
                    ?: throw EnvelopeDecodeException("x25519EphemeralPublicKey 必含"),
            )
        }
    }
}

/**
 * 协商式配对的可靠面身份断言（Wave11 RELIABLE-PLANE-DESIGN §1.1/§3.1）。
 *
 * 服务端仅在请求携 `X-WorkTool-Recovery-Binding: 1`（协商）时返回该字段——
 * 字段出现性=协商性。realm=服务器 `recovery_authority.realm`（=客户端 ReliableScope.scope）；
 * pairingIncarnation=配对代际（重配对换新、续约保留）；tokenVersion 与同响应凭据同源。
 * 解析器校验字段集精确（多/缺字段一律拒收），形状校验在 init 强制。
 */
data class RecoveryBindingGrant(
    val realm: String,
    val deviceId: String,
    val pairingIncarnation: String,
    val tokenVersion: Int,
) {
    init {
        require(Patterns.HEX64_LOWER.matches(realm)) { "recoveryBinding.realm 必须为 64 位小写 hex" }
        require(Patterns.HEX64_LOWER.matches(pairingIncarnation)) { "recoveryBinding.pairingIncarnation 必须为 64 位小写 hex" }
        require(Patterns.DEVICE_ID.matches(deviceId)) { "recoveryBinding.deviceId 形状非法" }
        require(tokenVersion >= 1) { "recoveryBinding.tokenVersion 必须 >= 1" }
    }

    companion object {
        private val FIELD_SET = setOf("realm", "deviceId", "pairingIncarnation", "tokenVersion")

        fun fromJsonElement(element: JsonElement): RecoveryBindingGrant {
            val obj = element as? JsonObject
                ?: throw EnvelopeDecodeException("recoveryBinding 必须是 JSON 对象")
            if (obj.keys != FIELD_SET) {
                throw EnvelopeDecodeException("recoveryBinding 字段集不精确: ${obj.keys.sorted()}")
            }
            fun text(name: String): String =
                obj.stringOf(name) ?: throw EnvelopeDecodeException("recoveryBinding 缺少 $name")
            val tokenVersion = obj.intOf("tokenVersion")
                ?: throw EnvelopeDecodeException("recoveryBinding.tokenVersion 必含")
            return try {
                RecoveryBindingGrant(
                    realm = text("realm"),
                    deviceId = text("deviceId"),
                    pairingIncarnation = text("pairingIncarnation"),
                    tokenVersion = tokenVersion,
                )
            } catch (e: IllegalArgumentException) {
                throw EnvelopeDecodeException("recoveryBinding 形状非法: ${e.message}")
            }
        }
    }
}

/** 配对响应（pair-response.schema.json，spec §5.1.3）。 */
data class PairResponse(
    val deviceId: String,
    val sessionId: String,
    val deviceTokenHex: String,
    val tokenVersion: Int,
    val serverX25519PublicKeyHex: String,
    val heartbeatIntervalSeconds: Int = 15,
    val sessionTimeoutSeconds: Int = 45,
    val rotationIntervalDays: Int = 30,
    val issuedAt: Long,
    val wsPath: String,
    /**
     * 可靠面身份断言：仅协商式配对（请求头 `X-WorkTool-Recovery-Binding: 1`）时
     * 服务端返回；非协商响应无此字段仍可解析（null）。解析容错保持：手工逐字段
     * 读取不依赖 pairJson 的 ignoreUnknownKeys 配置。
     */
    val recoveryBinding: RecoveryBindingGrant? = null,
) {
    companion object {
        fun fromJsonElement(element: JsonElement): PairResponse {
            val obj = element as? JsonObject
                ?: throw EnvelopeDecodeException("配对响应必须是 JSON 对象")
            fun req(name: String): String =
                obj.stringOf(name) ?: throw EnvelopeDecodeException("配对响应缺少 $name")
            return PairResponse(
                deviceId = req("deviceId"),
                sessionId = req("sessionId"),
                deviceTokenHex = req("deviceToken"),
                tokenVersion = obj.intOf("tokenVersion")
                    ?: throw EnvelopeDecodeException("tokenVersion 必含"),
                serverX25519PublicKeyHex = req("serverX25519PublicKey"),
                heartbeatIntervalSeconds = obj.intOf("heartbeatIntervalSeconds") ?: 15,
                sessionTimeoutSeconds = obj.intOf("sessionTimeoutSeconds") ?: 45,
                rotationIntervalDays = obj.intOf("rotationIntervalDays") ?: 30,
                issuedAt = obj.longOf("issuedAt") ?: throw EnvelopeDecodeException("issuedAt 必含"),
                wsPath = req("wsPath"),
                recoveryBinding = obj["recoveryBinding"]?.let { RecoveryBindingGrant.fromJsonElement(it) },
            )
        }
    }
}

/** 校验入口（夹具正反例复用）。 */
object PairSchemas {
    fun validateRequest(request: PairRequest): List<SchemaViolation> =
        PairRequestValidator.validate(request.toJsonElement())

    fun validateResponse(responseJson: JsonElement): List<SchemaViolation> =
        PairResponseValidator.validate(responseJson)
}

/** 配对/会话 HTTP 异常（含服务端错误语义，spec §5.1.2 拒绝条件）。 */
class PairingException(
    message: String,
    val httpCode: Int? = null,
    val errorCode: String? = null,
) : Exception(message)

internal val pairJson = Json { encodeDefaults = false; ignoreUnknownKeys = false }

/** 协商式配对/重协商请求头（Wave11 §3.1：字段出现性=协商性）。 */
const val RECOVERY_BINDING_HEADER = "X-WorkTool-Recovery-Binding"
