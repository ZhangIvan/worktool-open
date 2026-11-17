/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.delivery.AtLeastOnceQueue
import cn.worktool.open.core.protocol.delivery.JournalState
import cn.worktool.open.core.protocol.delivery.JournalStore
import cn.worktool.open.core.protocol.ControlFrame
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.FrameVerifier
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import cn.worktool.open.core.protocol.transport.BackoffPolicy
import cn.worktool.open.core.protocol.transport.OkHttpWsTransport
import cn.worktool.open.core.protocol.transport.ReconnectingWsClient
import cn.worktool.open.core.protocol.transport.Scheduler
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.PrivateKey
import cn.worktool.open.core.protocol.reliable.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * core:protocol 对外门面（T2.2）。
 *
 * 两个入口：
 * - [v1Compat]：上游兼容通道 `{host}/webserver/wework/{robotId}`（心跳 5s 裸 `{"type":11}`，
 *   onOpen 发 `{"td":<ms>}`，重连 5s→600s；鉴权薄弱是已知事实，仅迁移用，spec §2）；
 * - [v2Session]：v2 安全会话（配对凭据 + 逐帧 HMAC + AES-256-GCM；心跳 15s / 失联 45s）。
 *
 * 真机联调（D1 RIG 通道）= T2.5 deferred；本层交付 JVM 可测的协议语义。
 */
object ProtocolClient {
    /** v2 客户端能力声明（hello.capabilities）。 */
    data class Capabilities(
        val clientVersion: String,
        val encryptTypeMax: Int = 2,
        val commands: List<Int>,
        val ordinarySendAuthority: Boolean = false,
    )

    /** v1 兼容客户端。 */
    class V1Compat(
        wsUrl: String,
        scheduler: Scheduler,
        clock: () -> Long,
        onMessage: (WireMessage) -> Unit,
        httpClient: okhttp3.OkHttpClient = OkHttpWsTransport.defaultClient(),
        transportFactory: cn.worktool.open.core.protocol.transport.WsTransport.Factory? = null,
    ) {
        private val codec = EnvelopeCodec()
        private val ws: ReconnectingWsClient = ReconnectingWsClient(
            transportFactory = transportFactory ?: OkHttpWsTransport.Factory(httpClient),
            urlProvider = { wsUrl },
            greeting = { codec.connectionHelloJson(clock()) },
            onServerMessage = { text -> onMessage(codec.decode(text)) },
            heartbeatFrame = { codec.bareHeartbeatJson() },
            heartbeatIntervalMillis = 5_000,
            inactivityTimeoutMillis = null,
            backoff = BackoffPolicy.v1(),
            scheduler = scheduler,
            clock = clock,
        )

        fun start() = ws.start()
        fun stop() = ws.stop()
        fun send(envelope: V1Envelope): Boolean = ws.send(codec.encodeV1(envelope))
    }

    /**
     * v2 安全会话客户端。
     *
     * @param credentials 配对/重协商签发的凭据（tokenVersion 变化由外部重协商后替换实例）
     * @param sessionCrypto encryptType=2 会话密钥（null = 仅明文帧）
     * @param journal AtLeastOnce 出向 journal（SQLite 实现 = core:protocol-android）
     * @param onCommand 已验帧回调（duplicateReAck=true 时幂等回执原确认，不重复副作用）
     * @param onRejected 拒帧回调（shouldClose=true 的鉴权类失败已自动断连；
     *   4404 → 外部按 §5.5 走重协商/强制重配对）
     */
    class V2Session(
        private val credentials: DeviceCredentials,
        private val baseUrl: String,
        sessionCrypto: SessionCrypto?,
        private val journal: JournalStore?,
        private val scheduler: Scheduler,
        private val clock: () -> Long,
        private val capabilities: Capabilities,
        /** hello.lastEpoch：journal 已应用的最小命令 epoch（端侧拒旧水位）。 */
        private val lastEpoch: () -> Long = { 0L },
        /** hello.lastReceivedSeq：端侧持久确认的最高入向 seq（服务端从此值 +1 补发）。 */
        private val lastReceivedSeq: () -> Long = { 0L },
        onCommand: (V2Frame, JsonElement, duplicateReAck: Boolean) -> Unit,
        onRejected: (FrameVerifier.Verification.Rejected) -> Unit,
        /** hello_ack 通过全链校验后的回调（T3.4，spec §5.7：会话建立信号；resumeFromSeq/serverTime 可读）。 */
        onHelloAck: ((ControlFrame) -> Unit)? = null,
        httpClient: okhttp3.OkHttpClient = OkHttpWsTransport.defaultClient(),
        transportFactory: cn.worktool.open.core.protocol.transport.WsTransport.Factory? = null,
        /**
         * 会话重建密钥重派器（2026-11-04 会话 9g 主根因修复）：服务端每个会话行
         * 独立 X25519 密钥对，重建会话后旧 [SessionCrypto] 必然解不开新帧——
         * 拨新 wsPath 前以响应内新 sessionId+serverX25519PublicKey 重派密钥
         * （设备保留配对时同一 ephemeral 私钥；null = 沿用初始 crypto 的旧行为）。
         */
        private val cryptoRebuilder: ((sessionId: String, serverX25519PublicKeyHex: String) -> SessionCrypto?)? = null,
        /**
         * 凭据重协商签名器（2026-11-04 会话 21 根因修复）：服务端凭据注册表为进程
         * 内存（重启即失忆，仅存 TokenHash 无法恢复明文）→ 重建 POST 返回
         * 401 RENEGOTIATION_REQUIRED。提供者返回 hex Ed25519(UTF-8(deviceId|ts|nonce))
         * （spec §5.5.1，复用配对注册签名公钥）；null = 不自愈（fallback 重试，历史行为）。
         */
        private val renegotiationSigner: ((deviceId: String, ts: Long, nonce: String) -> String)? = null,
        /** 传输层事件观察口（断连原因/会话重建留痕；诊断面，不参与控制流）。 */
        private val onTransportEvent: ((String) -> Unit)? = null,
        /**
         * 可靠面协商绑定（Wave11 §3.1，Lab 装配位驱动）：true 时重建/重协商 POST
         * 附 `X-WorkTool-Recovery-Binding: 1`；false = 普通路径零改动（无头）。
         */
        private val recoveryBindingRequested: Boolean = false,
        /** One response owns both the persisted credential CAS and its matching recovery binding. */
        private val commitRecoveryRenewal: ((DeviceCredentials, DeviceCredentials, RecoveryBindingGrant?) -> Boolean)? = null,
        /** Invoked after the old transport is stopped, with crypto derived solely from this response. */
        private val onRecoveryRenewalFinished: ((DeviceCredentials, SessionCrypto?, Boolean) -> Unit)? = null,
        val reliableMode: ReliableMode? = null,
        private val captureBoundary:Any=Any(),
        private val persistRenewedCredentials: ((DeviceCredentials, DeviceCredentials) -> Unit)? = null,
    ) {
        private val httpClient = httpClient
        private val codec = EnvelopeCodec(allowReliableWrappers = reliableMode != null)
        private val reliableLock = Any()
        private var reliableStopped = true
        private var retryHandle: cn.worktool.open.core.protocol.transport.Cancellable? = null
        private val sendSequencer = SendSequencer()

        /**
         * 凭据（var：401 重协商换发后本类内原位换新 token/tokenVersion，verifier/
         * builder 经 `activeCredentials` 属性引用读取即见新值；spec §5.5.1）。
         */
        @Volatile private var activeCredentials = credentials
        private var logUploadCredentialInvalidated = false

        /** An externally announced rotation must not leave uploads using old credentials. */
        fun invalidateLogUploadAuthorization() = synchronized(reliableLock) {
            logUploadCredentialInvalidated = true
        }

        // 会话 21b：最近一次 WS 关闭码（4404 tokenVersion 校验失败 → 下轮 rebuild
        // 预携重协商材料；重协商自愈此前只挂 HTTP 401，凭据轮换场景 POST 仍 201
        // 而拒绝发生在帧层——真机 09:41-09:51 六连 4404 死循环实证）。
        private var lastWsCloseCode: Int? = null
        private var activeCrypto: SessionCrypto? = sessionCrypto
        private var verifier = FrameVerifier(
            strictReliable = reliableMode != null,            codec = codec,
            deviceToken = { activeCredentials.deviceToken },
            tokenVersion = { activeCredentials.tokenVersion },
            crypto = activeCrypto,
            clock = clock,
        )
        private var builder = FrameBuilder(
            codec = codec,
            deviceToken = { activeCredentials.deviceToken },
            tokenVersion = { activeCredentials.tokenVersion },
            crypto = activeCrypto,
            clock = clock,
            sequencer = sendSequencer,
        )

        /**
         * 重建会话后重派密钥（urlProvider 线程于拨号新 wsPath 前调用；此后
         * greeting/hello 与入向解密都走新 crypto——hello 在新连接首帧构造，
         * 时序上必然晚于本调用）。verifier/builder 持有 crypto 值引用 → 整体重建。
         */
        private fun refreshSessionCrypto(newCrypto: SessionCrypto) {
            activeCrypto = newCrypto
            verifier = FrameVerifier(
            strictReliable = reliableMode != null,                codec = codec,
                deviceToken = { activeCredentials.deviceToken },
                tokenVersion = { activeCredentials.tokenVersion },
                crypto = newCrypto,
                clock = clock,
            )
            builder = FrameBuilder(
                codec = codec,
                deviceToken = { activeCredentials.deviceToken },
                tokenVersion = { activeCredentials.tokenVersion },
                crypto = newCrypto,
                clock = clock,
                sequencer = sendSequencer,
            )
        }

        /** 出向 AtLeastOnce 队列（journal 为 null 时退化为直接发送）。 */
        private val queue: AtLeastOnceQueue? = journal?.takeIf { reliableMode == null }?.let {
            AtLeastOnceQueue(it, OutboundSinkWs(), replayAllowed = ::ordinaryReplayAllowed, refreshForResend = ::rebuildForResend)
        }

        /**
         * 一次性 wsPath 消耗标记（2026-11-03 重连拨死 URL 修复）：
         * 配对签发的 wsPath 绑定单次 sessionId——首连后即失效（服务端会话结束/超时后
         * 旧路径 404）。true = 已尝试使用 wsPath（包括首次握手失败） → urlProvider 改拨
         * 会话重建入口 /api/v2/device-sessions（服务端按持久凭据重开 deviceId 会话）。
         */
        @Volatile
        private var wsPathUsedAndExpired = false

        private val ws: ReconnectingWsClient = ReconnectingWsClient(
            transportFactory = transportFactory ?: OkHttpWsTransport.Factory(httpClient),
            urlProvider = {
                // 2026-11-03 重连修复 v2（会话 4/5 根因）：
                // v1 修复（a3b29e0）重连拨 `/api/v2/device-sessions`——但这是 POST 端点（创建会话）
                // 不是 WS upgrade 路径。重连永远 404。v2 修复：**同步 POST 创建新会话**拿到新
                // sessionId → 拨新 wsPath。首连仍优先用配对 wsPath（零额外 RTT）。
                val wsPath = activeCredentials.wsPath
                if (wsPath != null && !wsPathUsedAndExpired) {
                    wsPathUsedAndExpired = true
                    baseUrl.trimEnd('/') + wsPath
                } else {
                    rebuildSessionUrl()
                }
            },
            greeting = {
                // 出向计数器在构造 hello **前**复位（spec §5.4.1/§5.4.2：hello seq 恒 1，
                // 后续帧自 2 连续 +1；服务端每连接从 1 起算消费 seq）。此前复位点在
                // onConnected（hello 之后）——首连 hello 之后的帧会重发 seq=1、重连时
                // hello 会带着旧计数（>1），两种形态都会被网关 4405 拒收（CR T34-01）。
                // encryptTypeMax 动态取值（W-M6 自持 ephemeral）：重建升级后新连接
                // hello 须声明 2，否则服务端按首连声明 0 拒收加密帧。
                sendSequencer.reset()
                builder.buildHello(
                    deviceId = activeCredentials.deviceId,
                    lastEpoch = lastEpoch(),
                    lastReceivedSeq = lastReceivedSeq(),
                    clientVersion = capabilities.clientVersion,
                    encryptTypeMax = if (activeCrypto != null) {
                        maxOf(capabilities.encryptTypeMax, 2)
                    } else {
                        capabilities.encryptTypeMax
                    },
                    commands = capabilities.commands,
                    reliableIngest = reliableMode?.let { RELIABLE_PROTOCOL },
                    ordinarySendAuthority = reliableMode == null && capabilities.ordinarySendAuthority,
                ).also { hello ->
                    reliableMode?.beginHello((codec.decode(hello) as WireMessage.Control).control.meta.eventId)
                }
            },
            onServerMessage = { text -> handleInbound(text, onCommand, onRejected, onHelloAck) },
            heartbeatFrame = { builder.buildHeartbeat().text },
            heartbeatIntervalMillis = (activeCredentials.heartbeatIntervalSeconds * 1000).toLong(),
            inactivityTimeoutMillis = (activeCredentials.sessionTimeoutSeconds * 1000).toLong(),
            backoff = BackoffPolicy.v2(),
            scheduler = scheduler,
            clock = clock,
            strictSendLock = reliableLock,
            onConnected = {
                // 出向计数复位已移至 greeting 构造处（hello=1 后帧连续 +1，见上）。
                // spec §5.4.2 v1.2.0：端侧接收计数器以持久确认点预置（期望服务端
                // 首帧 = lastReceivedSeq+1，即 hello_ack.seq）
                synchronized(reliableLock) {
                    invalidateQueryOutputs()
                    queryConnectionOpen = true
                }
                verifier.resetForReconnect(lastReceivedSeq())
                // 2026-11-09 503 闭环修复：业务帧 flush 已移至 hello_ack
                // （handleInbound AcceptedControl 分支）——连接打开 ≠ 会话建立，
                // 握手/归属/验签未完成前不得发业务帧（不得在 onConnected 直接
                // flush 业务队列）。
            },
            // 会话 21 诊断面：断连原因（含 OkHttpWsTransport 端点策略拒拨、TLS 失败
            // 等此前完全不可见的本地失败）上抛 onTransportEvent——真机 lab 日志从此
            // 能看到「为什么连不上」。
            onEvent = { event ->
                when (event) {
                    is ReconnectingWsClient.Event.Connected -> onTransportEvent?.invoke("WS 已连接")
                    is ReconnectingWsClient.Event.Disconnected -> {
                        invalidateQueryOutputs()
                        reliableMode?.disconnect()
                        onTransportEvent?.invoke("WS 断开: ${event.cause}")
                        Regex("""closed: (\d+)""").find(event.cause)?.groupValues?.get(1)
                            ?.toIntOrNull()?.let { lastWsCloseCode = it }
                    }
                    is ReconnectingWsClient.Event.ReconnectScheduled ->
                        onTransportEvent?.invoke("重连已排程（${event.delayMillis}ms 后）")
                    is ReconnectingWsClient.Event.InactivityTimeout ->
                        onTransportEvent?.invoke("不活跃超时（${event.idleMillis}ms）→ 重连")
                    else -> Unit
                }
            },
        )

        private var queryConnectionGeneration = 0L
        private var queryConnectionReady = false
        private var queryConnectionOpen = false
        /** Pure local provenance boundary, separate from reliable ACK negotiation. */
        private fun invalidateQueryOutputs() = synchronized(reliableLock) {
            queryConnectionGeneration++
            queryConnectionReady = false
            queryConnectionOpen = false
        }
        /** Bound to this session, origin, connection generation and current in-memory token.
         * A request already sent cannot be recalled by a later stop or rotation.
         */
        fun logUploadAuthorization(): LogUploadAuthorization? = synchronized(reliableLock) {
            val generation = queryConnectionGeneration
            if (logUploadCredentialInvalidated || !canPublishQueryOutput(generation)) return@synchronized null
            val current = activeCredentials
            LogUploadAuthorization(baseUrl, current.deviceId, current.deviceTokenHex) {
                synchronized(reliableLock) {
                    !logUploadCredentialInvalidated && activeCredentials === current && canPublishQueryOutput(generation)
                }
            }
        }

        fun queryOutputGeneration(): Long = synchronized(reliableLock) { queryConnectionGeneration }
        fun canPublishQueryOutput(generation: Long): Boolean = synchronized(reliableLock) {
            !reliableStopped && queryConnectionOpen && queryConnectionReady && queryConnectionGeneration == generation &&
                (reliableMode == null || reliableMode.canSend())
        }
        fun canClaimOrdinarySend(generation: Long, tokenVersion: Int): Boolean = synchronized(reliableLock) {
            reliableMode == null && activeCrypto != null && activeCredentials.tokenVersion == tokenVersion &&
                canPublishQueryOutput(generation)
        }

        fun withOrdinarySendReady(generation: Long, tokenVersion: Int, action: () -> Boolean): Boolean =
            synchronized(reliableLock) {
                canClaimOrdinarySend(generation, tokenVersion) && action()
            }

        /** Check and local admission share the invalidation lock; this is not server delivery. */
        fun sendQueryReport(generation: Long, commandId: String, bean: WeworkMessageBean): Boolean =
            synchronized(reliableLock) {
                if (!canPublishQueryOutput(generation)) false
                else sendReport(bean, commandId = commandId)
            }

        /** The same boundary applies to rawMsg query data on the existing result channel. */
        fun sendQueryExecResult(generation: Long, commandId: String, bean: WeworkMessageBean): Boolean =
            synchronized(reliableLock) {
                if (!canPublishQueryOutput(generation)) false
                else sendExecResult(commandId, bean)
            }

        private inner class OutboundSinkWs : cn.worktool.open.core.protocol.delivery.OutboundSink {
            override fun send(frameText: String): Boolean = ws.send(frameText)
        }

        // ---- 503 专用持久确认发送口（2026-11-09 503 闭环修复车道）----
        // 与普通 sendReport/sendExecResult 的区别：帧构造与 [beforeWire] 落盘回调在
        // strictSendLock 内完成（帧序分配→确认身份落盘→上网尝试 原子串行），
        // 调用方以返回的 eventId/payloadDigest 持久化确认身份；**上网接纳
        // （wireAccepted）≠ 服务端持久接纳**，完成只能由匹配的服务端确认帧推进。

        /** 503 持久发送结果：确认身份 + 本地出向接纳（非服务端确认）。 */
        data class Durable503Send(
            val eventId: String,
            val payloadDigest: String,
            /** ws.send 返回 true（本地出向接纳）——不是服务端持久接纳。 */
            val wireAccepted: Boolean,
        )

        /**
         * 新协议 503 查询正文（socketType=2 单项 type503，既有 D2 契约字段不变）。
         * null = 不具备投递条件（会话未 hello_ack 就绪/reliable 装配/journal 缺失）——
         * 调用方按明确失败处理，不得静默走普通假成功路径。
         */
        fun sendDurableQuery503Body(
            generation: Long,
            commandId: String,
            bean: WeworkMessageBean,
            beforeWire: (eventId: String, payloadDigest: String) -> Unit,
        ): Durable503Send? = synchronized(reliableLock) {
            if (reliableMode != null || queue == null) return@synchronized null
            if (!canPublishQueryOutput(generation)) return@synchronized null
            val built = builder.build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                apiSend = 0,
                commandId = commandId,
                list = listOf(bean),
            )
            try { beforeWire(built.eventId, built.payloadDigest) } catch (e: Exception) {
                retireUncertainQuerySend(generation) // sequence was allocated, but persistence/send did not complete
                throw e
            }
            val accepted = canPublishQueryOutput(generation) && try { ws.send(built.text) } catch (_: Exception) { false }
            if (!accepted) retireUncertainQuerySend(generation) // never continue this sequence after an uncertain send
            Durable503Send(built.eventId, built.payloadDigest, wireAccepted = accepted)
        }

        /**
         * 新协议 503 真实执行回执（socketType=3，type503/errorCode/timeCost 原契约，
         * 真实 timeCost 原样保留）。仅原执行代次且 hello_ack 就绪时发送一次。
         * 先持久确认身份；false/异常/崩溃后的未知结果仅允许 probe，不保存可重放正文。
         */
        fun sendDurableQuery503Result(
            generation: Long,
            commandId: String,
            bean: WeworkMessageBean,
            beforeWire: (eventId: String, payloadDigest: String) -> Unit,
        ): Durable503Send? = synchronized(reliableLock) {
            if (reliableMode != null || queue == null) return@synchronized null
            if (!canPublishQueryOutput(generation)) return@synchronized null
            val built = builder.buildExecResult(commandId, bean)
            try { beforeWire(built.eventId, built.payloadDigest) } catch (e: Exception) {
                retireUncertainQuerySend(generation) // sequence was allocated, but persistence/send did not complete
                throw e
            }
            val accepted = canPublishQueryOutput(generation) && try { ws.send(built.text) } catch (_: Exception) { false }
            if (!accepted) retireUncertainQuerySend(generation) // never continue this sequence after an uncertain send
            Durable503Send(built.eventId, built.payloadDigest, wireAccepted = accepted)
        }

        /** Explicit zcode capture-scope lease probe: never journaled, queued or replayed. */
        fun captureScopeGeneration(): Long? = synchronized(reliableLock) {
            queryConnectionGeneration.takeIf { reliableMode==null && activeCrypto!=null && canPublishQueryOutput(it) }
        }
        fun sendCaptureScopeProbe(generation:Long,nonce:String,authorized:()->Boolean={true}):Boolean = synchronized(reliableLock) {
            if(reliableMode!=null || activeCrypto==null || !canPublishQueryOutput(generation) || !Regex("[0-9a-f]{32}").matches(nonce))return@synchronized false
            var attempted=false
            val accepted=synchronized(captureBoundary) {
                if(!authorized())false else {
                    attempted=true
                    try {
                        val built=builder.build(socketType=MessageTypes.SOCKET_MESSAGE_LIST,apiSend=0,commandId="",
                            list=listOf(WeworkMessageBean(904,extras=buildJsonObject { put("request","capture_scope_v1");put("nonce",nonce) })),encrypt=true)
                        if(authorized())ws.send(built.text) else false
                    } catch(_:Exception) { false }
                }
            }
            if(attempted && !accepted)retireUncertainQuerySend(generation)
            accepted
        }
        fun sendCapturedObservation(
            generation:Long,
            bean:WeworkMessageBean,
            authorized:()->Boolean,
            /**
             * C1 capture_receipt_v1 写序钩子（合同 §1 + v1.2 §9-F01：先落盘 PENDING
             * 后 ws.send）：非空时在 ws.send **之前**（构造/授权之后）以帧 eventId +
             * 冻结公式摘要 SHA256("incoming-text-snapshot-v1:"+明文单 capture item
             * JSON 原始字节（无数组包装，= 服务端 AdmitCapture 同一口径）) 调用；
             * 抛异常 = 落盘失败 → 本帧不上网（fail-closed）并退役该连接代次。
             * null（缺省）= 既有路径零变化。
             */
            beforeWire:((eventId:String,captureDigest:String)->Unit)?=null,
        ):Boolean = synchronized(reliableLock) {
            if(reliableMode!=null || activeCrypto==null || !canPublishQueryOutput(generation))return@synchronized false
            var attempted=false
            val accepted=synchronized(captureBoundary) {
                if(!authorized())false else {
                    attempted=true
                    // Capture boundary remains held through transport admission; revocation cannot overtake it.
                    try {
                        val built=builder.build(socketType=MessageTypes.SOCKET_MESSAGE_LIST,apiSend=0,commandId="",list=listOf(bean),encrypt=true,exposePlaintextList=beforeWire!=null)
                        if(beforeWire!=null) {
                            val plaintext=built.plaintextCaptureItem ?: error("plaintext capture item bypass unavailable")
                            beforeWire(built.eventId,cn.worktool.open.core.protocol.delivery.CaptureReceiptV1.payloadDigestOf(plaintext))
                        }
                        if(authorized())ws.send(built.text) else false
                    } catch(_:Exception) { false }
                }
            }
            if(attempted && !accepted)retireUncertainQuerySend(generation)
            accepted
        }

        /**
         * capture_receipt_v1 重连只读对账探针（C1 合同 §3 + v1.2 §9-F02）：socketType=2
         * 单项 {type:904, request:'capture_receipt_v1', eventId, payloadDigest}——
         * 与 query503_receipt_v1 探针同信封、不同 request 字符串，**不含 capture 正文**：
         * 只读查询服务端持久接纳，命中回 §2 marker、未命中无响应（沉默 = UNKNOWN
         * 不改变本地 state）。**帧级 encrypt=true**（encryptType=2，与 sendCaptureScopeProbe
         * 同型先例；服务端维持帧级 EncryptType==2 检查）；无加密会话不可探针。
         * 探针自身 meta.commandId 留空（capture 上报无指令号）。
         */
        fun sendCaptureReceiptProbe(originalEventId: String, payloadDigest: String): Boolean = synchronized(reliableLock) {
            if (reliableMode != null || queue == null || activeCrypto == null || !canPublishQueryOutput(queryConnectionGeneration)) return@synchronized false
            val generation = queryConnectionGeneration
            val probe = WeworkMessageBean(
                type = MessageTypes.JOURNAL_REPLAY,
                extras = buildJsonObject {
                    put("request", cn.worktool.open.core.protocol.delivery.CaptureReceiptV1.PROBE_REQUEST)
                    put("eventId", originalEventId)
                    put("payloadDigest", payloadDigest)
                },
            )
            val built = builder.build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                apiSend = 0,
                commandId = "",
                list = listOf(probe),
                encrypt = true, // v1.2 §9-F02：探针帧加密（无正文，但帧级 EncryptType==2 为服务端门禁）
            )
            val accepted = try { ws.send(built.text) } catch (_: Exception) { false }
            if (!accepted) retireUncertainQuerySend(generation)
            accepted
        }

        /**
         * 503 receipt probe（socketType=2 单项 {type:904, request:'query503_receipt_v1',
         * eventId:原事件ID, phase, payloadDigest}；probe 自身 meta.commandId=原指令、
         * meta.eventId=新 ID）。**不含正文**——只读查询服务端原持久确认，命中回 ACK、
         * 未命中无响应（以服务端最终契约为准，不猜测负响应形状）。
         */
        fun sendQuery503ReceiptProbe(
            commandId: String,
            originalEventId: String,
            phase: cn.worktool.open.core.protocol.delivery.Query503Phase,
            payloadDigest: String,
        ): Boolean = synchronized(reliableLock) {
            if (reliableMode != null || queue == null || !canPublishQueryOutput(queryConnectionGeneration)) return@synchronized false
            val generation = queryConnectionGeneration
            val probe = WeworkMessageBean(
                type = MessageTypes.JOURNAL_REPLAY,
                extras = buildJsonObject {
                    put("request", "query503_receipt_v1")
                    put("eventId", originalEventId)
                    put("phase", phase.wireName)
                    put("payloadDigest", payloadDigest)
                },
            )
            val built = builder.build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                apiSend = 0,
                commandId = commandId,
                list = listOf(probe),
            )
            val accepted = try { ws.send(built.text) } catch (_: Exception) { false }
            if (!accepted) retireUncertainQuerySend(generation)
            accepted
        }

        private fun retireUncertainQuerySend(expectedGeneration: Long) {
            // A synchronous transport callback may already have retired this
            // connection (or established a newer one). Never retire its successor.
            if (queryConnectionGeneration != expectedGeneration) return
            invalidateQueryOutputs()
            ws.retireUncertainSend()
        }

        // Existing pending 503 bodies/results are never promoted into a new send
        // attempt during upgrade or reconnect. Other command queues retain their
        // previous policy; newly durable 503 frames never enter this queue.
        private fun ordinaryReplayAllowed(entry: cn.worktool.open.core.protocol.delivery.JournalEntry): Boolean {
            if (journal?.isQuery503ReceiptEvent(entry.eventId) == true) return false
            val frame = (codec.decode(entry.frameText) as? WireMessage.V2)?.frame ?: return false
            val commandType = journal?.inboundType(frame.meta.commandId)
            if (commandType == 503) return false
            if (frame.encryptType == 2) return commandType != null && commandType != 503
            return frame.list.none { it.type == 503 }
        }

        fun start() { synchronized(reliableLock) { reliableStopped = false }; ws.start() }
        fun stop() = synchronized(reliableLock) {
            invalidateQueryOutputs()
            reliableStopped = true; retryHandle?.cancel(); retryHandle = null; reliableMode?.disconnect(); ws.stop()
        }

        fun withReliableReady(action: () -> Unit) = synchronized(reliableLock) {
            if(!reliableStopped && reliableMode?.canSend()==true) action()
        }

        private fun reliableFailure(error: Exception): Boolean {
            reliableMode?.hold("storage_or_protocol_failure:${error.javaClass.simpleName}")
            onTransportEvent?.invoke("Reliable work HELD: ${error.javaClass.simpleName}")
            return false
        }
        private fun reliableEnqueue(purpose: String, commandId: String, beans: List<WeworkMessageBean>): Boolean = synchronized(reliableLock) {
            val mode = reliableMode ?: return@synchronized false
            if(reliableStopped) return@synchronized false
            try {
                val command = if(purpose == "result") mode.journal.command(commandId) else null
                val known = if(purpose == "result") mode.journal.resultForCommand(commandId) else null
                if(known != null) {
                    check(known.body["payload"]==codec.listElement(beans)) { "Completed result content conflict" }
                    flushReliable();return@synchronized true
                }
                check(command?.state != CommandState.COMPLETED) { "Missing durable result" }
                val payload=codec.listElement(beans)
                val event = try {
                    ReliablePayload.validate(purpose,payload,command?.body?.get("type")?.jsonPrimitive?.content?.toIntOrNull())
                    LogicalEvent.create(mode.scope, UUID.randomUUID().toString(), commandId, purpose, payload, clock())
                }
                catch(e: Exception) {
                    if(command?.state==CommandState.STARTED) mode.journal.holdResultRaw(commandId,payload,"unsupported_reliable_result_shape_or_profile")
                    throw e
                }
                val accepted = if(command != null) mode.journal.complete(commandId,event) else mode.journal.append(event)
                if(accepted) flushReliable() else onTransportEvent?.invoke("Reliable capacity exhausted: not admitted")
                accepted // admission only, never confirmation
            } catch(e: Exception) { reliableFailure(e) }
        }
        fun flushReliable(): Unit = synchronized(reliableLock) {
            val mode = reliableMode ?: return@synchronized
            if(reliableStopped || !mode.canSend()) return@synchronized
            try {
                if(activeCrypto == null || activeCredentials.deviceId != mode.scope.deviceId || activeCredentials.tokenVersion != mode.scope.tokenVersion) {
                    mode.hold("crypto_or_identity_unavailable"); return@synchronized
                }
                mode.journal.due(clock()).forEach { candidate ->
                    ws.sendGenerated {
                        // A previously read record is not a send permit: reload it under final send lock.
                        if(reliableStopped || !mode.canSend()) return@sendGenerated null
                        val record = mode.journal.get(candidate.event.id) ?: return@sendGenerated null
                        if(record.event.canonical != candidate.event.canonical || !mode.scope.matches(record.event.body)) error("Record changed")
                        if(!mode.journal.attempted(record.event.id,clock())) return@sendGenerated null
                        val body=record.event.body
                        builder.build(socketType=body.getValue("socketType").jsonPrimitive.content.toInt(),
                            apiSend=body.getValue("apiSend").jsonPrimitive.content.toInt(),commandId=record.event.commandId,
                            encrypt=true,reliablePayload=JsonArray(listOf(body))).text
                    }
                }
                retryHandle?.cancel()
                retryHandle=scheduler.schedule(1000) { flushReliable() }
            } catch(e: Exception) { reliableFailure(e) }
        }

        private fun handleReliable(v: FrameVerifier.Verification.Accepted): Boolean {
            val mode=reliableMode ?: return false
            val array=v.payload as? JsonArray ?: return false
            val body=array.singleOrNull() as? JsonObject ?: return false
            return when((body["kind"] as? JsonPrimitive)?.content) {
                "reliable_ready" -> {
                    if(v.frame.socketType==3 && v.frame.meta.commandId.isEmpty() && mode.acceptReady(body)) flushReliable()
                    true
                }
                "reliable_ack" -> {
                    if(mode.canSend() && v.frame.socketType==3 && mode.scope.matches(body) &&
                        body["commandId"]==JsonPrimitive(v.frame.meta.commandId)) {
                        try { mode.journal.confirm(body.getValue("logicalEventId").jsonPrimitive.content,body) }
                        catch(e: Exception) { reliableFailure(e) }
                    }
                    true
                }
                else -> false
            }
        }

        /**
         * 重连时同步 POST /api/v2/device-sessions 创建新会话 → 返回新 wsPath（会话 4/5 根因修复）。
         * 阻塞式（在 urlProvider 线程调用），失败时返回无效路径（让 WS 连接失败触发下一轮退避重连）。
         *
         * 2026-11-04 会话 21 自愈扩展：POST 401 RENEGOTIATION_REQUIRED（服务端重启
         * 凭据失忆）→ 以 [renegotiationSigner] 签 Ed25519(deviceId|ts|nonce) 重协商
         * （spec §5.5.1），响应携换发 token/tokenVersion → 本类内换凭据 + 重派密钥后
         * 以新 wsPath 建连。签名器未注入或重协商仍失败 → fallback 重试（历史行为）。
         */
        private fun rebuildSessionUrl(): String {
            invalidateQueryOutputs()
            val base = baseUrl.trimEnd('/')
            val controlledRenewal = recoveryBindingRequested && commitRecoveryRenewal != null
            var receivedRenewal = false
            var renewal: RecoveryRenewal? = null
            var renewedCrypto: SessionCrypto? = null
            return try {
                // 2026-11-04 W-M6：无外部 cryptoRebuilder 且初始 crypto 存在（加密
                // 模式）→ **自持 ephemeral**：每轮重建生成新 X25519 对，公钥随
                // POST 上送（服务端 createSessionRequest.x25519EphemeralPublicKey，
                // 会话行按其派生共享密钥）→ 以新私钥重派会话密钥。
                // 仅已持有 activeCrypto 的会话可走此分支。冷启动没有临时私钥且
                // activeCrypto=null 时不会自动升级为 encryptType=2。
                var selfPrivate: java.security.PrivateKey? = null
                val ephemeralPubHex = if (cryptoRebuilder == null && activeCrypto != null) {
                    val pair = cn.worktool.open.core.protocol.crypto.X25519.generateKeyPair()
                    selfPrivate = pair.private
                    cn.worktool.open.core.protocol.crypto.Hex.encode(
                        cn.worktool.open.core.protocol.crypto.X25519.publicRaw(pair.public),
                    )
                } else {
                    null
                }
                // 会话 21b：4404 关闭码 → 本轮 POST 直接预携重协商材料（复用 401
                // 同机制；服务端凭据仍在但版本不匹配，401 路径不会触发）。
                val renewalRequired = lastWsCloseCode == 4404
                val preProof = if (renewalRequired && renegotiationSigner != null) {
                    onTransportEvent?.invoke("上轮 WS 4404（tokenVersion 校验失败）→ 预携重协商材料（spec §5.5.1）")
                    buildRenegotiateProof()
                } else null
                lastWsCloseCode = null
                if (renewalRequired && preProof == null) {
                    ws.stop()
                    throw IllegalStateException("Signing identity unavailable; renewal stopped")
                }
                val response = postCreateSession(base, activeCredentials.deviceId, ephemeralPubHex, renegotiateProof = preProof)
                val respBody = response.body?.string() ?: "{}"
                val status = response.code
                response.close()
                receivedRenewal = controlledRenewal && status == 201 && preProof != null
                var json = kotlinx.serialization.json.Json.parseToJsonElement(respBody).jsonObject
                if (status == 201 && preProof != null) renewal = applyCredentialRotation(json)
                // 会话 21 自愈：服务端凭据失忆（重启/撤销）→ 401 RENEGOTIATION_REQUIRED
                // → Ed25519 重协商换发（spec §5.5.1），换用新凭据继续建连。
                if (status == 401 &&
                    json["error"]?.jsonPrimitive?.content == "RENEGOTIATION_REQUIRED" &&
                    renegotiationSigner != null
                ) {
                    onTransportEvent?.invoke("会话重建 401（服务端凭据失忆）→ Ed25519 重协商（spec §5.5.1）")
                    val proof = buildRenegotiateProof()
                    if (proof != null) {
                        val retry = postCreateSession(base, activeCredentials.deviceId, ephemeralPubHex, renegotiateProof = proof)
                        val retryBody = retry.body?.string() ?: "{}"
                        val retryStatus = retry.code
                        retry.close()
                        receivedRenewal = controlledRenewal && retryStatus == 201
                        json = kotlinx.serialization.json.Json.parseToJsonElement(retryBody).jsonObject
                        if (retryStatus == 201) {
                            // 凭据换发：原位换新 token/tokenVersion（verifier/builder 经
                            // 属性引用读取即见新值；deviceId 不变）。生产装配在运行时生效前
                            // 经 persistRenewedCredentials 提交并回读持久化，失败停止会话。
                            renewal = applyCredentialRotation(json)
                        } else {
                            onTransportEvent?.invoke("重协商被拒（HTTP $retryStatus）→ fallback 重试")
                        }
                    }
                }
                val wsPath = json["wsPath"]?.jsonPrimitive?.content
                if (wsPath != null) {
                    // 2026-11-04 会话 9g 主根因修复：重建会话=新 X25519 密钥对+新
                    // sessionId（SessionCrypto 派生绑 sessionId）——不重派则所有
                    // 重连帧 decrypt_failed（会话 9g 实证：journal seq 推进但
                    // 全部拒帧、指令 execution_unknown）。优先外部 cryptoRebuilder
                    // （lab：配对私钥同源）；否则自持 ephemeral 私钥派生。
                    val sessionId = json["sessionId"]?.jsonPrimitive?.content
                    val serverPubHex = json["serverX25519PublicKey"]?.jsonPrimitive?.content
                    if (sessionId != null && serverPubHex != null) {
                        try {
                            val derived = if (cryptoRebuilder != null) {
                                cryptoRebuilder?.invoke(sessionId, serverPubHex)
                            } else {
                                selfPrivate?.let { priv ->
                                    cn.worktool.open.core.protocol.session.SessionCrypto.derive(
                                        deviceEphemeralPrivate = priv,
                                        serverX25519PublicKeyRaw = cn.worktool.open.core.protocol.crypto.Hex.decode(serverPubHex),
                                        sessionId = sessionId,
                                    )
                                }
                            }
                            val completed = renewal
                            if (completed == null) {
                                derived?.let(::refreshSessionCrypto)
                            } else if (completed.credentials.sessionId == sessionId &&
                                completed.credentials.serverX25519PublicKeyHex == serverPubHex &&
                                wsPath == "/api/v2/device-sessions/$sessionId") {
                                renewedCrypto = derived
                            }
                        } catch (e: Exception) {
                            // 重派失败保留旧 crypto：新会话帧将被拒（拒帧→断连→
                            // 下一轮重建重试，自愈路径不变）。会话 21：不再吞音——留痕。
                            onTransportEvent?.invoke("会话密钥重派失败: ${e.message}")
                        }
                    }
                    onTransportEvent?.invoke("会话重建 OK → ${wsPath.substringBeforeLast('/').takeLast(40)}/…")
                    base + wsPath
                } else {
                    onTransportEvent?.invoke("会话重建失败（HTTP $status，无 wsPath）→ fallback 重试")
                    base + "/api/v2/device-sessions/fallback-retry"
                }
            } catch (e: Exception) {
                if (receivedRenewal && renewal == null) {
                    synchronized(reliableLock) {
                        stopForRecoveryRenewal()
                        renewal = RecoveryRenewal(activeCredentials, false)
                    }
                }
                onTransportEvent?.invoke("会话重建异常: ${e.javaClass.simpleName}")
                base + "/api/v2/device-sessions/retry"
            } finally {
                renewal?.let { completed ->
                    onRecoveryRenewalFinished?.invoke(completed.credentials, renewedCrypto, completed.bindingCommitted)
                }
            }
        }

        private data class RecoveryRenewal(val credentials: DeviceCredentials, val bindingCommitted: Boolean)

        private fun recoveryGrant(
            json: kotlinx.serialization.json.JsonObject,
            previous: DeviceCredentials,
            renewed: DeviceCredentials,
        ): RecoveryBindingGrant? {
            val raw = json["recoveryBinding"] ?: return null
            val grant = try {
                RecoveryBindingGrant.fromJsonElement(raw)
            } catch (_: Exception) {
                onTransportEvent?.invoke("Recovery binding dropped: invalid response")
                return null
            }
            if (grant.deviceId != renewed.deviceId || grant.tokenVersion != renewed.tokenVersion ||
                grant.previousTokenVersion != previous.tokenVersion) {
                onTransportEvent?.invoke("Recovery binding dropped: credential mismatch")
                return null
            }
            return grant
        }

        /** POST /api/v2/device-sessions（[renegotiateProof] 非空 = 附 §5.5.1 重协商材料）。 */
        private fun postCreateSession(
            base: String,
            deviceId: String,
            ephemeralPubHex: String?,
            renegotiateProof: Triple<Long, String, String>?,
        ): okhttp3.Response {
            val body = buildString {
                append("{\"deviceId\":\"").append(deviceId).append('"')
                ephemeralPubHex?.let { append(",\"x25519EphemeralPublicKey\":\"").append(it).append('"') }
                renegotiateProof?.let { (ts, nonce, signature) ->
                    append(",\"renegotiate\":{\"ts\":").append(ts)
                        .append(",\"nonce\":\"").append(nonce)
                        .append("\",\"signature\":\"").append(signature).append("\"}")
                }
                append('}')
            }
            val request = okhttp3.Request.Builder()
                .url(base + "/api/v2/device-sessions")
                .apply {
                    if (recoveryBindingRequested) header(
                        cn.worktool.open.core.protocol.pair.RECOVERY_BINDING_HEADER, "1")
                }
                .post(okhttp3.RequestBody.create(null, body))
                .build()
            return httpClient.newCall(request).execute()
        }

        /** 会话 21b：构造 §5.5.1 重协商材料（ts/nonce/Ed25519 签名）；签名器缺失或签名异常 → null。 */
        private fun buildRenegotiateProof(): Triple<Long, String, String>? {
            val signer = renegotiationSigner ?: return null
            val ts = clock()
            val nonce = cn.worktool.open.core.protocol.crypto.Hex.encode(
                ByteArray(16).also { java.security.SecureRandom().nextBytes(it) },
            )
            val signature = try {
                signer.invoke(activeCredentials.deviceId, ts, nonce)
            } catch (e: Exception) {
                onTransportEvent?.invoke("重协商签名失败: ${e.message}")
                return null
            }
            return Triple(ts, nonce, signature)
        }

        /** Authenticated 201 rotation. An armed recovery client never greets with its previous mode again. */
        private fun applyCredentialRotation(json: kotlinx.serialization.json.JsonObject): RecoveryRenewal? {
            val commit = commitRecoveryRenewal?.takeIf { recoveryBindingRequested }
            val token = (json["deviceToken"] as? JsonPrimitive)?.content
            val version = (json["tokenVersion"] as? JsonPrimitive)?.longOrNull?.toInt()
            val completed = synchronized(reliableLock) {
                val previous = activeCredentials
                if (commit != null) stopForRecoveryRenewal()
                if (token == null || version == null) {
                    return if (commit == null) null else RecoveryRenewal(previous, false)
                }
                val renewed = previous.copy(
                    deviceTokenHex = token,
                    tokenVersion = version,
                    sessionId = json["sessionId"]?.jsonPrimitive?.content ?: previous.sessionId,
                    wsPath = json["wsPath"]?.jsonPrimitive?.content ?: previous.wsPath,
                    serverX25519PublicKeyHex = json["serverX25519PublicKey"]?.jsonPrimitive?.content
                        ?: previous.serverX25519PublicKeyHex,
                )
                val installed = try {
                    if (commit == null) {
                        persistRenewedCredentials?.invoke(previous, renewed)
                        false
                    } else {
                        check(json["credentialRotated"] == JsonPrimitive(true) &&
                            (json["tokenVersion"] as? JsonPrimitive)?.isString == false &&
                            json["tokenVersion"]?.jsonPrimitive?.longOrNull == version.toLong() &&
                            (json["deviceToken"] as? JsonPrimitive)?.isString == true &&
                            token.matches(Regex("[0-9a-f]{64}")) && token != previous.deviceTokenHex &&
                            version > previous.tokenVersion)
                        fun responseText(key: String): String? =
                            (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val session = responseText("sessionId")
                        check(session != null && session == renewed.sessionId && session != previous.sessionId &&
                            session.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) &&
                            responseText("wsPath") == "/api/v2/device-sessions/$session" &&
                            responseText("serverX25519PublicKey")?.matches(Regex("[0-9a-f]{64}")) == true)
                        commit(previous, renewed, recoveryGrant(json, previous, renewed))
                    }
                } catch (_: Exception) {
                    ws.stop()
                    if (commit != null) return RecoveryRenewal(previous, false)
                    throw IllegalStateException("Credential persistence unconfirmed; session stopped")
                }
                activeCredentials = renewed
                logUploadCredentialInvalidated = false
                if (commit == null) null else RecoveryRenewal(renewed, installed)
            }
            onTransportEvent?.invoke("重协商成功 → tokenVersion=$version（凭据已换发，内存生效）")
            return completed
        }

        private fun stopForRecoveryRenewal() {
            reliableMode?.hold("reliable_credential_renewal")
            stop()
        }

        /**
         * 当前重连序号透出（docs/16 采纳项「离线态重连文案」：状态卡显示
         * 「重连中（第 N 次）」；0 = 已连上/从未重连）。经 DeviceSessionLoop →
         * SessionRuntime → 主界面状态卡。
         */
        fun reconnectAttempts(): Int = ws.reconnectAttempts()

        /**
         * 发送上报（socketType=2）——经 AtLeastOnce 队列（先落盘后发送）；eventId 由帧构造器分配。
         * [commandId]：结构化查询推送（511~515）回填提交侧指令号（events.md 对账键，
         * W-M6 回调闭环实证：缺此键则服务端 query_result 行路由回退全局 URL 而静默
         * pending）；常规上报（101 等）留空。
         * 2026-11-09 503 闭环修复：业务执行已移出连接回调线程（DeviceSessionLoop
         * 串行执行队列）——帧构造（seq 分配）须与心跳/flush 的构造在 strictSendLock
         * 内串行，防跨线程 seq 交错上网被 4405+903 拒收。
         */
        fun sendReport(vararg beans: WeworkMessageBean, encrypt: Boolean = false, commandId: String = ""): Boolean {
            // Private observations require the dedicated encrypted consent and receipt path.
            if (beans.any { it.requiresCaptureAdmission() }) return false
            if(reliableMode != null) return reliableEnqueue("report",commandId,beans.toList())
            synchronized(reliableLock) {
                val built = builder.build(
                    socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                    apiSend = 0,
                    commandId = commandId,
                    list = beans.toList(),
                    encrypt = encrypt,
                )
                val q = queue
                return if (q != null) {
                    q.enqueue(built.eventId, built.text, clock())
                    true
                } else {
                    ws.send(built.text)
                }
            }
        }

        private fun WeworkMessageBean.requiresCaptureAdmission(): Boolean =
            type == 101 && (subMessageList != null || extras.keys.any { key ->
                key.equals("messageList", ignoreCase = true) ||
                    key.equals("subMessageList", ignoreCase = true) ||
                    key.equals("capture", ignoreCase = true)
            })

        /** 发送指令执行结果回执（socketType=3，回填 commandId；帧构造同 sendReport 入锁串行）。 */
        fun sendExecResult(commandId: String, vararg beans: WeworkMessageBean): Boolean {
            if (beans.any { it.requiresCaptureAdmission() }) return false
            if(reliableMode != null) return reliableEnqueue("result",commandId,beans.toList())
            synchronized(reliableLock) {
                val built = builder.buildExecResult(commandId, *beans)
                val q = queue
                if (q != null) {
                    // Local queue acceptance is not peer receipt. Retain result only for the
                    // existing explicit duplicate-command response, never an automatic reconnect scan.
                    val wireAccepted = q.enqueue(built.eventId, built.text, clock()).state == JournalState.DONE
                    rememberResult(commandId, built.eventId, beans.toList(), wireAccepted)
                    return true
                }
                val sent = ws.send(built.text)
                rememberResult(commandId, built.eventId, beans.toList(), sent)
                return sent
            }
        }

        /**
         * 幂等重发结果回执（spec §5.4.3 + 冻结入站规则 §5.2.4，CR T34-01）：
         * 重复下发（重复 eventId 同内容 / journal commandId 去重命中）→ 以
         * **同 eventId + 载荷逐值一致（同 payloadDigest）** 重建回执帧——新 nonce、
         * 当前 ts、下一 seq、重算 HMAC。原样重发旧帧文本必被网关拒收：
         * nonce 5min 窗口（4402）、ts ±30s（4403）、seq 严格 == InSeq+1（4405+903，
         * 幂等重发帧同样消费帧序）。对齐 python 规范客户端重放形态
         * （run_cross_e2e.py send_exec_result 同 eventId 新 seq）。
         *
         * @return false = 无原回执可重放（首次执行前崩溃等；静默，journal 重放兜底）
         */
        fun resendExecResult(commandId: String): Boolean {
            if(reliableMode != null) return synchronized(reliableLock) {
                try {
                    val known=reliableMode.journal.resultForCommand(commandId) ?: return@synchronized false
                    val record=reliableMode.journal.get(known.id) ?: return@synchronized false
                    flushReliable()
                    record.event.commandId==commandId
                } catch(e: Exception) { reliableFailure(e) }
            }
            val record = synchronized(lastResults) { lastResults[commandId] } ?: return false
            synchronized(reliableLock) { // 帧构造入锁串行（同 sendReport，防 seq 交错）
                return rebuildAndSendResultLocked(commandId, record)
            }
        }

        /** 同 eventId 幂等重建回执帧并直发（重复下发幂等回执 + W2E 重连补发共用形态）。 */
        private fun rebuildAndSendResultLocked(commandId: String, record: ResultRecord): Boolean {
            val built = builder.build(
                socketType = MessageTypes.SOCKET_RAW_CONFIRM,
                commandId = commandId,
                apiSend = 1,
                list = record.beans,
                replayEventId = record.eventId,
            )
            return try { ws.send(built.text) } catch (_: Exception) { false }
        }

        /**
         * 服务端回执 echo/重写帧观测口（W2E）：普通装配下 socketType=3 同 commandId
         * 入向帧仅由 rememberReceipt（结果持久处理后回写/重复帧原确认重签）产生——
         * 观测到即证明该终态已持久送达，停止重连补发。未知/空 commandId 无副作用。
         */
        fun confirmExecResultReceipt(commandId: String) {
            if (commandId.isEmpty()) return
            synchronized(lastResults) {
                val record = lastResults[commandId] ?: return
                if (!record.confirmed) lastResults[commandId] = record.copy(confirmed = true)
            }
        }

        /** 最近一次结果回执（commandId → eventId + 载荷；幂等重建 + W2E 补发源）。 */
        private data class ResultRecord(
            val eventId: String,
            val beans: List<WeworkMessageBean>,
            /** 最近一次出向接纳成功（ws.send true / journal DONE）——尾丢候选。 */
            val wireAccepted: Boolean,
            /** 发送时刻连接代次（断连/重连推进）——补发仅面向「发送后连接已更换」条目。 */
            val sendGeneration: Long,
            /** 服务端回执 echo 已观测——不再补发。 */
            val confirmed: Boolean = false,
        )

        private val lastResults = LinkedHashMap<String, ResultRecord>()

        private fun rememberResult(commandId: String, eventId: String, beans: List<WeworkMessageBean>, wireAccepted: Boolean) {
            synchronized(lastResults) {
                lastResults[commandId] = ResultRecord(eventId, beans, wireAccepted, queryConnectionGeneration)
                if (lastResults.size > 256) { // 有界（崩溃恢复兜底 = journal 重放）
                    val it = lastResults.entries.iterator()
                    it.next(); it.remove()
                }
            }
        }

        /** 幂等回执源（诊断/测试面）：commandId → 原回执 eventId。 */
        fun lastResultEventId(commandId: String): String? =
            if(reliableMode != null) reliableMode.journal.resultForCommand(commandId)?.id else synchronized(lastResults) { lastResults[commandId]?.eventId }

        /**
         * 出向重放帧重建（AtLeastOnce flushPending 路径的 [AtLeastOnceQueue] 刷新钩子）：
         * 解析 journal 固化的帧文本 → 同 eventId + 同载荷（bean 往返保真 → JCS 摘要不变）
         * + 新 nonce/ts/seq + 重算 HMAC。原样重发会被 ts±30s/nonce 窗口/seq 严格递增拒收
         * （>30s 重连窗口必 4403，见 CR T34-01 复核项）。
         *
         * 边界（如实登记）：仅明文帧可重建——加密帧 payloadDigest 覆盖密文字节
         * （spec §5.2.2），而密文经 AAD(seq,ts) 绑定帧序，重加密必变异 digest
         * （同 eventId 异内容 → 4405 冲突）。加密帧在冻结规则下无「同 eventId 刷新信封」
         * 的安全重发形态，保持原样投递（投递失败由重连/对账收敛）——**规格层待议项**，
         * 需 spec 明确加密帧重放口径（如：重放帧换新 eventId + 端侧去重）后方可实装。
         */
        private fun rebuildForResend(eventId: String, frameText: String): String {
            val frame = (codec.decode(frameText) as? WireMessage.V2)?.frame ?: return frameText
            if (frame.meta.eventId != eventId || frame.encryptType == 2) return frameText
            return builder.build(
                socketType = frame.socketType,
                commandId = frame.meta.commandId,
                apiSend = frame.apiSend,
                list = frame.list,
                replayEventId = eventId,
            ).text
        }

        private fun handleInbound(
            text: String,
            onCommand: (V2Frame, JsonElement, Boolean) -> Unit,
            onRejected: (FrameVerifier.Verification.Rejected) -> Unit,
            onHelloAck: ((ControlFrame) -> Unit)?,
        ) {
            // This gates query output only; it does not reclassify ordinary inbound frames.
            val queryGeneration = queryOutputGeneration()
            when (val v = verifier.verify(text)) {
                is FrameVerifier.Verification.Accepted -> {
                    if(!handleReliable(v) && (reliableMode == null || reliableMode.canSend())) onCommand(v.frame, v.payload, v.duplicateReAck)
                }
                is FrameVerifier.Verification.AcceptedControl -> {
                    synchronized(reliableLock) {
                        if (!reliableStopped && queryConnectionOpen && queryGeneration == queryConnectionGeneration) {
                            queryConnectionReady = true
                        }
                        // hello_ack 后才恢复业务发送（2026-11-09 503 闭环修复）：
                        // 未完成握手（含 hello_ack 缺失/失败）的连接不发业务帧/查询确认。
                        // 此处在 reader 线程 strictSendLock 内 → 帧序分配与发送串行。
                        if (reliableMode == null) {
                            // Reconnect is not authority to resend completed results/private bodies.
                            // Preserve only the pre-existing pending queue and read-only probes.
                            queue?.flushPending()
                        }
                    }
                    reliableMode?.helloAccepted(); onHelloAck?.invoke(v.control)
                }
                is FrameVerifier.Verification.Rejected -> {
                    // ws.stop does not emit Disconnected; revoke before observers can throw.
                    if (v.shouldClose) invalidateQueryOutputs()
                    onRejected(v)
                    if (v.shouldClose) {
                        // 鉴权类失败关闭会话（spec §5.2.4/§5.2.5）；
                        // 4404 的恢复路径（重协商/重配对）由外部凭据管理者执行（§5.5）
                        ws.stop()
                    }
                }
            }
        }
    }

    /**
     * 凭据重协商入口（离线错过轮换 → hello 4404 → 复用签名公钥重协商，spec §5.5.1）。
     * 签名密钥应由调用方从 AndroidKeystore 取出。
     */
    fun renegotiate(
        baseUrl: String,
        deviceId: String,
        signingKey: PrivateKey,
    ): DeviceCredentials {
        val response = cn.worktool.open.core.protocol.pair.PairingClient(baseUrl)
            .renegotiate(deviceId, signingKey)
        return DeviceCredentials(
            deviceId = response.deviceId,
            deviceTokenHex = response.deviceTokenHex,
            tokenVersion = response.tokenVersion,
            sessionId = response.sessionId,
            serverX25519PublicKeyHex = response.serverX25519PublicKeyHex,
            rotationIntervalDays = response.rotationIntervalDays,
            heartbeatIntervalSeconds = response.heartbeatIntervalSeconds,
            sessionTimeoutSeconds = response.sessionTimeoutSeconds,
            wsPath = response.wsPath,
        )
    }
}
