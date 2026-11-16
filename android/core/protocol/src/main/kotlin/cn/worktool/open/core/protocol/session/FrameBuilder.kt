/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.session

import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.V2Frame
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * v2 出向帧构造器：分配 eventId/seq/nonce/ts/messageId，按 [FrameAuth] 计算 HMAC
 * （C-9 输入式），可选 AES-256-GCM 加密（encryptType=2）。
 */
class FrameBuilder(
    private val codec: EnvelopeCodec,
    private val deviceToken: () -> ByteArray,
    private val tokenVersion: () -> Int,
    /** null = 仅明文帧（encryptType=0）。 */
    private val crypto: SessionCrypto? = null,
    private val clock: () -> Long,
    /** 出向 seq 分配器（每会话每方向独立；重连 reset）。 */
    private val sequencer: SendSequencer,
    private val random: SecureRandom = SecureRandom(),
) {

    data class BuiltFrame(
        val frame: V2Frame,
        val text: String,
        val eventId: String,
        /**
         * 实际构造/签名帧的协议 payloadDigest（encryptType=2 = 密文 digest，
         * 0 = list 规范化 digest）。503 持久确认记录/probe 必须取本值——不得用
         * 单 bean 哈希或解密重编码后的假定值替代实际 wire digest。
         */
        val payloadDigest: String,
        /**
         * 只读旁路（C1 capture_receipt_v1；口径修订=合同 v1.2 §9-F01，2026-11-11）：
         * [build] 以 `exposePlaintextList = true` 构造时携带**明文 list 中单
         * capture item 的 JSON 原始字节串（无数组包装、无空白）**——即服务端
         * AdmitCapture 摘要输入的同一字节口径（服务端 = GCM 解密 body 的单 item
         * 串，禁止 Marshal 重排）。供调用方按冻结公式
         * SHA256("incoming-text-snapshot-v1:"+item) 计算 capture 回执摘要（与共享
         * golden fixture `protocol/fixtures/capture-receipt-golden.json` 逐字节对齐，
         * root 三方核验）。capture 帧恒单元素 list；非单元素要求旁路 = 构造失败
         * （fail-closed，不猜取哪个元素）。默认 null：不请求旁路的路径序列化
         * 输出与内存面零变化。
         */
        val plaintextCaptureItem: String? = null,
    )

    /**
     * 通用帧构造（心跳 socketType=0 / 上报 socketType=2 / 结果回执 socketType=3）。
     *
     * @param replayEventId 幂等重放形态（spec §5.4.3 + 冻结入站规则 §5.2.4）：指定 =
     *   **同 eventId 重建帧**（载荷逐值一致 → 同 payloadDigest；新 nonce/ts/seq +
     *   重算 HMAC）。原样重发旧帧文本会被网关 ts±30s（4403）/nonce 5min（4402）/
     *   seq 严格递增（4405+903）拒收；python 规范客户端重放即此形态
     *   （test/e2e/run_cross_e2e.py send_exec_result）。null = 新帧新 eventId。
     * @param exposePlaintextList 只读旁路开关（C1）：true = [BuiltFrame.plaintextCaptureItem]
     *   携带明文 list 单 capture item JSON 串（v1.2 §9-F01 口径）。不改变帧序列化
     *   输出（text/frame/digest 均不受影响）。
     */
    fun build(
        socketType: Int,
        commandId: String = "",
        apiSend: Int? = null,
        list: List<WeworkMessageBean> = emptyList(),
        encrypt: Boolean = false,
        replayEventId: String? = null,
        reliablePayload: kotlinx.serialization.json.JsonArray? = null,
        exposePlaintextList: Boolean = false,
    ): BuiltFrame {
        require(reliablePayload == null || (encrypt && crypto != null && replayEventId == null)) { "Reliable attempts require encryption and fresh identity" }
        val eventId = replayEventId ?: UUID.randomUUID().toString()
        val seq = sequencer.next()
        val ts = clock()
        val nonce = newNonce()
        val token = deviceToken()

        val listElement = reliablePayload ?: codec.listElement(list)
        // 旁路（v1.2 §9-F01）：单 capture item 原始字节串（无数组包装）。JsonElement
        // 树的默认编码 = SessionCrypto.encryptList 内部同一形态，故 item 串是
        // encryptList 输入串去掉最外层数组括号的逐字节子串（capture 帧恒单元素）。
        val plaintextBypass = if (exposePlaintextList) {
            val single = listElement.singleOrNull()
                ?: error("capture receipt digest bypass requires a single-item list")
            single.toString()
        } else {
            null
        }
        val encryptedList: String?
        val payloadDigest: String
        if (encrypt && crypto != null) {
            encryptedList = crypto.encryptList(listElement, seq, eventId, ts)
            payloadDigest = FrameAuth.payloadDigestOfEncrypted(encryptedList)
        } else {
            encryptedList = null
            payloadDigest = FrameAuth.payloadDigestOfList(listElement)
        }
        val hmac = FrameAuth.hmacHex(token, commandId, eventId, seq, ts, nonce, payloadDigest)
        val frame = V2Frame(
            socketType = socketType,
            messageId = codec.newMessageId(LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault())),
            meta = FrameMeta(
                ver = 2,
                ts = ts,
                nonce = nonce,
                hmac = hmac,
                seq = seq,
                eventId = eventId,
                commandId = commandId,
                tokenVersion = tokenVersion(),
            ),
            apiSend = apiSend,
            list = if (encryptedList == null) list else emptyList(),
            listPresent = encryptedList == null,
            encryptedList = encryptedList,
            encryptType = if (encryptedList == null) 0 else 2,
        )
        return BuiltFrame(frame, codec.encodeV2(frame), eventId, payloadDigest, plaintextCaptureItem = plaintextBypass)
    }

    /**
     * 会话 hello 首帧（protocol/spec.md §5.4.1：空载荷帧，seq 恒 1，
     * payloadDigest = SHA-256(空字节串)）。
     */
    fun buildHello(
        deviceId: String,
        lastEpoch: Long,
        lastReceivedSeq: Long,
        clientVersion: String,
        encryptTypeMax: Int,
        commands: List<Int>,
        reliableIngest: String? = null,
        ordinarySendAuthority: Boolean = false,
    ): String {
        val eventId = UUID.randomUUID().toString()
        val seq = sequencer.next()
        val ts = clock()
        val nonce = newNonce()
        val digest = FrameAuth.payloadDigestOfList(null)
        val hmac = FrameAuth.hmacHex(deviceToken(), "", eventId, seq, ts, nonce, digest)
        return buildJsonObject {
            put("type", "hello")
            put("deviceId", deviceId)
            put("tokenVersion", tokenVersion())
            put("lastEpoch", lastEpoch)
            put("lastReceivedSeq", lastReceivedSeq)
            put("capabilities", buildJsonObject {
                reliableIngest?.let { put("reliableIngest", it) }
                if (ordinarySendAuthority) put("sendAuthorityV1", true)
                put("clientVersion", clientVersion)
                put("encryptTypeMax", encryptTypeMax)
                put(
                    "commands",
                    kotlinx.serialization.json.JsonArray(commands.map { JsonPrimitive(it) }),
                )
            })
            put("meta", buildJsonObject {
                put("ver", 2)
                put("ts", ts)
                put("nonce", nonce)
                put("hmac", hmac)
                put("seq", seq)
                put("eventId", eventId)
                put("commandId", "")
                put("tokenVersion", tokenVersion())
            })
        }.let { codec.json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), it) }
    }

    /** 心跳帧（socketType=0，空载荷）。 */
    fun buildHeartbeat(): BuiltFrame = build(socketType = MessageTypes.SOCKET_HEART_BEAT, apiSend = 0)

    /** 指令执行结果回执（socketType=3，回填 commandId）。 */
    fun buildExecResult(commandId: String, vararg payload: WeworkMessageBean): BuiltFrame =
        build(socketType = MessageTypes.SOCKET_RAW_CONFIRM, commandId = commandId, apiSend = 1, list = payload.toList())

    private fun newNonce(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return Hex.encode(bytes)
    }
}
