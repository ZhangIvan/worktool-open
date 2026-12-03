/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.delivery.OrdinarySendAuthorityV1
import cn.worktool.open.core.protocol.delivery.OrdinarySendBeginResult
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaim
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaimStore
import cn.worktool.open.core.protocol.delivery.OrdinarySendOutcome
import cn.worktool.open.feature.executor.commands.DurableSendAttempt
import cn.worktool.open.feature.executor.commands.SendFaultKind
import cn.worktool.open.feature.executor.commands.SendObservation
import cn.worktool.open.feature.executor.commands.SendObservationFailure
import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.commands.SendSnapshotV2
import cn.worktool.open.feature.executor.commands.TrustedTextSendV2
import cn.worktool.open.feature.executor.commands.TrustedTextUiV2
import cn.worktool.open.feature.executor.commands.TrustedTextUiV2Diagnostics
import cn.worktool.open.feature.executor.intent.CommandIntent

import cn.worktool.open.feature.executor.diagnostic.terminalDetailsFor
import cn.worktool.open.core.protocol.ControlFrame
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.ProtocolClient
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.V2Frame
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.delivery.CaptureReceiptV1
import cn.worktool.open.core.protocol.delivery.InboundCommandGate
import cn.worktool.open.core.protocol.delivery.JournalStore
import cn.worktool.open.core.protocol.delivery.Query503Phase
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.validation.ControlPayloadValidator
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.ports.TargetOutcome
import cn.worktool.open.feature.executor.intent.IntentNormalizer
import cn.worktool.open.feature.executor.intent.NormalizedIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.PauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import cn.worktool.open.core.protocol.reliable.*
import cn.worktool.open.core.protocol.crypto.Digests
import cn.worktool.open.core.protocol.canonical.Jcs
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.int
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * 设备执行回路（T3.4 任务③，W-M4 第一优先级的端侧接线）：
 *
 * ```
 * 会话 onFrame（FrameVerifier 已验签/解密）
 *   → IntentNormalizer（载荷规范化）
 *   → ExecutorRegistry（指令号路由）
 *   → CommandRunner（真机 UiDriver = [AccessibilityUiDriver]）
 *   → 执行结果经 AtLeastOnce 队列（先落盘后发送）
 *   → socketType=3 RAW_CONFIRM 回报（metaJson.dispatchId 回填）→ 服务端 E10 闭环
 * ```
 *
 * 控制帧（spec §5.7 T3.4 冻结）：
 * - hello_ack：会话建立信号（resumeFromSeq/serverTime 可读；接收计数器已由协议层按
 *   lastReceivedSeq 预置，spec §5.4.2 v1.2.0）；
 * - 903 RESYNC：服务端随 4405 关流重放——重连机制自动以持久确认点重发，此处仅留痕；
 * - 904 request：以端侧执行台账回 904 补报（journal_replay，spec §5.4.5）；
 * - 901/902：凭据轮换/撤销回调（v0.1 无服务端生产路径，回调消费面按冻结 schema 先行）。
 *
 * 入向门禁：[InboundCommandGate]（journal 持久化 + commandId 去重 + epoch 拒旧）
 * **先于**副作用（state-transitions.csv E09 guard）。暂停（FR-52）：CommandRunner
 * 返回 PAUSED 时不发终态回执（只入队语义归上层调度；服务端侧经 904/对账收敛）。
 *
 * 已知边界（如实登记，dodDeferred）：入向确认 seq 的跨进程持久化（SQLite schema 扩列）
 * 与执行台账持久化归 core:protocol-android 车道（T2.2 领地），当前为进程内状态 +
 * journal 出向持久；跨重启由服务端自持久确认点补发 + commandId 去重兜底（不丢不重）。
 */
class DeviceSessionLoop(
    private val credentials: DeviceCredentials,
    private val baseUrl: String,
    private val sessionCrypto: SessionCrypto?,
    /** 出向 AtLeastOnce journal + 入向命令门禁持久层（真机 = SQLite；JVM 测试 = 内存实现）。 */
    private val journal: JournalStore,
    private val scheduler: Scheduler,
    private val clock: () -> Long,
    /** 执行器注册表（单一事实来源：IntentNormalizer 支持集取自 registry.supportedTypes）。 */
    private val registry: ExecutorRegistry,
    /** 界面驱动提供者：真机 = AccessibilityUiDriver；JVM 级联测试 = Fake 驱动。 */
    private val driverProvider: () -> UiDriver,
    private val pauseManager: PauseManager,
    clientVersion: String = "0.1.0",
    /** 传输工厂注入（JVM 级联测试 = Fake；真机默认 OkHttp）。 */
    private val transportFactory: cn.worktool.open.core.protocol.transport.WsTransport.Factory? = null,
    /** 901 凭据轮换回调（新凭据由外部管理者替换存储并重建会话，spec §5.5.1）。 */
    private val onCredentialRotated: ((rotatedTokenHex: String, tokenVersion: Int, serverX25519PublicKeyHex: String) -> Unit)? = null,
    /** 902 撤销回调（外部走强制重配对，spec §5.5.2）。 */
    private val onCredentialRevoked: (() -> Unit)? = null,
    private val onHandshakeAccepted: (() -> Unit)? = null,
    private val persistRenewedCredentials: ((DeviceCredentials, DeviceCredentials) -> Unit)? = null,
    /** 回路事件观察口（审计/日志面；不参与控制流）。 */
    private val onEvent: ((String) -> Unit)? = null,
    private val onCaptureScopeResponse: ((Long,JsonObject?)->Unit)? = null,
    /**
     * 执行回执结构化观察口（产品冲刺 A 车道：主界面指令列表「上次执行状态」数据源）。
     * 与 onEvent 的行文本解耦（文本面向日志，本回调面向 UI 状态机）；不参与控制流。
     */
    private val onExecResult: ((commandId: String, commandType: Int, errorCode: Int, success: Boolean) -> Unit)? = null,
    /**
     * FR-54 端侧干跑门（产品冲刺 A 车道：主界面快捷操作「干跑开关」经
     * SessionRuntime.dryRunEnabled 注入；null/false = 真实执行）。
     * 开 = 指令经 feature:executor CommandRunner.dryRun（同引擎同路径仅构建计划，
     * 零副作用）产出报告，并回 RAW_CONFIRM（errorCode=0）+ metaJson.deviceDryRun=true
     * 标记。口径：干跑无副作用属安全操作，不经暂停门拦截（与 CommandRunner.dryRun
     * 语义一致）；端侧干跑为设备主人的本地预览决定，与服务端「干跑绝不下发设备」
     * （server scheduler pipeline，FR-54）互不冲突——服务端干跑指令不会到达本门。
     */
    private val dryRunGate: (() -> Boolean)? = null,
    private val configurationVersion: () -> Long? = { 0L },
    /**
     * 暂停拦截指令的入队观察口（docs/16 U1/U3）：执行器暂停门拦截的在线指令经此
     * 上抛（commandId/type/接收时间），由 SessionRuntime 接 task-engine
     * PauseManager.enqueue（FR-52 只入队不执行）——待执行队列视图（U3）与运行
     * 时段休眠（U1）共用同一数据源。null = 不上报（历史行为）。
     */
    private val onDeferred: ((commandId: String, commandType: Int, receivedAtMillis: Long) -> Unit)? = null,
    /**
     * U4 过期跳过门（docs/16：TTL 积压门）：提供者返回 >0 毫秒 = 启用。指令接收
     * 时间（dispatch 帧 meta.ts）距今超 TTL → 不下发执行器，直接回执 SKIPPED(过期)；
     * 回放/重复投递同 commandId → journal 去重命中幂等回执（防重放旧指令复活）。
     * 缺省恒 null = 不启用（历史行为）。
     */
    private val expiredTtlMillis: (() -> Long?)? = null,
    /**
     * 采纳项（docs/16 优化-采纳 #12）：513本地资源采集失败重试次数提供者（AppSettings.retryCount
     * → app 装配层策略注入；0/null = 引擎「首错即停」历史语义）。重试在 app 层
     * 整单重跑（feature:executor CommandRunner 不动，计划归属表口径），每次重试
     * 照常过暂停门（暂停优先于重试）。上限钳制 0~5。
     */
    private val retryCountProvider: (() -> Int)? = null,
    /**
     * 会话重建密钥重派器（2026-11-04 会话 9g 主根因）：服务端每会话独立 X25519
     * 密钥对，重连重建会话后须以新 sessionId+serverX25519PublicKey 重派
     * [SessionCrypto]（设备保留配对时同一 ephemeral 私钥）。装配层（Lab/
     * SessionRuntime）持有私钥时注入；null = 协议层自持 ephemeral（W-M6：
     * 仅已有 activeCrypto 时重建 POST 才上送新公钥并派生新密钥；冷启动 null 不自动升级）。
     */
    private val cryptoRebuilder: ((sessionId: String, serverX25519PublicKeyHex: String) -> SessionCrypto?)? = null,
    /**
     * W-M6 fullBatch 批量结果取数（RuntimePortHub.takeBatchOutcomes）：执行器
     * 经 BatchOutcomeSink 上报逐格成败 → RAW_CONFIRM 回执组装时并入
     * successList/failList。null = 首批行为（单目标 target 归档）。
     */
    private val takeBatchOutcomes: (() -> List<TargetOutcome>)? = null,
    /**
     * 凭据重协商签名器（会话 21 自愈，spec §5.5.1；透传 ProtocolClient.V2Session）：
     * 服务端重启凭据失忆 → 重建 POST 401 → Ed25519(deviceId|ts|nonce) 换发新凭据。
     * null = 不自愈（fallback 重试，历史行为）。
     */
    private val renegotiationSigner: ((deviceId: String, ts: Long, nonce: String) -> String)? = null,
    /** Recovery binding is consumed only as part of the authenticated credential commit. */
    private val recoveryBindingRequested: Boolean = false,
    private val commitRecoveryRenewal: ((DeviceCredentials, DeviceCredentials,
        cn.worktool.open.core.protocol.pair.RecoveryBindingGrant?) -> Boolean)? = null,
    private val onRecoveryRenewalFinished: ((DeviceCredentials, SessionCrypto?, Boolean) -> Unit)? = null,
    private val reliableMode: ReliableMode? = null,
    private val ordinarySendClaims: OrdinarySendClaimStore? = null,
    // The ordinary path needs its own reviewed target/account provision. Existing lab
    // calibration is not valid evidence for this production configuration.
    private val ordinaryTrustedSendV2: TrustedSendV2Configuration? = null,
    /** Unprovisioned in SessionRuntime. Requires reviewed UI evidence and reliable durable admission. */
    private val trustedText: TrustedTextConfiguration? = null,
    /** Synthetic-only experiment, deliberately not provisioned in SessionRuntime. */
    private val bestEffortText: BestEffortTextConfiguration? = null,
    /**
     * Screen-evidence 203 adapter provisioning (SessionRuntime assembly): minted per
     * command ONLY by [ClaimedTextAuthority] after the existing durable journal claim
     * (reliable admission; A2-SAFE configuration gate unchanged, no new gate/permission).
     * null (default) keeps 203 blocked exactly as before.
     */
    private val screenEvidenceSend: ScreenEvidenceSendConfiguration? = null,
    /**
     * W1 block 1c — TrustedTextSend V2 生产装配面。null（SessionRuntime 缺省；显式
     * 用户裁决开关 [TrustedSendV2EnableSwitch] 关闭）= 203 保持既有阻断语义不变。
     * 非空时逐指令经 [ClaimedTextAuthority.senderV2] 铸造：身份证据链 BOUND（块 1a）
     * + 注册表校准 profile + 同一 durable journal CAS claim；外来窗口哨兵（块 1b）
     * 由装配面注入。LOCAL_SENT 仍是本地证据；UNKNOWN 绝不自动重发。
     */
    private val trustedSendV2: TrustedSendV2Configuration? = null,
    /** Fresh executors capture these attempt-owned sinks, including their plan callbacks. */
    private val queryRegistryFactory: ((cn.worktool.open.feature.executor.query.QueryResultSink,
        cn.worktool.open.feature.executor.ports.StructuredResultSink) -> ExecutorRegistry)? = null,
    /** Isolated candidate only; deliberately unprovisioned by SessionRuntime. */
    private val terminalDetailsEnabled: Boolean = false,
    /** Local UI evidence only. These flags describe this result, never the current settings.
     * Legacy onExecResult remains source-compatible and is invoked first, unchanged.
     * This observer does not confirm receipt transmission or recipient delivery.
     */
    private val onLocalExecResult: ((commandId: String, commandType: Int, errorCode: Int,
        success: Boolean, deviceDryRun: Boolean, localTextSent: Boolean) -> Unit)? = null,
    /**
     * 已验证业务指令执行队列工厂（2026-11-09 503 闭环修复车道 A）。
     * null = [SerialCommandExecutionQueue]（单线程有界串行——生产 SessionRuntime
     * 与 Lab 同此默认装配，不能只在测试中实例化）；JVM 级联测试注入
     * [DirectCommandExecutionQueue] 保持同步确定性（真实队列有专项异步回归）。
     */
    private val executionQueueFactory: (() -> CommandExecutionQueue)? = null,
) {

    private val codec = EnvelopeCodec()
    private val normalizer = IntentNormalizer(registry.supportedTypes)
    private val driver = driverProvider()
    private val runner = CommandRunner(driver = driver, pauseManager = pauseManager)

    /** 端侧已确认的最高服务端→设备 seq（hello.lastReceivedSeq 来源；逐帧推进）。 */
    private val lastReceivedSeq = AtomicLong(0L)

    /** 执行台账（904 补报数据源）：commandId → 条目。 */
    private val replayLedger = LinkedHashMap<String, ReplayEntry>()
    private val executionConnection = ThreadLocal<Long>()
    private data class ConfirmedUiOutcome(val error: Int, val success: Boolean, val dryRun: Boolean,
        val localTextSent: Boolean, val generation: Long)
    private val pendingUiOutcomes = LinkedHashMap<String, ConfirmedUiOutcome>()

    private data class ReplayEntry(val epoch: Long, val started: Boolean, var outcome: String)

    /** 入向准入上下文（admit → gate.apply → enqueue 的传令桥，reader 线程内同步置空）。 */
    private var pendingCommand: AdmittedCommand? = null
    private var pendingRefusal: Pair<Int, String>? = null

    /** 入向准入上下文（admit → gate.apply → execute 的传令载体；随任务走，不落实例字段）。 */
    private data class AdmittedCommand(
        val commandId: String,
        val type: Int,
        val bean: WeworkMessageBean,
        val epoch: Long,
        val receivedAtMillis: Long,
        /** 新协议 503（dispatch 载荷 queryReceiptVersion=1）：正文/回执双相位持久确认。 */
        val durable503: Boolean,
        /** 提交时刻回路代次（stop/重启推进；执行前不等则丢弃）。 */
        val loopGeneration: Long,
        /** 提交时刻连接代次（断连/重连推进；执行前须 hello-ready 且代次一致）。 */
        val connectionGeneration: Long,
        val configurationRevision: Long?,
        val ordinarySendClaim: OrdinarySendClaim? = null,
    )

    /**
     * 已验证业务指令串行执行队列（2026-11-09 503 闭环修复车道 A）：耗时 UI 执行
     * 移出连接回调线程（心跳/确认帧/控制帧不再排在 49s 页面读取后面）。队满明确
     * 拒绝（显式失败回执）；stop/重启清空积压不自动重跑。
     */
    internal val executionQueue: CommandExecutionQueue = executionQueueFactory?.invoke()
        ?: SerialCommandExecutionQueue(onFault = { t ->
            onEvent?.invoke("执行线程任务异常（已跳过，线程继续）: ${t.javaClass.simpleName}: ${t.message}")
        }) // internal：接线回归断言默认装配 = 真实串行队列（生产/Lab 不注入工厂）

    /** 入向命令门禁（journal 持久化先于副作用，E09 guard；U4 TTL 门注入）。 */
    private val gate = InboundCommandGate(
        store = journal,
        effect = { command -> enqueueAdmitted(command) },
        clock = clock,
        expiredTtlMillis = { expiredTtlMillis?.invoke() },
    )

    private val captureBoundary=Any()
    internal fun <T> withCaptureBoundary(action:()->T):T=synchronized(captureBoundary){action()}

    private val session: ProtocolClient.V2Session = ProtocolClient.V2Session(
        reliableMode = reliableMode,
        captureBoundary = captureBoundary,
        credentials = credentials,
        baseUrl = baseUrl,
        sessionCrypto = sessionCrypto,
        journal = journal,
        scheduler = scheduler,
        clock = clock,
        capabilities = ProtocolClient.Capabilities(
            clientVersion = clientVersion,
            encryptTypeMax = if (sessionCrypto != null) 2 else 0,
            commands = registry.supportedTypes.sorted(),
            ordinarySendAuthority = ordinarySendClaims != null,
        ),
        lastEpoch = { if(reliableMode == null) journal.appliedEpoch() else 0L },
        lastReceivedSeq = { lastReceivedSeq.get() },
        onHelloAck = { ack ->
            handleHelloAck(ack)
            onHandshakeAccepted?.invoke()
        },
        persistRenewedCredentials = persistRenewedCredentials,
        onCommand = { frame, payload, duplicateReAck ->
            handleCommandFrame(frame, payload, duplicateReAck)
        },
        onRejected = { r ->
            invalidateCaptureConsentOnRejectedFrame()
            onEvent?.invoke("拒帧 rule=${r.rule} detail=${r.detail} close=${r.closeCode}")
        },
        transportFactory = transportFactory,
        cryptoRebuilder = cryptoRebuilder,
        renegotiationSigner = renegotiationSigner,
        // Wave11 可靠面协商绑定透传（Lab 装配位驱动；装配层 SessionRuntime 注入，
        // 缺省 false/null = 普通路径零改动）。
        recoveryBindingRequested = recoveryBindingRequested,
        commitRecoveryRenewal = commitRecoveryRenewal,
        onRecoveryRenewalFinished = onRecoveryRenewalFinished,
        // 会话 21 诊断面：WS 断连原因/重建留痕进事件日志（真机 lab 日志可见
        // 「为什么连不上」——此前端点策略拒拨/TLS 失败完全不可见）。
        onTransportEvent = onEvent,
    )

    private var reliableResume: cn.worktool.open.core.protocol.transport.Cancellable? = null
    @Volatile private var loopStopped = true
    private val reliableResumeGeneration=AtomicLong(0L)
    private val sendAuthorityLock = Any()
    @Volatile private var ordinarySendStoreReady = false

    // Preparation may block on SQLite. Runtime performs it before publishing the loop.
    internal fun prepareStart() {
        ordinarySendStoreReady = ordinarySendClaims?.let {
            runCatching { it.recoverStarted() }.onFailure {
                onEvent?.invoke("普通发送权限记录不可用")
            }.isSuccess
        } ?: false
        journal.pruneQuery503Receipts(clock())
        journal.expireSweepCaptureReceipts(clock()) // C1 合同 §1：journal 打开时 24h 过期清扫
    }

    fun start() { prepareStart(); startPrepared() }

    private val startupLock = Any()
    private var retired = false
    private var started = false
    private val sendWindowWatches = mutableListOf<AutoCloseable>()

    /** One-shot activation: a stop before/during preparation cannot be undone. */
    internal fun startPrepared(): Boolean = synchronized(startupLock) {
        if (retired || started) return@synchronized false
        started = true
        synchronized(sendAuthorityLock) {
            reliableResumeGeneration.incrementAndGet()
            loopStopped = false
        }
        try {
            if (TrustedSendV2EnableSwitch.enabled()) {
                val configurations = if (ordinaryTrustedSendV2 === trustedSendV2) listOfNotNull(trustedSendV2)
                    else listOfNotNull(trustedSendV2, ordinaryTrustedSendV2)
                for (configuration in configurations) {
                    // Local lifecycle only. Registration stays outside send and protocol locks.
                    val watch = configuration.openWindowWatch?.invoke() ?: continue
                    if (retired) {
                        watch.close()
                        return@synchronized false
                    }
                    sendWindowWatches.add(watch)
                }
            }
            executionQueue.start()
            session.start() // production transport connects asynchronously; no journal preparation here
            if (reliableMode != null) scheduleReliableResume()
            onEvent?.invoke("执行回路启动 deviceId=${credentials.deviceId}")
            true
        } catch (failure: Throwable) {
            runCatching { stop() }
            throw failure
        }
    }

    internal fun logUploadAuthorization() =
        if (loopStopped) null else session.logUploadAuthorization()

    /** WP-3（2026-11-17）：可靠面可见性只读快照。heldReason 本身 @Volatile，
     *  UI 线程无锁读取；只描述事实，不推断在线或业务状态。 */
    val hasReliableLane: Boolean get() = reliableMode != null
    fun reliableHoldReason(): String? = reliableMode?.heldReason

    fun stop() {
        val watches = synchronized(startupLock) {
            retired = true
            sendWindowWatches.toList().also { sendWindowWatches.clear() }
        }
        synchronized(sendAuthorityLock) {
            loopStopped=true
            reliableResumeGeneration.incrementAndGet()
        }
        watches.forEach { runCatching { it.close() } }
        reliableResume?.cancel()
        executionQueue.shutdown() // 积压任务丢弃（不自动重跑；台账如实登记 UNKNOWN）
        session.stop()
        onEvent?.invoke("执行回路停止")
    }

    /** 当前已确认入向 seq（诊断/测试面）。 */
    fun confirmedSeq(): Long = lastReceivedSeq.get()

    /** 幂等回执源（诊断/测试面）：commandId → 最近一次 RAW_CONFIRM 的 eventId。 */
    fun lastResultEventId(commandId: String): String? = session.lastResultEventId(commandId)

    // ---- hello_ack：会话建立（T3.4 冻结形态；计数推进在 FrameVerifier 完成）----

    private fun handleHelloAck(ack: ControlFrame) {
        lastReceivedSeq.set(ack.meta.seq)
        onEvent?.invoke(
            "hello_ack 会话建立 resumeFromSeq=${ack.longField("resumeFromSeq")} serverTime=${ack.longField("serverTime")}",
        )
        // 2026-11-09 503 闭环修复车道 C：hello_ack 后只查确认不补投——对未确认的
        // 新协议 503 记录发**不含正文**的 receipt probe（服务端命中回确认、未命中
        // 无响应保持 UNKNOWN）。协议层已在 hello_ack 分支 flushPending（业务帧/
        // probe 同为 hello_ack 后发送）；旧 DONE/旧任务/历史 a18125cf 无持久确认
        // 记录，天然不参与，绝不复活或补投。
        if (reliableMode == null) probePendingQuery503Receipts()
        // C1 capture_receipt_v1 重连只读对账（合同 §3/§4）：hello_ack 后仅对 PENDING/SENT 且
        // 未过期记录发一轮**不含正文**的 904 探针（与 503 探针同信封、不同 request）。
        // 服务端命中回 §2 marker、未命中沉默（UNKNOWN，state 不变）；EXPIRED 后不再探针。
        if (reliableMode == null) probePendingCaptureReceipts()
    }

    /** 重连只读对账：未确认 503 记录 → probe（原配对/端点作用域内、未过期、未超次）。 */
    private fun probePendingQuery503Receipts() {
        val now = clock()
        journal.query503Receipts(now).forEach { record ->
            // 作用域闸：跨配对/跨端点一律停止（记录保留，不探测不补投）。
            if (record.deviceId != credentials.deviceId || record.endpoint != baseUrl) {
                onEvent?.invoke("503 确认记录作用域不符（跨配对/端点）→ 保持 UNKNOWN 不探测 commandId=${record.commandId}")
                return@forEach
            }
            if (!journal.bumpQuery503Probe(record.eventId, QUERY503_PROBE_MAX_ATTEMPTS)) {
                onEvent?.invoke("503 确认 probe 次数用尽/已确认 → 保持现状 commandId=${record.commandId} phase=${record.phase.wireName}")
                return@forEach
            }
            val sent = session.sendQuery503ReceiptProbe(record.commandId, record.eventId, record.phase, record.payloadDigest)
            onEvent?.invoke(
                "503 receipt probe 已入队（只读查询，不补投正文）commandId=${record.commandId} " +
                    "phase=${record.phase.wireName} event=${record.eventId.take(8)}… admitted=$sent",
            )
        }
    }

    /**
     * capture receipt 重连只读对账（C1 合同 §3，复用 503 探针 sweep 调度样式）：
     * PENDING/SENT 均仅允许无正文只读对账；仅 hello_ack 后一轮；每行 ≤[CaptureReceiptV1.PROBE_MAX_ATTEMPTS] 次、间隔
     * ≥[CaptureReceiptV1.PROBE_MIN_INTERVAL_MILLIS]（schema v4 原子持久预留）；
     * 沉默保持原 PENDING/SENT；EXPIRED 后不再探针。
     */
    private fun probePendingCaptureReceipts() {
        val records = runCatching { journal.captureReceipts(clock()) }.getOrElse {
            onEvent?.invoke("capture 对账账本不可读；本轮停止，不补投正文")
            return
        }
        records.forEach { record ->
            // Fresh time per record; reservation is persisted BEFORE the network write.
            // A failed/uncertain write consumes the attempt and cooldown, never a body replay.
            val reserved = runCatching { journal.reserveCaptureProbe(record.eventId,
                credentials.deviceId, baseUrl, clock()) }.getOrElse {
                onEvent?.invoke("capture 对账预留未持久化；本轮停止，不发送探针或正文")
                return
            }
            if (!reserved) return@forEach
            val sent = session.sendCaptureReceiptProbe(record.eventId, record.payloadDigest)
            onEvent?.invoke("capture receipt probe（仅元数据）sent=$sent")
        }
    }

    // ---- 载荷分发 ----

    private fun handleCommandFrame(
        frame: V2Frame,
        payload: kotlinx.serialization.json.JsonElement,
        duplicateReAck: Boolean,
    ) {
        lastReceivedSeq.set(frame.meta.seq)
        // Capture control is consumed as original JSON, before bean normalization can hide fields.
        val rawItems=payload as? kotlinx.serialization.json.JsonArray
        if(rawItems?.any { (it as? JsonObject)?.get("request")==JsonPrimitive("capture_scope_v1") }==true) {
            val generation=session.captureScopeGeneration() ?: return
            val only=rawItems.singleOrNull() as? JsonObject
            val body=if(!duplicateReAck && frame.socketType==2 && frame.encryptType==2 && frame.meta.commandId.isEmpty())only else null
            onCaptureScopeResponse?.invoke(generation,body)
            return
        }
        // socketType=3 = 服务端对端出向结果帧的确认/重写（rememberReceipt re-write，
        // 新 eventId + 同 commandId + 无 epoch 载荷）——单向信息，不入门禁：
        // 入门禁则 epoch=0 撞高水位被「拒旧」误伤（会话 21 真机实锤）；若按缺 epoch
        // 去重命中走 reAckOriginal 又与服务端回执重写互为因果（乒乓循环）。
        // 执行只源于 socketType=2 指令载荷（spec §5.4 帧表语义）。
        if (frame.socketType == MessageTypes.SOCKET_RAW_CONFIRM) {
            // 先识别 503 持久确认 ACK marker（{type:503, queryReceipt, eventId,
            // payloadDigest}，经当前会话验签）——不匹配任何持久记录即忽略（伪造/
            // 旧会话/跨指令确认一律拒绝），绝不当作业务指令或普通执行回执，也不回发
            // 任何帧（防确认乒乓）。
            val ackBeans = try {
                codec.beans(payload)
            } catch (e: Exception) {
                onEvent?.invoke("回执帧载荷解析失败: ${e.message}")
                return
            }
            val ackMarker = ackBeans.singleOrNull()
                ?.takeIf { it.type == MessageTypes.GET_MY_INFO && it.extraString("queryReceipt") != null }
            if (ackMarker != null) {
                handleQuery503AckMarker(frame.meta.commandId, ackMarker)
                return
            }
            // capture_receipt_v1 ACK marker（C1 合同 §2：{type:101, captureReceipt:
            // "admitted", eventId, payloadDigest, dataState}，服务端 AdmitCapture
            // 成功后经当前会话签名帧回发）——全字段匹配才 CONFIRMED、冲突→EXPIRED、
            // 不匹配/未知形状静默忽略，不回发任何帧（防乒乓）。
            val captureMarker = ackBeans.singleOrNull()
                ?.takeIf { it.type == 101 && it.extraString(CAPTURE_RECEIPT_MARKER_FIELD) != null }
            if (captureMarker != null) {
                try {
                    handleCaptureAckMarker(captureMarker)
                } catch (_: Exception) {
                    // A verified server receipt is not a successful local durable commit.
                    // Keep metadata for bounded read-only reconciliation; never replay the body.
                    onEvent?.invoke("capture 确认处理异常，持久结果待核；以现有记录为准，仅允许只读对账，不重发正文")
                }
                return
            }
            // W2E：服务端回执 echo/重写（rememberReceipt 面）= 该终态已持久送达的观测
            // 证据——标记后停止重连补发（503/capture marker 已在上方分支提前 return）。
            session.confirmExecResultReceipt(frame.meta.commandId)
            onEvent?.invoke(
                "回执帧已消费（socketType=3 commandId=${frame.meta.commandId} 单向确认，不入门禁）",
            )
            return
        }
        val beans = try { codec.beans(payload) } catch (_: Exception) {
            onEvent?.invoke("载荷解析失败（正文不记录）")
            return
        }
        if(reliableMode != null && beans.any { it.type !in MessageTypes.V2_CONTROL_RANGE }) {
            if(beans.size != 1 || frame.socketType != MessageTypes.SOCKET_MESSAGE_LIST || frame.encryptType != 2) {
                onEvent?.invoke("Reliable command rejected: one encrypted business bean required"); return
            }
            admitReliable(frame,beans.single()); return
        }
        for (bean in beans) {
            when {
                bean.type in MessageTypes.V2_CONTROL_RANGE -> handleControlPayload(frame, bean)
                duplicateReAck -> reAckOriginal(frame.meta.commandId)
                else -> admitCommand(frame, bean, rawItems?.singleOrNull() as? JsonObject)
            }
        }
    }

    /**
     * 幂等回执（§5.4.3，不重复副作用）：重复 eventId 同内容 / journal commandId 去重命中
     * → 以**同 eventId 重建回执帧**（载荷逐值一致 = 同 payloadDigest；新 nonce/ts/seq +
     * 重算 HMAC，CR T34-01）。原样重发旧帧文本会被冻结入站规则拒收（4402/4403/4405+903）。
     */
    private fun reAckOriginal(commandId: String) {
        if (commandId.isEmpty()) return
        if (session.resendExecResult(commandId)) {
            onEvent?.invoke("重复下发 commandId=$commandId → 幂等回执（同 eventId 重建帧：新 nonce/ts/seq + 重算 HMAC）")
        } else {
            onEvent?.invoke("重复下发 commandId=$commandId 无原回执（静默；journal 重放兜底）")
        }
    }

    private fun scheduleReliableResume() {
        val generation=reliableResumeGeneration.get()
        reliableResume=scheduler.schedule(1000) {
            if(loopStopped || generation!=reliableResumeGeneration.get()) return@schedule
            session.withReliableReady {
                if(loopStopped || generation!=reliableResumeGeneration.get()) return@withReliableReady
                val mode=reliableMode ?: return@withReliableReady
                try {
                    mode.journal.commands().filter { it.state in setOf(CommandState.ADMITTED,CommandState.DEFERRED) }.forEach { record ->
                        if(!loopStopped && mode.canSend() && !pauseManager.isPaused()) executeReliableRecord(record)
                    }
                } catch(e: Exception) { mode.hold("deferred_resume_failed");onEvent?.invoke("Reliable resume HELD") }
            }
            if(!loopStopped && generation==reliableResumeGeneration.get()) scheduleReliableResume()
        }
    }

    private fun reliableExecutionTimeCurrent(originalTs: Long, ttlMillis: Long): Boolean {
        val now = clock()
        if (now < originalTs) return false
        // A negative subtraction result also rejects an unrepresentable elapsed duration.
        return ttlMillis <= 0L || now - originalTs in 0L until ttlMillis
    }

    /** Lifetime guard for a CAS already committed by executeReliableRecord; not a second journal. */
    private inner class ClaimedTextAuthority(
        private val record: DurableCommand,
        private val mode: ReliableMode,
        private val loopGeneration: Long,
        private val connectionGeneration: Long,
        private val configRevision: Long?,
        private val originalTs: Long,
        private val ttlMillis: Long,
    ) {
        private var open = true
        private var consumed = false
        fun close() = synchronized(sendAuthorityLock) { open = false }
        private fun valid() = configRevision != null && configurationVersion() == configRevision &&
            open && !loopStopped && !pauseManager.isPaused() && mode.canSend() &&
            loopGeneration == reliableResumeGeneration.get() && connectionGeneration == mode.executionGeneration &&
            reliableExecutionTimeCurrent(originalTs, ttlMillis)

        fun bestEffort(intent: cn.worktool.open.feature.executor.intent.CommandIntent.SendText): cn.worktool.open.feature.executor.commands.BestEffortTextSend? {
            val config = bestEffortText ?: return null
            // Never silently replace strict evidence composition or relax its result contract.
            if (trustedText != null || mode.scope.deviceId != credentials.deviceId) return null
            val admittedIntent = normalizer.normalize(codec.beans(record.body.getValue("payload")).single())
            if (admittedIntent !is NormalizedIntent.Valid || admittedIntent.intent != intent) return null
            val authority = object : cn.worktool.open.feature.executor.commands.BestEffortAuthority {
                override fun consume(request: cn.worktool.open.feature.executor.intent.CommandIntent.SendText) = synchronized(sendAuthorityLock) {
                    if (!valid() || consumed || request != intent) return@synchronized false
                    val persisted = mode.journal.command(record.id) ?: return@synchronized false
                    if (persisted.state != CommandState.STARTED || persisted.canonical != record.canonical) return@synchronized false
                    consumed = true
                    true
                }
                override fun active() = synchronized(sendAuthorityLock) { valid() }
                override fun withAction(action: () -> Unit): Boolean {
                    var ran = false
                    session.withReliableReady {
                        synchronized(sendAuthorityLock) {
                            if (valid() && consumed) { ran = true; action() }
                        }
                    }
                    return ran
                }
            }
            return cn.worktool.open.feature.executor.commands.BestEffortTextSend(driver, authority, config.rules)
        }

        fun sender(intent: cn.worktool.open.feature.executor.intent.CommandIntent.SendText): cn.worktool.open.feature.executor.commands.TrustedTextSend? {
            val config = trustedText ?: return null
            if (config.scope.device != mode.scope.deviceId || config.scope.device != credentials.deviceId || !config.scope.valid()) return null
            val admittedIntent = normalizer.normalize(codec.beans(record.body.getValue("payload")).single())
            if (admittedIntent !is NormalizedIntent.Valid || admittedIntent.intent != intent) return null
            val attempt = object : cn.worktool.open.feature.executor.commands.DurableSendAttempt {
                override fun claim(request: cn.worktool.open.feature.executor.intent.CommandIntent.SendText,
                    scope: cn.worktool.open.feature.executor.commands.SendScope): Boolean = synchronized(sendAuthorityLock) {
                    if (!valid() || consumed || request != intent || scope != config.scope) return@synchronized false
                    val persisted = mode.journal.command(record.id) ?: return@synchronized false
                    if (persisted.state != CommandState.STARTED || persisted.canonical != record.canonical) return@synchronized false
                    consumed = true
                    true
                }
            }
            fun <T> mutate(action: () -> T): T? {
                var result: T? = null
                session.withReliableReady {
                    synchronized(sendAuthorityLock) {
                        if (valid() && consumed) result = action()
                    }
                }
                return result
            }
            val guardedUi = object : cn.worktool.open.feature.executor.commands.TrustedTextUi {
                override fun snapshot() = synchronized(sendAuthorityLock) {
                    if (valid()) config.ui.snapshot() else null
                }
                override fun inputIfUnchanged(before: cn.worktool.open.feature.executor.commands.SendSnapshot, text: String) =
                    mutate { config.ui.inputIfUnchanged(before, text) } == true
                override fun sendIfUnchanged(before: cn.worktool.open.feature.executor.commands.SendSnapshot) =
                    mutate { config.ui.sendIfUnchanged(before) }
                override fun pause() = config.ui.pause()
            }
            return cn.worktool.open.feature.executor.commands.TrustedTextSend(guardedUi, attempt, config.scope)
        }

        /**
         * W1 block 1c — TrustedTextSend V2 mint. Same admission as the strict v1 path:
         * the durable CAS gates the attempt. Assembly also requires independent evidence
         * of the current WeCom account and conversation for this intent. Missing evidence
         * blocks 203. Authority loss mid-flight (session stop, pause, config change,
         * accessibility unbind via snapshot null) resolves UNKNOWN with fault
         * classification, never success and never auto-retry.
         */
        fun senderV2(intent: cn.worktool.open.feature.executor.intent.CommandIntent.SendText):
            cn.worktool.open.feature.executor.commands.TrustedTextSendV2? {
            val config = trustedSendV2 ?: return null
            val admittedIntent = normalizer.normalize(codec.beans(record.body.getValue("payload")).single())
            if (admittedIntent !is NormalizedIntent.Valid || admittedIntent.intent != intent) return null
            if (mode.scope.deviceId != credentials.deviceId) return null
            return makeTrustedV2Sender(config, intent, record.id,
                active = { synchronized(sendAuthorityLock) { valid() } },
                read = { snapshot -> synchronized(sendAuthorityLock) { if (valid()) snapshot() else null } },
                consume = {
                    synchronized(sendAuthorityLock) {
                        if (!valid() || consumed) return@synchronized false
                        val persisted = mode.journal.command(record.id)
                        if (persisted?.state != CommandState.STARTED || persisted.canonical != record.canonical)
                            return@synchronized false
                        consumed = true
                        true
                    }
                },
                mutate = { action ->
                    var applied = false
                    session.withReliableReady {
                        synchronized(sendAuthorityLock) {
                            if (valid() && consumed) applied = action()
                        }
                    }
                    applied
                },
            )
        }

        /**
         * Screen-evidence 203 adapter, minted only from this successful durable CAS (same
         * admission as the strict path; A2-SAFE configuration gate stays in front, unchanged).
         * Strict reviewed composition (trustedText / trustedSendV2) stays authoritative when provisioned.
         * LOCAL_SENT is screen evidence only; recipient delivery is never claimed.
         */
        fun evidenceSender(intent: cn.worktool.open.feature.executor.intent.CommandIntent.SendText):
            cn.worktool.open.feature.executor.commands.ScreenEvidenceTextSend? {
            val config = screenEvidenceSend ?: return null
            if (trustedText != null || trustedSendV2 != null || mode.scope.deviceId != credentials.deviceId) return null
            val admittedIntent = normalizer.normalize(codec.beans(record.body.getValue("payload")).single())
            if (admittedIntent !is NormalizedIntent.Valid || admittedIntent.intent != intent) return null
            val authority = object : cn.worktool.open.feature.executor.commands.ClaimedSendAuthority {
                override fun claim(request: cn.worktool.open.feature.executor.intent.CommandIntent.SendText):
                    Boolean = synchronized(sendAuthorityLock) {
                    if (!valid() || consumed || request != intent) return@synchronized false
                    val persisted = mode.journal.command(record.id) ?: return@synchronized false
                    if (persisted.state != CommandState.STARTED || persisted.canonical != record.canonical) return@synchronized false
                    consumed = true
                    true
                }
                override fun <T : Any> act(action: () -> T): T? {
                    // Validity is rechecked before each phase; the guard is not held during
                    // the action and is not atomic with the external app (session/stop guard only).
                    val allowed = synchronized(sendAuthorityLock) { valid() && consumed }
                    return if (allowed) action() else null
                }
            }
            return cn.worktool.open.feature.executor.commands.ScreenEvidenceTextSend(
                driver, authority, config.rules, config.timeouts)
        }
    }

    private fun executeReliableRecord(record: DurableCommand) {
        val mode=reliableMode ?: return
        // Called under the session authority; a snapshot never grants future execution permission.
        if(loopStopped || !mode.canSend() || pauseManager.isPaused()) return
        val bean=codec.beans(record.body.getValue("payload")).single()
        val originalTs=record.body.getValue("originalTs").jsonPrimitive.long
        val configRevision = configurationVersion()
        val ttl=record.body.getValue("originalTtlMillis").jsonPrimitive.long
        val loopGeneration = reliableResumeGeneration.get()
        val connectionGeneration = mode.executionGeneration
        if(!mode.journal.claim(record.id)) return
        val ctx = AdmittedCommand(
            commandId = record.id, type = bean.type, bean = bean, epoch = record.epoch,
            receivedAtMillis = originalTs, durable503 = false, // reliable 专用装配不走 503 新链路
            loopGeneration = loopGeneration, connectionGeneration = connectionGeneration,
            configurationRevision = configRevision,
        )
        try {
            if(!reliableExecutionTimeCurrent(originalTs, ttl)) reportResult(record.id,bean.type,EXEC_ERROR_SKIPPED_EXPIRED,"Expired before execution",null,0L,false,skippedExpired=true,epoch=record.epoch)
            else {
                // Mint only from this successful durable CAS, never from a STARTED lookup.
                val authority = ClaimedTextAuthority(record, mode, loopGeneration, connectionGeneration, configRevision, originalTs, ttl)
                try { executeCommand(ctx, authority) }
                finally { authority.close() }
            }
        } finally { takeQueryResults(record.id) }
    }

    private fun admitReliable(frame: V2Frame, bean: WeworkMessageBean) {
        val mode=reliableMode ?: return
        try {
            val id=frame.meta.commandId
            require(id.isNotEmpty())
            val originalTs=(bean.extras["originalCreatedAt"] as? JsonPrimitive)?.longOrNull ?: -1L
            require(originalTs > 0) { "Reliable command requires immutable payload timestamp" }
            val payload=codec.listElement(listOf(bean))
            val existing=mode.journal.command(id)
            // Preserve the originally admitted TTL even if local configuration changed later.
            val ttl = if (existing != null) {
                existing.body.getValue("originalTtlMillis").jsonPrimitive.long
            } else {
                val configRevision = configurationVersion()
                if (configRevision == null) {
                    mode.hold("security_configuration_not_ready")
                    onEvent?.invoke("Reliable admission HELD: security configuration not ready; no journal record created")
                    return
                }
                val observedTtl = expiredTtlMillis?.invoke() ?: 0L
                if (configurationVersion() != configRevision) {
                    mode.hold("security_configuration_changed")
                    onEvent?.invoke("Reliable admission HELD: security configuration changed during TTL read; no journal record created")
                    return
                }
                observedTtl
            }
            val body=JsonObject(mode.scope.fields()+mapOf("commandId" to JsonPrimitive(id), "type" to JsonPrimitive(bean.type),
                "epoch" to JsonPrimitive(epochOf(bean)), "originalTs" to JsonPrimitive(originalTs), "originalTtlMillis" to JsonPrimitive(ttl),
                "payload" to payload,"payloadDigest" to JsonPrimitive(Digests.sha256Hex(Jcs.canonicalize(payload).toByteArray(Charsets.UTF_8)))))
            val record=mode.journal.admit(DurableCommand(body,if(pauseManager.isPaused()) CommandState.DEFERRED else CommandState.ADMITTED))
            when(record.state) {
                CommandState.COMPLETED -> { session.resendExecResult(id); return }
                CommandState.STARTED,CommandState.UNKNOWN -> { onEvent?.invoke("Reliable command UNKNOWN: no automatic execution"); return }
                else -> Unit
            }
            if(pauseManager.isPaused()) { onDeferred?.invoke(id,bean.type,originalTs); return }
            executeReliableRecord(record)
        } catch(e: Exception) {
            mode.hold("command_storage_or_identity_failure")
            onEvent?.invoke("Reliable command HELD: ${e.javaClass.simpleName}")
        }
    }

    /** E09 门禁：持久化 + commandId 去重 + epoch 拒旧 + U4 TTL 过期跳过，先于副作用。 */
    private fun admitCommand(frame: V2Frame, bean: WeworkMessageBean, raw: JsonObject?) {
        val commandId = frame.meta.commandId
        if (commandId.isEmpty()) {
            onEvent?.invoke("业务载荷缺 meta.commandId → 拒收 type=${bean.type}")
            return
        }
        val epoch = epochOf(bean)
        // U4 指令接收时间：**载荷 ts 优先**（数值 epoch 毫秒，服务端 flushQueued 对积压
        // 指令重建签名帧时注入原创建时间的位置——server/gateway withEpoch 同一注入点）；
        // 缺失时退化 frame.meta.ts。如实登记：FrameVerifier 冻结规则 ts±30s（4403），
        // 线上帧的 meta.ts 恒新鲜 → 退化路径下 TTL 门不触发（等价关闭）；服务端后续
        // 在积压载荷注入 ts 后本门即生效，端侧无需发版（契约联动点）。
        val receivedAt = payloadTsOf(bean).takeIf { it >= 0 } ?: frame.meta.ts
        // Every new 503 requires explicit numeric v1; missing versions cannot
        // fall back to the legacy unconfirmed-success path.
        val receiptVersion = queryReceiptVersionOf(bean)
        val durable503 = bean.type == MessageTypes.GET_MY_INFO
        if (durable503 && receiptVersion != QUERY503_RECEIPT_VERSION) {
            pendingRefusal = EXEC_ERROR_QUERY_RECEIPT_UNSUPPORTED to
                "queryReceiptVersion=${bean.extras["queryReceiptVersion"]} 不支持（本端仅数值 v${QUERY503_RECEIPT_VERSION}）"
        }
        val sendClaim = if (ordinarySendClaims != null && bean.type == 203 && frame.encryptType == 2 &&
            frame.socketType == MessageTypes.SOCKET_MESSAGE_LIST && raw != null
        ) OrdinarySendAuthorityV1.parse(raw, frame.meta, credentials.deviceId, baseUrl, clock()) else null
        pendingCommand = AdmittedCommand(
            commandId = commandId,
            type = bean.type,
            bean = bean,
            epoch = epoch,
            receivedAtMillis = receivedAt,
            durable503 = durable503,
            loopGeneration = reliableResumeGeneration.get(),
            connectionGeneration = session.queryOutputGeneration(),
            configurationRevision = configurationVersion(),
            ordinarySendClaim = sendClaim,
        )
        try {
            val decision = gate.apply(
                InboundCommandGate.InboundCommand(commandId, bean.type, epoch, receivedAt),
            )
            when (decision) {
                InboundCommandGate.Decision.Applied -> Unit
                InboundCommandGate.Decision.AlreadyApplied -> {
                    onEvent?.invoke("commandId=$commandId 已执行（journal 去重）→ 幂等回执")
                    reAckOriginal(commandId)
                }
                is InboundCommandGate.Decision.RejectedOld ->
                    onEvent?.invoke("commandId=$commandId epoch=${decision.epoch} < 水位 ${decision.appliedEpoch} → 拒旧")
                is InboundCommandGate.Decision.Expired -> {
                    // U4：过期积压门——不下发执行器，回执 SKIPPED(过期)；journal 已记录
                    // 去重（重复投递/回放 → AlreadyApplied 幂等回执，防旧指令复活）。
                    ledger(commandId, epoch, started = false, outcome = "skipped_expired")
                    reportResult(
                        commandId, bean.type, EXEC_ERROR_SKIPPED_EXPIRED,
                        "指令已过期跳过执行", null, clock() - receivedAt,
                        success = false, skippedExpired = true, durable503 = durable503, epoch = epoch,
                    )
                    onEvent?.invoke(
                        "commandId=$commandId 指令已过期跳过执行（age=${decision.ageMillis}ms > TTL=${decision.ttlMillis}ms）",
                    )
                }
            }
        } finally {
            pendingCommand = null
            pendingRefusal = null
        }
    }

    /**
     * 门禁 effect：持久化/去重通过后把已验证指令转入串行执行队列（车道 A）。
     * 队列满/未启动 → 明确拒绝（显式失败回执），不静默成功、不无界积压。
     */
    private fun enqueueAdmitted(command: InboundCommandGate.InboundCommand) {
        val ctx = pendingCommand ?: return
        val refusal = pendingRefusal
        if (refusal != null) {
            ledger(ctx.commandId, ctx.epoch, started = false, outcome = "unsupported_query_receipt")
            reportResult(
                ctx.commandId, ctx.type, refusal.first, refusal.second, null, 0L,
                success = false, durable503 = ctx.durable503, epoch = ctx.epoch,
            )
            onEvent?.invoke("commandId=${ctx.commandId} ${refusal.second} → 明确失败（不执行不退回旧路径）")
            return
        }
        val admitted = executionQueue.submit { runAdmitted(ctx) }
        if (!admitted) {
            ledger(ctx.commandId, ctx.epoch, started = false, outcome = "refused_queue_full")
            reportResult(
                ctx.commandId, ctx.type, EXEC_ERROR_EXECUTION_QUEUE_FULL,
                "执行队列已满，指令被明确拒绝（不积压）", null, 0L,
                success = false, durable503 = ctx.durable503, epoch = ctx.epoch,
            )
            onEvent?.invoke("commandId=${ctx.commandId} 执行队列满 → 明确拒绝")
        } else {
            onEvent?.invoke("commandId=${ctx.commandId} 已入串行执行队列（代次=${ctx.loopGeneration}）")
        }
    }

    /**
     * 串行 worker 执行入口：执行前复核 stop、回路代次、连接代次（hello-ready）、
     * 原 TTL——排队旧代次不执行；stop/重启不自动重跑。任一不过即明确登记/回执，
     * 不触 UI。
     */
    private fun runAdmitted(ctx: AdmittedCommand) = synchronized(PROCESS_EXECUTION_LOCK) {
        executionConnection.set(ctx.connectionGeneration)
        try { runAdmittedOwned(ctx) } finally { executionConnection.remove() }
    }

    private fun runAdmittedOwned(ctx: AdmittedCommand) {
        if (loopStopped || ctx.loopGeneration != reliableResumeGeneration.get()) {
            ledger(ctx.commandId, ctx.epoch, started = false, outcome = "dropped_stopped")
            onEvent?.invoke("commandId=${ctx.commandId} 回路停止/重启 → 排队任务丢弃（不自动重跑）")
            return
        }
        if (ctx.configurationRevision == null || configurationVersion() != ctx.configurationRevision) {
            executeCommand(ctx) // reports explicit configuration refusal, without business entry
            return
        }
        val ttl = expiredTtlMillis?.invoke()
        if (ttl != null && ttl > 0 && ctx.receivedAtMillis >= 0 && clock() - ctx.receivedAtMillis > ttl) {
            ledger(ctx.commandId, ctx.epoch, started = false, outcome = "skipped_expired")
            reportResult(
                ctx.commandId, ctx.type, EXEC_ERROR_SKIPPED_EXPIRED,
                "指令已过期跳过执行（排队期间超 TTL）", null, clock() - ctx.receivedAtMillis,
                success = false, skippedExpired = true, durable503 = ctx.durable503, epoch = ctx.epoch,
            )
            onEvent?.invoke("commandId=${ctx.commandId} 排队期间超 TTL → 跳过执行")
            return
        }
        if (!session.canPublishQueryOutput(ctx.connectionGeneration)) {
            ledger(ctx.commandId, ctx.epoch, started = false, outcome = "refused_connection_superseded")
            reportResult(
                ctx.commandId, ctx.type, EXEC_ERROR_EXECUTION_SUPERSEDED,
                "连接代次已变化或会话未就绪，排队任务不再执行", null, 0L,
                success = false, durable503 = ctx.durable503, epoch = ctx.epoch,
            )
            onEvent?.invoke("commandId=${ctx.commandId} 连接代次变化/hello 未就绪 → 明确拒绝执行（旧代次不执行）")
            return
        }
        executeCommand(ctx)
    }

    /** 服务端 503 持久确认 ACK marker 消费（车道 B；帧已经当前会话验签）。 */
    private fun handleQuery503AckMarker(commandId: String, marker: WeworkMessageBean) {
        if (loopStopped || !session.canPublishQueryOutput(session.queryOutputGeneration())) return
        val phase = when (marker.extraString("queryReceipt")) {
            Query503Phase.BODY.wireName -> Query503Phase.BODY
            Query503Phase.RESULT.wireName -> Query503Phase.RESULT
            else -> {
                onEvent?.invoke("503 确认帧 phase 非法 → 忽略（状态不变）")
                return
            }
        }
        val eventId = marker.extraString("eventId")
        val digest = marker.extraString("payloadDigest")
        if (eventId.isNullOrEmpty() || digest.isNullOrEmpty()) {
            onEvent?.invoke("503 确认帧身份字段缺失 → 忽略（状态不变）")
            return
        }
        val confirmed = journal.confirmQuery503Receipt(commandId, phase, eventId, digest, credentials.deviceId, baseUrl, clock())
        if (!confirmed) {
            val existing = journal.query503Receipt(commandId, phase)
            if (existing != null && existing.confirmed() && existing.eventId == eventId && existing.payloadDigest == digest) {
                onEvent?.invoke("503 ${phase.wireName} 确认帧重复（已确认）→ 幂等忽略")
            } else {
                onEvent?.invoke("503 确认帧身份不匹配（无记录或 commandId/eventId/phase/digest 不一致）→ 拒绝，状态不变")
            }
            return
        }
        if (phase == Query503Phase.RESULT) {
            // 成功台账只在真实回执被服务端持久接纳后推进——904 不再据本地 success
            // 合成 timeCost=0 成功；真实执行耗时保留在已发送回执帧内不动。
            val outcome = synchronized(pendingUiOutcomes) { pendingUiOutcomes.remove(commandId) }
            if (outcome != null && !loopStopped && outcome.generation == reliableResumeGeneration.get()) {
                synchronized(replayLedger) {
                    replayLedger[commandId]?.outcome = if (outcome.success) "success" else "failure"
                }
                onExecResult?.invoke(commandId, 503, outcome.error, outcome.success)
                onLocalExecResult?.invoke(commandId, 503, outcome.error, outcome.success, outcome.dryRun, outcome.localTextSent)
            }
            onEvent?.invoke("503 result durable receipt confirmed; execution outcome is independent commandId=$commandId")
        } else {
            onEvent?.invoke("503 body 服务端持久接纳确认 commandId=$commandId event=${eventId.take(8)}…")
        }
        // 不回发任何帧（防确认乒乓）
    }

    /**
     * capture_receipt_v1 ACK marker 消费（C1 合同 §2 + §8 v1.1 修订；帧已经当前会话验签）：
     * - eventId 匹配且（observed 必须摘要匹配；revoked/expired 可缺失摘要）→ CONFIRMED
     *   （§8.4：服务端 body 已被撤销/过期清理时省略摘要字段，端侧不得因摘要缺失拒确认）；
     * - dataState=conflict → 一律 EXPIRED + 诊断留痕（不依赖摘要比对，§8.3）；
     * - **v1.2 §9-F03 词表冻结**：dataState=observed 必须摘要匹配；revoked/expired 可缺失摘要 → CONFIRMED（revoked/expired = 服务端持久接纳发生过、body
     *   已按撤销/过期清理——§3 探针应答形态）；conflict → EXPIRED；
     * - 摘要存在且不匹配、无记录、其余未知 dataState 值 → 静默忽略（状态不变）；
     * - 沉默（无响应）不进入本分支，state 保持 SENT（探针语义，§3）。
     * 绝不回发任何帧（防确认乒乓）。
     */
    private fun handleCaptureAckMarker(marker: WeworkMessageBean) {
        if (loopStopped || !session.canPublishQueryOutput(session.queryOutputGeneration())) return
        if (marker.extraString(CAPTURE_RECEIPT_MARKER_FIELD) != CaptureReceiptV1.MARKER_ADMITTED) {
            onEvent?.invoke("capture 确认帧 marker 值非法 → 忽略（状态不变）")
            return
        }
        val eventId = marker.extraString("eventId")
        if (eventId.isNullOrEmpty()) {
            onEvent?.invoke("capture 确认帧身份字段缺失 → 忽略（状态不变）")
            return
        }
        // §8.4/§9-F03：摘要缺失/空 = 服务端 body 已清理（撤销/过期），仍证明持久接纳发生过
        val digest = marker.extraString("payloadDigest")?.takeIf { it.isNotEmpty() }
        val dataState = marker.extraString("dataState")
        val existing = journal.captureReceipt(eventId)
        when {
            existing == null ->
                onEvent?.invoke("capture 确认帧无匹配记录 → 忽略（状态不变）event=${eventId.take(8)}…")
            existing.target != credentials.deviceId || existing.endpoint != baseUrl ->
                onEvent?.invoke("capture 确认帧作用域不符 → 忽略（状态不变）")
            dataState == CaptureReceiptV1.DATA_STATE_OBSERVED && digest == null ->
                onEvent?.invoke("capture observed 确认帧缺少摘要 → 忽略（状态不变）")
            dataState == CaptureReceiptV1.DATA_STATE_CONFLICT -> {
                val expired = journal.expireCaptureReceipt(eventId, clock())
                onEvent?.invoke(if (expired)
                    "capture 冲突 marker（服务端有分歧记录）→ EXPIRED，不重发 event=${eventId.take(8)}…"
                    else "capture 冲突 marker 未更新持久记录；以现有记录为准，不重发正文")
            }
            // observed 缺摘要已拒绝；redacted revoked/expired 仅确认历史接纳。
            dataState != null && dataState in CaptureReceiptV1.CONFIRMING_DATA_STATES && digest != null && existing.payloadDigest != digest ->
                onEvent?.invoke("capture 确认帧 digest 不匹配 → 忽略（状态不变）event=${eventId.take(8)}…")
            dataState != null && dataState in CaptureReceiptV1.CONFIRMING_DATA_STATES -> {
                // 摘要缺失/空 → 以本地自算值确认；摘要匹配 → 同值确认
                val confirmed = journal.confirmCaptureReceipt(eventId, existing.payloadDigest, clock())
                onEvent?.invoke(
                    if (confirmed) "capture 服务端持久接纳已确认 event=${eventId.take(8)}…（dataState=$dataState）"
                    else "capture 确认帧未更新持久记录（可能重复、过期或已终态）；不新增确认结论 event=${eventId.take(8)}…",
                )
            }
            else -> onEvent?.invoke("capture 确认帧 dataState 未知（$dataState）→ 忽略（状态不变）")
        }
        // 不回发任何帧（防确认乒乓）
    }

    /** dispatch 载荷 epoch 字段（spec §5.7.2 v1.2.0 冻结；缺失按 0 = 不拒旧仅去重）。 */
    private fun epochOf(bean: WeworkMessageBean): Long =
        (bean.extras["epoch"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: 0L

    /** dispatch 载荷 ts 字段（U4：指令原创建时间，epoch 毫秒；缺失 -1）。 */
    private fun payloadTsOf(bean: WeworkMessageBean): Long =
        (bean.extras["ts"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: -1L

    /** dispatch queryReceiptVersion: missing/unsupported versions refuse 503 execution. */
    private fun queryReceiptVersionOf(bean: WeworkMessageBean): Int? =
        (bean.extras["queryReceiptVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

    // ---- 真实执行 + RAW_CONFIRM（本类唯一副作用入口，经 gate → 串行执行队列调用）----

    private fun executeCommand(ctx: AdmittedCommand, textAuthority: ClaimedTextAuthority? = null) {
        // Even an observer exception or early return cannot retain raw query data.
        try {
            executeCommandOwned(ctx, textAuthority)
        } finally {
            takeQueryResults(ctx.commandId)
            // W2-3/W2D：未走 reportResult 冲刷的早退路径（暂停/实验文本等）不留
            // 残帧——暂停指令不发终态回执（FR-52），其缓冲推送一并丢弃（不产生
            // 「推送已达而终态永缺席」形态；恢复执行时重新采集），清空兼防泄漏兜底。
            synchronized(deferredStructuredPushes) { deferredStructuredPushes.remove(ctx.commandId) }
        }
    }

    private fun makeTrustedV2Sender(
        config: TrustedSendV2Configuration,
        intent: CommandIntent.SendText,
        commandId: String,
        active: () -> Boolean,
        read: (() -> SendSnapshotV2?) -> SendSnapshotV2?,
        consume: () -> Boolean,
        mutate: (() -> Boolean) -> Boolean,
    ): TrustedTextSendV2? {
        if (!active()) return null
        val installed = config.installedTargetVersion()
        val configured = config.scopeFor(intent.targetRoom, installed)
        if (configured.device != credentials.deviceId) return null
        val provision = config.assembly.assemble(configured, intent.targetRoom, installed) { reason ->
            onEvent?.invoke("Trusted send V2 unavailable commandId=$commandId reason=$reason")
        } ?: return null
        val attempt = object : DurableSendAttempt {
            override fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean =
                request == intent && scope == provision.scope && consume()
        }
        val inner = provision.ui
        val diagnostics = inner as? TrustedTextUiV2Diagnostics
        val guarded = object : TrustedTextUiV2, TrustedTextUiV2Diagnostics {
            override fun snapshot() = read(inner::snapshot)
            override fun inputIfUnchanged(before: SendSnapshotV2, text: String) =
                mutate { inner.inputIfUnchanged(before, text) }
            override fun sendIfUnchanged(before: SendSnapshotV2) = mutate { inner.sendIfUnchanged(before) }
            override fun pause() = inner.pause()
            override fun lastObservationFailure() = if (active()) diagnostics?.lastObservationFailure() else
                SendObservationFailure(SendFaultKind.AUTHORITY_LOST, "send claim no longer current")
        }
        return TrustedTextSendV2(guarded, attempt, provision.scope)
    }

    /** Normalized ordinary 203 never reaches the legacy registry execution path. */
    private fun executeOrdinarySend(ctx: AdmittedCommand, intent: CommandIntent.SendText, startedAt: Long) {
        val store = ordinarySendClaims ?: return
        fun report(localSent: Boolean, reason: String?) {
            ledger(ctx.commandId, ctx.epoch, started = localSent,
                outcome = if (localSent) "success" else "never_started")
            reportResult(ctx.commandId, ctx.type, if (localSent) 0 else ExecutorErrorCodes.ACTION_REJECTED,
                reason, null, clock() - startedAt, success = localSent, localTextSent = localSent, epoch = ctx.epoch)
        }
        val claim = ctx.ordinarySendClaim
        if (claim == null) {
            report(false, "NOT_ATTEMPTED: missing verified send authority")
            return
        }
        fun valid(): Boolean {
            val now = clock()
            val ttl = expiredTtlMillis?.invoke()
            return ordinarySendStoreReady && !loopStopped && ctx.loopGeneration == reliableResumeGeneration.get() &&
                ctx.configurationRevision != null && configurationVersion() == ctx.configurationRevision &&
                !pauseManager.isPaused() && now in claim.createdAt until claim.expiresAt &&
                (ttl == null || ttl <= 0 || now - claim.createdAt < ttl)
        }
        if (!valid() || !session.canClaimOrdinarySend(ctx.connectionGeneration, claim.tokenVersion)) {
            report(false, "NOT_ATTEMPTED: send authority is unavailable or expired")
            return
        }
        try {
            when (store.beginResult(claim, clock())) {
                OrdinarySendBeginResult.STARTED -> Unit
                OrdinarySendBeginResult.CAPACITY_EXHAUSTED -> {
                    report(false, "NOT_ATTEMPTED: send authority store capacity exhausted")
                    return
                }
                OrdinarySendBeginResult.RETAINED_OR_UNAVAILABLE -> {
                    onEvent?.invoke("Ordinary send claim refused or already retained; no retry")
                    return
                }
            }
            var consumed = false
            fun withCurrent(block: () -> Boolean): Boolean =
                session.withOrdinarySendReady(ctx.connectionGeneration, claim.tokenVersion) {
                    synchronized(sendAuthorityLock) {
                        valid() && store.isStarted(claim) && block()
                    }
                }
            var result = OrdinarySendOutcome.UNKNOWN
            try {
                val config = ordinaryTrustedSendV2
                if (withCurrent { true }) {
                    // D1=③（2026-12-03）：没有 V2 裁决装配时，持机人开启的屏幕证据适配器（上屏校验）复用同一
                    // durable claim——claim 只消费一次、每个动作都受 withCurrent（时效/配置版本/暂停）约束；LOCAL_SENT 才算成功。
                    val sender: cn.worktool.open.feature.executor.commands.TextSendEvidence? = config?.let {
                        makeTrustedV2Sender(it, intent, ctx.commandId,
                            active = { withCurrent { true } },
                            read = { snapshot ->
                                var observed: SendSnapshotV2? = null
                                withCurrent { observed = snapshot(); true }
                                observed
                            },
                            consume = { withCurrent { if (consumed) false else { consumed = true; true } } },
                            mutate = { action -> withCurrent { consumed && action() } },
                        )
                    } ?: screenEvidenceSend?.let { se ->
                        cn.worktool.open.feature.executor.commands.ScreenEvidenceTextSend(
                            driver,
                            object : cn.worktool.open.feature.executor.commands.ClaimedSendAuthority {
                                override fun claim(request: cn.worktool.open.feature.executor.intent.CommandIntent.SendText): Boolean =
                                    withCurrent { if (consumed) false else { consumed = true; true } }
                                override fun <T : Any> act(action: () -> T): T? =
                                    if (withCurrent { true }) action() else null
                            },
                            se.rules, se.timeouts,
                        )
                    }
                    result = when (sender?.execute(intent)?.observation) {
                        SendObservation.LOCAL_SENT -> OrdinarySendOutcome.LOCAL_SENT
                        SendObservation.UNKNOWN, SendObservation.LOCAL_FAILED -> OrdinarySendOutcome.UNKNOWN
                        else -> OrdinarySendOutcome.NOT_ATTEMPTED
                    }
                    // If authority vanished between the last observation and persistence,
                    // leave uncertainty rather than reporting a fresh successful execution.
                    if (!withCurrent { true }) result = OrdinarySendOutcome.UNKNOWN
                }
            } finally {
                if (result == OrdinarySendOutcome.LOCAL_SENT) {
                    if (!withCurrent { store.finish(claim, OrdinarySendOutcome.LOCAL_SENT) }) {
                        result = OrdinarySendOutcome.UNKNOWN
                        store.finish(claim, result)
                    }
                } else if (!store.finish(claim, result)) result = OrdinarySendOutcome.UNKNOWN
            }
            when (result) {
                OrdinarySendOutcome.LOCAL_SENT -> report(true, null)
                OrdinarySendOutcome.NOT_ATTEMPTED ->
                    report(false, "NOT_ATTEMPTED: verified WeCom account and conversation evidence unavailable")
                OrdinarySendOutcome.UNKNOWN -> onEvent?.invoke("Ordinary send execution UNKNOWN; no retry")
            }
        } catch (_: Exception) {
            onEvent?.invoke("Ordinary send execution or storage UNKNOWN; no retry")
        }
    }

    private fun executeCommandOwned(ctx: AdmittedCommand, textAuthority: ClaimedTextAuthority?) {
        val commandId = ctx.commandId
        val type = ctx.type
        val bean = ctx.bean
        val epoch = ctx.epoch
        val startedAt = clock()
        val configVersion = ctx.configurationRevision
        if (configVersion == null || configurationVersion() != configVersion) {
            ledger(commandId, epoch, started = false, outcome = "never_started")
            reportResult(commandId, type, ExecutorErrorCodes.ACTION_REJECTED,
                "安全配置未可靠加载或保存未确认；未执行", null, 0L, success = false,
                durable503 = ctx.durable503, epoch = epoch)
            return
        }
        val normalized = normalizer.normalize(bean)
        if (normalized !is NormalizedIntent.Valid) {
            val (code, reason) = when (normalized) {
                is NormalizedIntent.Unsupported ->
                    ExecutorErrorCodes.COMMAND_UNSUPPORTED to "指令 $type 未注册执行器"
                is NormalizedIntent.Invalid ->
                    ExecutorErrorCodes.PAYLOAD_INVALID to "载荷不合法：${normalized.field} ${normalized.reason}"
                else -> ExecutorErrorCodes.STEP_ERROR to "不可达"
            }
            ledger(commandId, epoch, started = false, outcome = "never_started")
            reportResult(commandId, type, code, reason, null, clock() - startedAt, success = false, durable503 = ctx.durable503, epoch = epoch)
            return
        }
        // FR-54 端侧干跑门（主界面快捷操作开关）：同引擎同路径仅构建计划，零副作用。
        // 回执结构同真实成功路径（docs/04 §5.1「干跑报告与真实路径同构」），另携
        // metaJson.deviceDryRun=true 审计标记；台账 outcome=device_dry_run。
        val isDryRun = dryRunGate?.invoke() == true
        if (configurationVersion() != configVersion) {
            ledger(commandId, epoch, started = false, outcome = "never_started")
            reportResult(commandId, type, ExecutorErrorCodes.ACTION_REJECTED,
                "安全配置在准入后变化；未执行", null, 0L, success = false,
                durable503 = ctx.durable503, epoch = epoch)
            return
        }
        if (isDryRun) {
            val dry = runner.dryRun(normalized.intent, registry)
            ledger(commandId, epoch, started = false, outcome = "device_dry_run")
            reportResult(
                commandId, type, 0, null, dry.target,
                clock() - startedAt, success = true, deviceDryRun = true, durable503 = ctx.durable503, epoch = epoch,
            )
            onEvent?.invoke(
                "端侧干跑 commandId=$commandId type=$type target=${dry.target} 步骤=${dry.plannedSteps}（零副作用，FR-54）",
            )
            return
        }
        val target = normalized.intent.targetDescription
        if (type == 203 && ordinarySendClaims != null && reliableMode == null) {
            executeOrdinarySend(ctx, normalized.intent as CommandIntent.SendText, startedAt)
            return
        }
        var textResult: cn.worktool.open.feature.executor.commands.TextSendResult? = null
        val textIntent = normalized.intent as? cn.worktool.open.feature.executor.intent.CommandIntent.SendText
        val experimentalSender = textIntent?.let { textAuthority?.bestEffort(it) }
        if (experimentalSender != null) {
            if (configurationVersion() != configVersion) {
                reliableMode!!.journal.unknown(commandId)
                onEvent?.invoke("Experimental text configuration changed after claim: durable UNKNOWN; no action or automatic retry")
                return
            }
            val observation = experimentalSender.execute(textIntent)
            // No new durable schema, no weak LOCAL_SENT, no terminal success/failure envelope.
            reliableMode!!.journal.unknown(commandId)
            bestEffortText?.observed?.invoke(observation)
            onEvent?.invoke("Experimental text ${observation.phase}: ${observation.reason}; durable UNKNOWN; phase not recoverable")
            return
        }
        // Trusted send composition: strict reviewed evidence (v1) wins, then the v2
        // evidence-ledger core (identity-evidence chain + foreign-window sentinel), then
        // the screen-evidence adapter as the last fallback minted from the same durable
        // claim (never more than one).
        val textSender: cn.worktool.open.feature.executor.commands.TextSendEvidence? =
            textIntent?.let { textAuthority?.sender(it) }
                ?: textIntent?.let { textAuthority?.senderV2(it) }
                ?: textIntent?.let { textAuthority?.evidenceSender(it) }
        val executionRegistry = if (textSender != null) ExecutorRegistry.of(
            cn.worktool.open.feature.executor.commands.SendTextExecutor(trustedSend = textSender,
                observed = { textResult = it })) else registry
        var report = executeAttempt(commandId, type, normalized.intent, executionRegistry, textSender == null, durable503 = ctx.durable503, configVersion = configVersion)
        if (textSender != null && textResult?.observation != cn.worktool.open.feature.executor.commands.SendObservation.LOCAL_SENT) {
            // A local failure cannot prove the remote service did not accept an earlier action.
            // Nor may this execution's refusal overwrite a historical uncertain attempt.
            reliableMode!!.journal.unknown(commandId)
            // W1 block 1d: the machine-readable fault class (window drift / foreign window /
            // tree broken / timeout / authority lost / ...) travels with the unresolved result.
            onEvent?.invoke("Trusted text execution unresolved: ${textResult?.observation ?: "UNKNOWN_NO_RESULT"}" +
                (textResult?.fault?.let { "/fault=$it" } ?: "") + "; no automatic resend")
            return
        }
        // 采纳项（docs/16 #12）：失败重试可配（app 装配层整单重跑；0 = 首错即停）。
        // 重试不过暂停门捷径——每次重跑都经 CommandRunner 内置执行前/步间暂停门
        // （暂停优先于重试；PAUSED 时 report.status 已非 FAILED，不进本循环）。
        // L0 is a risk classification, not evidence that repeating a whole command is safe.
        // Only an audited local-read failure, before any publication, may be repeated.
        val maxRetries = if (reliableMode == null && report.riskLevel == cn.worktool.open.feature.executor.risk.RiskLevel.L0) {
            retryCountProvider?.invoke()?.coerceIn(0, MAX_RETRY_CLAMP) ?: 0
        } else {
            0
        }
        var attempt = 0
        while (configurationVersion() == configVersion && report.status == ExecutionStatus.FAILED && attempt < maxRetries &&
            WholeCommandRetryPolicy.permits(normalized.intent, registry, report)) {
            attempt += 1
            onEvent?.invoke("commandId=$commandId 执行失败（code=${report.errorCode}）→ 第 $attempt/$maxRetries 次重试（513 本地采集失败，未发布）")
            report = executeAttempt(commandId, type, normalized.intent, registry, true, durable503 = ctx.durable503, configVersion = configVersion)
        }
        when (report.status) {
            ExecutionStatus.PAUSED -> {
                if(reliableMode != null) {
                    reliableMode.journal.unknown(commandId)
                    onEvent?.invoke("Reliable command paused after claim: UNKNOWN; manual reconciliation required")
                    return
                }
                // FR-52：接管暂停——只入队不执行；不发终态回执（服务端经对账收敛）。
                // U1/U3：入队观察口上抛（SessionRuntime → PauseManager.enqueue，待执行
                // 队列视图/运行时段休眠共用同一数据源）。
                // S4（泄漏 review）：暂停路径无 reportResult 消费点——查询结果槽（按
                // commandId 键）与批量结果槽在此取走清空，防有界 map 无界增长（暂停
                // 积压指令堆积时键只增不减）。指令恢复执行时重新捕获，不影响后续回执。
                takeQueryResults(commandId)
                takeBatchOutcomes?.invoke()
                consumePausedCommand(report,
                    ledger = { started, outcome -> ledger(commandId, epoch, started, outcome) },
                    onDeferred = { onDeferred?.invoke(commandId, type, startedAt) })
                // 2026-11-25 可观测性:暂停原因入事件日志(201 内部中断定位曾因只有 source=null 卡住)。
                onEvent?.invoke("commandId=$commandId 暂停拦截（source=${report.pausedBySource}, reason=${report.errorReason}）→ 不发终态回执（201内部中断不自动入队）")
            }
            ExecutionStatus.SUCCEEDED -> {
                // 601 落盘成功才确认：configAck 仅在真实执行成功（非干跑——干跑
                // 零副作用，isDryRun 分支已提前 return 不达此处）时随终态回执携带。
                val deviceConfigAck = (normalized.intent as? cn.worktool.open.feature.executor.intent.CommandIntent.DeviceRuntimeWindow)
                    ?.let { buildJsonObject { put("domain", it.domain); put("version", it.version) } }
                val rawPending = synchronized(capturedQueryResults) { capturedQueryResults.containsKey(commandId) }
                // 904 can reconcile a terminal server result. A captured raw query is only
                // started until its data-bearing result is admitted locally, not merely read.
                // 新协议 503（车道 B）：本地执行成功 ≠ 闭环——台账停在待确认（outcome=""），
                // 直到服务端对真实回执的持久确认落地（handleQuery503AckMarker 推进）；
                // 904 不得据本地 success 合成 timeCost=0 成功终态。
                val pendingOutcome = rawPending || ctx.durable503
                ledger(commandId, epoch, started = true, outcome = if (pendingOutcome) "" else "success")
                reportResult(commandId, type, 0, null, target, report.finishedAtMillis - report.startedAtMillis, success = true,
                    localTextSent = textResult?.observation == cn.worktool.open.feature.executor.commands.SendObservation.LOCAL_SENT,
                    terminalDetails = if (terminalDetailsEnabled && type == normalized.intent.commandType)
                        report.terminalDetailsFor(normalized.intent) else null,
                    durable503 = ctx.durable503, epoch = epoch,
                    onQueryAdmitted = if (rawPending && !ctx.durable503) { { ledger(commandId, epoch, started = true, outcome = "success") } } else null,
                    // 分页名单查询（502/507）成功回执附停止原因：当前证据模型下
                    // 无法证明真实末页，partial 恒 true；失败/暂停路径不携带（无名单外发）。
                    queryPagination = if (type == 502 || type == 507) report.queryStopDiagnostics?.let { d ->
                        buildJsonObject {
                            put("version", 1)
                            put("partial", true)
                            put("stopReason", d.reason.name)
                            put("observedPages", d.observedPages)
                        }
                    } else null,
                    configAck = deviceConfigAck)
            }
            ExecutionStatus.FAILED -> {
                ledger(commandId, epoch, started = true, outcome = "failure")
                reportResult(
                    commandId, type, report.errorCode, report.errorReason, target,
                    report.finishedAtMillis - report.startedAtMillis, success = false,
                    terminalDetails = if (terminalDetailsEnabled && type == normalized.intent.commandType)
                        report.terminalDetailsFor(normalized.intent) else null,
                    durable503 = ctx.durable503, epoch = epoch,
                )
            }
        }
    }

    private fun executeAttempt(commandId: String, type: Int,
        intent: cn.worktool.open.feature.executor.intent.CommandIntent,
        fallback: ExecutorRegistry, bindQueries: Boolean, durable503: Boolean = false, configVersion: Long,
    ): cn.worktool.open.feature.executor.runtime.ExecutionReport {
        takeQueryResults(commandId)
        // W2-3/W2D：WholeCommandRetryPolicy 只放行「发布前」失败的整单重试，重试时
        // 缓冲必空；此清理是防未来策略演进的护栏（不静默携带前次尝试的推送）。
        synchronized(deferredStructuredPushes) { deferredStructuredPushes.remove(commandId) }
        val generation = reliableResumeGeneration.get()
        val connection = executionConnection.get() ?: session.queryOutputGeneration()
        val attemptValid = { configurationVersion() == configVersion && !loopStopped && reliableResumeGeneration.get() == generation && session.canPublishQueryOutput(connection) }
        if (intent is cn.worktool.open.feature.executor.intent.CommandIntent.GetAllGroupInfo && intent.queryResultVersion == 1) {
            synchronized(capturedQueryResults) { capturedQueryResults[commandId] = CapturedQueryOutput(connection) }
        }
        val scope = QueryOutputScope(type,
            valid = attemptValid,
            query = { t, value -> captureQueryResult(connection, commandId, t, value) },
            publish = { t, value -> publishStructuredReport(connection, commandId, t, value, durable503, type) })
        var report = try {
            val bound = if (bindQueries && type in QUERY_OUTPUT_TYPES) queryRegistryFactory?.invoke(scope, scope) ?: fallback else fallback
            CommandRunner(driver = driver, pauseManager = pauseManager, executionValid = attemptValid).execute(intent, bound)
        } finally {
            scope.close()
        }
        if (report.status == ExecutionStatus.SUCCEEDED) {
            try {
                scope.commit()
            } catch (_: Exception) {
                report = report.copy(status = ExecutionStatus.FAILED,
                    errorCode = ExecutorErrorCodes.STEP_ERROR,
                    errorReason = "Query output publication failed or was not admitted", errorStepId = "query-output")
            }
        }
        if (report.status != ExecutionStatus.SUCCEEDED) { scope.discard(); if (type != 508) takeQueryResults(commandId) }
        // The status is final for this attempt (including output-scope commit failure).
        // Existing onEvent routing may persist/upload logs; keep this message content-free.
        if ((type == 502 || type == 507) && attemptValid()) report.queryStopDiagnostics?.let { diagnostic ->
            try {
                val signal = when (diagnostic.reason) {
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.NOT_REACHED -> "尚未观察到停止信号"
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.EMPTY_REGION -> "空区域"
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.SCROLL_REJECTED -> "滚动未获接受（边界信号）"
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.NO_SCROLL_PROGRESS -> "滚动无进展（页面观察未变化）"
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.REPEATED_PAGE -> "重复页（页面观察与先前页一致）"
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.PAGE_BUDGET_EXHAUSTED -> "读取次数达到上限"
                }
                val outcome = when (report.status) {
                    ExecutionStatus.SUCCEEDED -> "成功"
                    ExecutionStatus.FAILED -> "失败"
                    ExecutionStatus.PAUSED -> "暂停"
                }
                onEvent?.invoke("列表读取观察：$type；读取${diagnostic.observedPages}次；停止信号：$signal" +
                    "（${diagnostic.reason.name}）；本次执行：$outcome；列表完整性未知")
            } catch (_: Throwable) {
                // A diagnostic observer must not change admission, receipt, or retry behavior.
            }
        }
        return report
    }

    private fun ledger(commandId: String, epoch: Long, started: Boolean, outcome: String) {
        if(reliableMode != null) return
        synchronized(replayLedger) {
            replayLedger[commandId] = ReplayEntry(epoch, started, outcome)
            if (replayLedger.size > 1024) { // 有界（跨进程持久化 = dodDeferred，见类注）
                val it = replayLedger.entries.iterator()
                it.next()
                it.remove()
            }
        }
    }

    // ---- 控制载荷 901~904（spec §5.7 冻结）----

    private fun handleControlPayload(frame: V2Frame, bean: WeworkMessageBean) {
        val tree = codec.listElement(listOf(bean))[0] as JsonObject
        val violations = ControlPayloadValidator.validate(tree)
        if (violations.isNotEmpty()) {
            onEvent?.invoke("控制载荷 ${bean.type} 校验失败: $violations（拒收）")
            return
        }
        when (bean.type) {
            MessageTypes.CREDENTIAL_ROTATE -> {
                if (frame.encryptType != 2) {
                    onEvent?.invoke("901 未走加密会话（encryptType=${frame.encryptType}）→ 拒收（spec §5.5.1）")
                    return
                }
                val token = bean.extraString("deviceToken")
                val version = (bean.extras["tokenVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
                val serverPub = bean.extraString("serverX25519PublicKey")
                if (token != null && version != null && serverPub != null) {
                    session.invalidateLogUploadAuthorization()
                    onCredentialRotated?.invoke(token, version, serverPub)
                    onEvent?.invoke("901 凭据轮换 → tokenVersion=$version（回调换发）")
                } else {
                    onEvent?.invoke("901 字段缺失（校验通过但取值失败）→ 拒收")
                }
            }
            MessageTypes.CREDENTIAL_REVOKED -> {
                onEvent?.invoke("902 凭据撤销（meta.tokenVersion=${frame.meta.tokenVersion}）→ 停止会话走强制重配对")
                stop() // revoke execution/transport authority before any asynchronous observer
                onCredentialRevoked?.invoke()
            }
            MessageTypes.RESYNC_REQUEST ->
                // 服务端随 4405 关流；重连机制自动以持久确认点补发（spec §5.4.4）
                onEvent?.invoke("903 重同步请求（服务端将关流重放）")
            MessageTypes.JOURNAL_REPLAY ->
                if (bean.extraString("request") == "journal_replay") {
                    sendJournalReplay()
                } else {
                    onEvent?.invoke("收到端→云 904 补报载荷（设备侧不消费）")
                }
        }
    }

    /** 904 补报：执行台账 → journalReplay 载荷（socketType=2，AtLeastOnce 经队列）。 */
    fun sendJournalReplay() {
        val entries = if(reliableMode != null) reliableMode.journal.commands().map { command ->
            buildJsonObject {
                put("commandId",command.id);put("epoch",command.epoch);put("state",command.state.name)
                put("started",command.state in setOf(CommandState.STARTED,CommandState.UNKNOWN,CommandState.COMPLETED))
                put("outcome",if(command.state==CommandState.COMPLETED) "result_persisted" else "")
                command.resultId?.let { put("resultEventId",it) };put("source","durable_reliable_v1")
            }
        } else synchronized(replayLedger) {
            replayLedger.map { (commandId, e) ->
                buildJsonObject {
                    put("commandId", commandId)
                    put("epoch", e.epoch)
                    put("started", e.started)
                    put("outcome", e.outcome)
                    put("source", "local")
                }
            }
        }
        if (entries.isEmpty()) {
            onEvent?.invoke("904 补报请求：台账为空（无已执行记录）")
            return
        }
        val bean = WeworkMessageBean(
            type = MessageTypes.JOURNAL_REPLAY,
            extras = mapOf("entries" to buildJsonArray { entries.forEach { add(it) } }),
        )
        // 加密会话（activeCrypto 非空）下 904 回报走 encryptType=2（FrameBuilder
        // 复用 SessionCrypto.encryptList）；明文会话 crypto==null 时按现有形态
        // 回落明文帧，行为不变（P1 明文链契约保持）。
        val accepted = session.sendReport(bean, encrypt = true)
        if (!accepted) {
            reliableMode?.hold("replay_backpressure")
            onEvent?.invoke("904 补报未受理")
            return
        }
        onEvent?.invoke("904 补报已入队：${entries.size} 条")
    }

    // ---- RAW_CONFIRM 结果回报（socketType=3，ExecCallbackBean）----

    private fun reportResult(
        commandId: String,
        commandType: Int,
        errorCode: Int,
        errorReason: String?,
        target: String?,
        timeCostMillis: Long,
        success: Boolean,
        deviceDryRun: Boolean = false,
        skippedExpired: Boolean = false,
        localTextSent: Boolean = false,
        durable503: Boolean = false,
        epoch: Long = 0L,
        onQueryAdmitted: (() -> Unit)? = null,
        terminalDetails: JsonObject? = null,
        // 仅在成功回执携带 partial 名单时附加（502/507 分页读取诊断；spec §4.3
        // queryPagination v1：停止读取≠完整名单，partial 恒 true，不新增名单形状变化）。
        queryPagination: JsonObject? = null,
        // M3-4 设备域回报①（WAVE5-T2a，docs/17 §4.4）：601 真实执行成功回执携
        // configAck:{domain,version}（服务端据以推进 persisted；干跑/失败/暂停
        // 不携——未落盘不得伪确认）。
        configAck: JsonObject? = null,
    ) {
        // W-M6：批量结果并入回执（有逐格上报则覆盖单目标归档；空批=首批行为）。
        val batch = takeBatchOutcomes?.invoke().orEmpty()
        // apifox 契约（api-44952776）：successList/failList **成功时不提供**——
        // 原实现成功时塞计划目标描述串=契约违约（会话 11 所有者实测发现）。
        // 失败时 failList=目标/原因；部分成功（批次含败格）双列表按格填。
        val successList = batch.filter { it.succeeded }.map { it.target }
        val failList = batch.filter { !it.succeeded }.map { it.target }.ifEmpty {
            if (!success && target != null) listOf(target) else emptyList()
        }
        // 查询类结果 → rawMsg（JSON；名单数据本体，契约字段）。干跑无结果不入。
        val captured = takeQueryResults(commandId)
        val queryResults = captured?.payloads.orEmpty()
        val rawMsgJson: String? = if (commandType !in setOf(508, 514) && queryResults.isNotEmpty()) {
            buildJsonArray {
                queryResults.forEach { (_, payload) ->
                    add(buildJsonObject {
                        put("type", payload.type)
                        payload.extras.forEach { (k, v) -> put(k, v) }
                    })
                }
            }.toString()
        } else {
            null
        }
        val legacyBean = WeworkMessageBean(
            type = commandType,
            errorCode = errorCode,
            errorReason = errorReason ?: "",
            runTime = RUN_TIME_FORMAT.format(Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault())),
            timeCost = timeCostMillis,
            rawMsg = rawMsgJson,
            successList = successList,
            failList = failList,
            // 会话 21 回归：回执载荷回填**会话 epoch**（端侧拒旧水位；hello_ack 不携
            // epoch——session-hello-ack schema 冻结无该字段，故水位即客户端唯一会话
            // epoch 镜像）。gate.apply 的水位推进在 effect（含本回执）**之后**，故取
            // max(已应用水位, 本指令 epoch)=推进后终值——等价于回执落地时刻的会话
            // epoch。载荷级字段（exec-callback additionalProperties:true，同 spec
            // §5.7.2 dispatch 载荷注入的线缆对偶面；0 = 无已应用 epoch，与 904
            // entries epoch(≥0) 同语义）。服务端审计/对账证据面，不改变结果处理。
            extras = mapOf("epoch" to JsonPrimitive(maxOf(if(reliableMode == null) journal.appliedEpoch() else 0L, epoch))),
            metaJson = buildJsonObject {
                put("dispatchId", commandId)
                if (commandType == 508 && captured != null) put("query508", buildJsonObject {
                    put("version", 1)
                    put("emittedItemCount", queryResults.size)
                    put("coverage", "unverified")
                })
                queryPagination?.let { put("queryPagination", it) }
                if (localTextSent) {
                    put("executionEvidence", "LOCAL_SENT")
                    put("recipientDelivery", "UNKNOWN")
                }
                if (deviceDryRun) put("deviceDryRun", true) // FR-54 端侧干跑审计标记
                if (skippedExpired) put("skipped", "expired") // U4 过期跳过审计标记
                configAck?.let { put("configAck", it) } // 601 配置确认（仅真实成功路径传入）
            }.toString(),
        )
        val logProjectedBean = LogSnippetReceipt.attach(legacyBean, queryResults.map { it.second })
        val bean = if (terminalDetailsEnabled) try {
            cn.worktool.open.core.protocol.TerminalDetailsProjection.attach(logProjectedBean, terminalDetails)
        } catch (_: Throwable) { logProjectedBean } else logProjectedBean
        // 新协议 503（车道 B）：真实回执走专用持久确认通道——确认身份（eventId/
        // payloadDigest，取实际签名帧）先落盘后上网；**上网接纳 ≠ 服务端持久接纳**，
        // 完成只能由匹配的服务端确认帧推进。真实 timeCost 原样保留在回执帧内。
        val admitted = if (captured != null) session.sendQueryExecResult(captured.connection, commandId, bean)
        else if (durable503) {
            try {
                synchronized(pendingUiOutcomes) {
                    pendingUiOutcomes[commandId] = ConfirmedUiOutcome(errorCode, success, deviceDryRun, localTextSent, reliableResumeGeneration.get())
                    while (pendingUiOutcomes.size > 1024) pendingUiOutcomes.remove(pendingUiOutcomes.keys.first())
                }
                val outcome = session.sendDurableQuery503Result(executionConnection.get() ?: session.queryOutputGeneration(), commandId, bean) { eventId, digest ->
                    val recorded = journal.recordQuery503Receipt(
                        cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry(
                            commandId = commandId,
                            phase = cn.worktool.open.core.protocol.delivery.Query503Phase.RESULT,
                            eventId = eventId,
                            payloadDigest = digest,
                            deviceId = credentials.deviceId,
                            endpoint = baseUrl,
                            createdAt = clock(),
                            expiresAt = clock() + QUERY503_RECORD_TTL_MILLIS,
                        ),
                    )
                    check(recorded) { "503 result receipt identity conflict" }
                }
                if (outcome == null) {
                    onEvent?.invoke("503 result 持久确认通道不可用（装配/会话不满足）→ 结果保持 UNKNOWN，不谎报")
                    false
                } else {
                    if (outcome.wireAccepted) journal.markQuery503Sent(outcome.eventId, clock())
                    onEvent?.invoke(
                        "503 result 已落盘待服务端持久确认（本地接纳≠服务端接纳）event=${outcome.eventId.take(8)}… timeCost=${timeCostMillis}ms",
                    )
                    true
                }
            } catch (e: Exception) {
                onEvent?.invoke("503 result 持久确认记录失败（${e.javaClass.simpleName}: ${e.message}）→ 保持 UNKNOWN")
                false
            }
        }
        else session.sendExecResult(commandId, bean)
        if (captured != null && !admitted) {
            reliableMode?.hold("query_result_not_admitted")
            onEvent?.invoke("Query result not admitted to local queue")
            return
        }
        if (durable503) {
            if (!admitted) synchronized(pendingUiOutcomes) { pendingUiOutcomes.remove(commandId) }
            onEvent?.invoke("503 result awaits durable confirmation; local acceptance is not execution confirmation")
            return
        }
        if(reliableMode != null && !admitted) {
            reliableMode.hold("terminal_result_not_persisted")
            onEvent?.invoke("Reliable result not admitted; command retained unresolved")
            return
        }
        // W2-3/W2D（execution_unknown 时序缺陷）：终态回执已被本地队列接纳 → 同代次
        // 冲刷该指令延迟的结构化推送。两者入同一 FIFO 队列，上网序=终态先于推送；
        // 推送拒发（断连/背压）只丢数据轨道并留痕，状态机不受污染（推送到达≠终态，
        // gateway 事件旁路本就「非交付确认」）；接纳后的投递失败由 AtLeastOnce
        // 重连重放收敛（同 eventId 幂等重建，不重发新任务）。
        flushDeferredStructuredPushes(commandId)
        // Record actual local admission before an optional observer can throw.
        if (captured != null && admitted) onQueryAdmitted?.invoke()
        onExecResult?.invoke(commandId, commandType, errorCode, success)
        onLocalExecResult?.invoke(commandId, commandType, errorCode, success, deviceDryRun, localTextSent)
        onEvent?.invoke("RAW_CONFIRM commandId=$commandId type=$commandType errorCode=$errorCode")
    }

    /**
     * 查询类指令结构化结果捕获（按 commandId；apifox 契约 2026-11-04 修正）：
     * 501/502 等查询指令的名单数据须进 RAW_CONFIRM 的 **rawMsg**（JSON）——
     * 原实现只进日志，回执 successList 塞步骤描述串=契约违约（所有者实测发现）。
     * 契约口径（api-44952776）：successList/failList **成功时不提供**。
     */
    private data class CapturedQueryOutput(val connection: Long,
        val payloads: MutableList<Pair<Int, WeworkMessageBean>> = mutableListOf())
    private val capturedQueryResults = LinkedHashMap<String, CapturedQueryOutput>()

    /**
     * W2-3/W2D（execution_unknown 时序缺陷，session21 FINDING-query-exec-result-
     * after-rebuild）：延迟到终态回执接纳之后发送的即时推送族结构化推送暂存
     * （commandId → (查询连接代次, 载荷列表，保序)；同 capturedQueryResults 有界
     * 清理纪律）。根因：原时序「执行中 socket2 推送先行、执行后 socket3 终态回执
     * 后发」——两者之间断连（或尾帧 TCP 丢失且 sink.send 已返 true=DONE 不再重发）
     * 时，服务端「推送已达而终态帧缺席」→ ACK 死线到期迁 execution_unknown；
     * E12/904 收敛只在新一次重连后才触发。修复：终态先于/先含于推送上网。
     */
    private val deferredStructuredPushes = LinkedHashMap<String, MutableList<Pair<Long, WeworkMessageBean>>>()

    /**
     * 查询结果出口（装配层 querySink 转调；挂在当前执行指令下）。载荷字段对齐
     * 原 APK：名单 → nameList（WeworkMessageBean 序列化形态）。
     */
    @Suppress("UNUSED_PARAMETER")
    fun collectQueryResult(type: Int, result: cn.worktool.open.feature.executor.query.QueryResult): Boolean = false

    private fun captureQueryResult(connection: Long, cid: String, type: Int, result: cn.worktool.open.feature.executor.query.QueryResult) {
        fun nameListBean(t: Int, names: List<String>) = WeworkMessageBean(
            type = t,
            extras = buildJsonObject {
                put("nameList", buildJsonArray { names.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            },
        )
        val payload = when (result) {
            is cn.worktool.open.feature.executor.query.QueryResult.GroupList ->
                nameListBean(type, result.groups)
            is cn.worktool.open.feature.executor.query.QueryResult.FriendList ->
                nameListBean(type, result.friends)
            is cn.worktool.open.feature.executor.query.QueryResult.LocalFile ->
                WeworkMessageBean(
                    type = type,
                    extras = buildJsonObject {
                        put("fileName", result.fileName)
                        put("path", result.path)
                        put("sizeBytes", kotlinx.serialization.json.JsonPrimitive(result.sizeBytes))
                    },
                )
        }
        synchronized(capturedQueryResults) {
            capturedQueryResults.getOrPut(cid) { CapturedQueryOutput(connection) }.payloads.add(type to payload)
        }
    }

    /** 取走并清空该指令的查询结果（reportResult 组装 rawMsg 用）。 */
    private fun takeQueryResults(commandId: String): CapturedQueryOutput? {
        synchronized(capturedQueryResults) {
            return capturedQueryResults.remove(commandId)
        }
    }

    /** Unbound callers cannot establish provenance. Use the attempt-owned sink. */
    @Suppress("UNUSED_PARAMETER")
    fun sendStructuredReport(commandType: Int, payload: JsonObject): Boolean = false

    private fun publishStructuredReport(connection: Long, commandId: String, commandType: Int, payload: JsonObject, durable503: Boolean, requestType: Int) {
        if (commandType == 514) {
            LogSnippetReceipt.attach(WeworkMessageBean(type=514, errorCode=0, metaJson="{}"),
                listOf(WeworkMessageBean(type=514, extras=payload))) // validate before scope commit can claim success
            synchronized(capturedQueryResults) {
                val captured = capturedQueryResults.getOrPut(commandId) { CapturedQueryOutput(connection) }
                check(captured.connection == connection && captured.payloads.isEmpty())
                captured.payloads.add(commandType to WeworkMessageBean(type = commandType, extras = payload))
            }
            return // 514 belongs only to this attempt's final socket3 receipt, never socket2.
        }
        // 新协议 503（车道 B）：正文走专用持久确认通道——确认身份（实际签名帧的
        // eventId/payloadDigest）先落盘后上网；ws.send(true) 只算本地出向接纳，
        // 完成只能由服务端匹配确认帧推进（断连/重启/确认丢失 = 未确认，非成功）。
        if (durable503 && commandType == MessageTypes.GET_MY_INFO) {
            val outcome = try {
                session.sendDurableQuery503Body(connection, commandId, WeworkMessageBean(type = commandType, extras = payload)) { eventId, digest ->
                    val recorded = journal.recordQuery503Receipt(
                        cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry(
                            commandId = commandId,
                            phase = cn.worktool.open.core.protocol.delivery.Query503Phase.BODY,
                            eventId = eventId,
                            payloadDigest = digest,
                            deviceId = credentials.deviceId,
                            endpoint = baseUrl,
                            createdAt = clock(),
                            expiresAt = clock() + QUERY503_RECORD_TTL_MILLIS,
                        ),
                    )
                    check(recorded) { "503 body receipt identity conflict" }
                }
            } catch (e: Exception) {
                onEvent?.invoke("503 body 持久确认记录失败（${e.javaClass.simpleName}: ${e.message}）→ 发布失败")
                null
            }
            if (outcome == null) error("Durable query body not admitted to confirmable delivery")
            if (outcome.wireAccepted) journal.markQuery503Sent(outcome.eventId, clock())
            onEvent?.invoke(
                "503 正文已持久待服务端确认（本地接纳≠服务端接纳）event=${outcome.eventId.take(8)}… digest=${outcome.payloadDigest.take(12)}…",
            )
            return
        }
        // W2D（查询推送终态顺序一致性；W2-3 513 修复向同竞态面的全量对齐）：所有
        // 「执行期即时推送」结构化族（214/239→504/306/504/505/508→501/511/512/
        // 513/515——与 513 同为「执行中 socket2 推送先行、执行后 socket3 终态后发」，
        // 两帧间隔可达整段 UI 执行时长）延迟到终态回执接纳之后发送
        // （admitDeferredStructuredPush → reportResult 冲刷），上网序恒「终态先于
        // 推送」——连接在两帧之间断开不再产生「推送已达而终态帧缺席」→ 服务端
        // ACK 死线迁 execution_unknown 锁死（session21 FINDING 同根因）。
        // 维持原时序的两族（如实登记，见 W2D 交付矩阵）：
        // - 506/507（commit 缓冲族）：推送经 scope.commit() 在执行成功后、终态回执
        //   组装前于同线程**相邻**入同一 journal FIFO（间隔无 I/O），断连时两帧
        //   要么同批未达要么重放同序相邻到达——不存在 513 形态的长窗口；
        // - 503 走上方双相位持久确认通道（BODY/RESULT 各自持久确认身份 + 重连只读
        //   探针对账，断连=未确认而非锁死）。
        if (commandType != MessageTypes.GET_CORP_LIST && commandType != MessageTypes.GET_ALL_FRIEND_INFO) {
            admitDeferredStructuredPush(connection, commandId, commandType, payload)
            // 508 v1：emittedItemCount 计数按「已接纳发射」仍采集于发布时点（载荷
            // 不进 rawMsg——508 名单走 socket2 推送轨道，此处仅计数/关联语义不变）。
            if (requestType == 508) synchronized(capturedQueryResults) {
                val captured = capturedQueryResults.getOrPut(commandId) { CapturedQueryOutput(connection) }
                check(captured.connection == connection)
                captured.payloads.add(commandType to WeworkMessageBean(type = commandType, extras = payload))
            }
            return
        }
        val accepted = session.sendQueryReport(connection, commandId, WeworkMessageBean(type = commandType, extras = payload))
        if (!accepted) {
            reliableMode?.hold("structured_report_backpressure")
            error("Structured report not admitted to local queue")
        }
    }

    /**
     * W2-3/W2D：即时推送族结构化推送延迟发送——执行期只做准入校验（同代次查询
     * 连接可发布，失败形态/语义与原立即发送一致：hold + error → 尝试 FAILED），
     * 载荷暂存，由 reportResult 在终态回执被本地队列接纳后冲刷
     * （flushDeferredStructuredPushes）。覆盖 214/239→504/306/504/505/508→501/
     * 511/512/513/515；514（只随终态回执）、503（双相位持久确认通道）与
     * 506/507（commit 缓冲族，同线程相邻入 FIFO）不走此路径。
     */
    private fun admitDeferredStructuredPush(connection: Long, commandId: String, commandType: Int, payload: JsonObject) {
        if (!session.canPublishQueryOutput(connection)) {
            reliableMode?.hold("structured_report_backpressure")
            error("Structured report not admitted to local queue")
        }
        synchronized(deferredStructuredPushes) {
            deferredStructuredPushes.getOrPut(commandId) { mutableListOf() }
                .add(connection to WeworkMessageBean(type = commandType, extras = payload))
            if (deferredStructuredPushes.size > 1024) { // 有界（同 replayLedger 纪律）
                val it = deferredStructuredPushes.entries.iterator()
                it.next(); it.remove()
            }
        }
    }

    /** W2-3/W2D：终态回执接纳后的延迟推送冲刷（reportResult 尾段调用；见注记）。 */
    private fun flushDeferredStructuredPushes(commandId: String) {
        val pending = synchronized(deferredStructuredPushes) { deferredStructuredPushes.remove(commandId) } ?: return
        for ((connection, bean) in pending) {
            val accepted = session.sendQueryReport(connection, commandId, bean)
            if (!accepted) {
                onEvent?.invoke(
                    "结构化推送在终态回执后拒发（查询连接已失效/背压）→ 数据轨道丢弃留痕；命令状态不受影响 commandId=$commandId type=${bean.type}",
                )
            }
        }
    }

    /**
     * 批量上报帧直发（W-M6 MessageReportSink 出口，FR-01 端→云 101/102）：
     * 全部成功才 true（任一失败=不可投递语义，调用方重试整批幂等）。
     */
    fun sendReportBeans(beans: List<WeworkMessageBean>): Boolean =
        if(reliableMode != null) session.sendReport(*beans.toTypedArray()) else beans.fold(true) { acc, bean -> session.sendReport(bean) && acc }

    private fun invalidateCaptureConsentOnRejectedFrame() {
        session.captureScopeGeneration()?.let { onCaptureScopeResponse?.invoke(it,null) }
    }
    internal fun captureScopeGeneration():Long? = if(loopStopped)null else session.captureScopeGeneration()
    internal fun requestCaptureScope(generation:Long,nonce:String,authorized:()->Boolean={true})=
        !loopStopped && session.sendCaptureScopeProbe(generation,nonce,authorized)
    /**
     * capture observation 上报（C1 capture_receipt_v1 写序，合同 §1）：
     * **先落盘 PENDING（含冻结公式摘要）后 ws.send**；发送返回 true 再标记 SENT
     * （wire_accepted=1）。记录只含身份与摘要——绝不记录 bean/title/messageList/密文。
     * beforeWire 落盘失败 → 不上网（fail-closed，admit 返回 false = 现行
     * 「本地发送通道拒绝；不缓存、不补投」语义，未捕获/未授权路径零行为变化）。
     */
    internal fun admitLeasedObservation(generation:Long,bean:WeworkMessageBean,authorized:()->Boolean):Boolean {
        if(loopStopped||bean.type!=101)return false
        var recordedEventId:String?=null
        val accepted=session.sendCapturedObservation(generation,bean,authorized) { eventId,captureDigest ->
            recordCaptureReceipt(bean,eventId,captureDigest)
            recordedEventId=eventId
        }
        val persisted = recordedEventId
        if(accepted&&persisted!=null)runCatching { journal.markCaptureSent(persisted,clock()) }
            .onFailure { onEvent?.invoke("capture 本地发送状态未持久化；保留未知，仅允许只读对账") }
        return accepted
    }

    /** PENDING 落盘（capture 头字段只取身份：profileId/scopeKind；服务端 grant id 端侧不可知恒空）。 */
    private fun recordCaptureReceipt(bean:WeworkMessageBean,eventId:String,captureDigest:String) {
        val captureHeader=bean.extras["capture"] as? JsonObject
        val profileId=(captureHeader?.get("profileId") as? JsonPrimitive)?.content ?: ""
        val scopeKind=(captureHeader?.get("scopeKind") as? JsonPrimitive)?.content ?: ""
        val recorded=journal.recordCaptureReceipt(
            cn.worktool.open.core.protocol.delivery.CaptureReceiptEntry(
                eventId=eventId,
                target=credentials.deviceId,
                payloadDigest=captureDigest,
                profileId=profileId,
                grantId="", // 服务端 AdmitCapture 内部生成 grant id，端侧发送时不可知（合同 §1 列占位）
                scopeKind=scopeKind,
                endpoint=baseUrl,
                expiresAt=clock()+CAPTURE_RECEIPT_TTL_MILLIS,
            ),
        )
        check(recorded) { "capture receipt identity conflict" } // 冲突 = 不得发送（fail-closed）
    }

    internal fun observationGeneration(): Long? {
        val generation = session.queryOutputGeneration()
        return generation.takeIf { !loopStopped && session.canPublishQueryOutput(it) }
    }
    /** 当前重连序号（采纳项「重连中(第N次)」文案；状态卡观测面透出）。 */
    fun reconnectAttempts(): Int = session.reconnectAttempts()

    private companion object {
        // Across SessionRuntime/Lab loop replacement; never acquired by transport callbacks.
        val PROCESS_EXECUTION_LOCK = Any()
        val RUN_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /** 重试次数钳制上限（防误配大值长占执行线程）。 */
        const val MAX_RETRY_CLAMP = 5
        val QUERY_OUTPUT_TYPES = setOf(214, 239, 306, 501, 502, 503, 504, 505, 506, 507, 508, 509, 511, 512, 513, 514, 515)

        /**
         * U4 SKIPPED(过期) 回执码（端侧扩展语义，10xxx 格式/权限族；与
         * ExecutorErrorCodes 既有 101001~101006 并列、不冲突——常量在本类声明，
         * feature:executor 零改动）。
         */
        const val EXEC_ERROR_SKIPPED_EXPIRED = 101007

        /** 车道 A：排队任务执行前连接代次/会话就绪复核不过 → 明确拒绝（不触 UI）。 */
        const val EXEC_ERROR_EXECUTION_SUPERSEDED = 101008

        /** 车道 A：串行执行队列满 → 明确拒绝（不积压、不静默）。 */
        const val EXEC_ERROR_EXECUTION_QUEUE_FULL = 101009

        /** 车道 B：dispatch queryReceiptVersion 不支持 → 明确失败（不退回旧假成功路径）。 */
        const val EXEC_ERROR_QUERY_RECEIPT_UNSUPPORTED = 101010

        /** 503 持久确认协议版本（与服务端 query503_receipt_v1 契约对齐；仅明确版本走新链路）。 */
        const val QUERY503_RECEIPT_VERSION = 1

        /**
         * 503 本地确认探测预算为24h；不是服务端D2保留期。超期保持UNKNOWN，
         * 不再探测，不修改服务端原A/B策略。
         */
        const val QUERY503_RECORD_TTL_MILLIS = 24L * 3_600_000L

        /** 单条 503 记录 probe 次数上限（每 hello_ack 一轮；超限保持 UNKNOWN 不再探测）。 */
        const val QUERY503_PROBE_MAX_ATTEMPTS = 16

        // ---- capture_receipt_v1（C1 合同 §1/§2/§3；上限/间隔常量单一来源 = CaptureReceiptV1）----

        /** capture 记录有效期 = 合同冻结 TTL（24h；超期 EXPIRED 不再探针）。 */
        const val CAPTURE_RECEIPT_TTL_MILLIS = CaptureReceiptV1.RECORD_TTL_MILLIS

        /** §2 marker 身份字段名（bean extras 键）。 */
        const val CAPTURE_RECEIPT_MARKER_FIELD = CaptureReceiptV1.MARKER_FIELD
    }
}
