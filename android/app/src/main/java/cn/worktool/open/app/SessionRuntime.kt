/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.accessibility.android.AndroidUiNode
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.core.protocol.android.SqliteJournalStore
import cn.worktool.open.core.protocol.transport.OkHttpWsTransport
import cn.worktool.open.core.task.PauseManager
import cn.worktool.open.core.task.RuntimeWindowConfig
import cn.worktool.open.feature.executor.query.FileInfo
import cn.worktool.open.feature.executor.query.LocalFilePort
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.query.QueryResultSink
import cn.worktool.open.feature.executor.runtime.PauseManager as ExecPauseGate
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 产品会话运行时（产品冲刺 A 车道）：主界面背后的设备执行回路装配 + 观测面。
 *
 * 装配（镜像 labDebug LabPairingActivity 的 W-M4 装配，产品源集化）：
 * ```
 * V2Session（core:protocol，凭据逐帧 HMAC）
 *   → DeviceSessionLoop（journal=SQLite E09 门禁 + ExecutorRegistry 首批全量
 *     + AccessibilityUiDriver 真机无障碍通道）
 *   → 暂停门 = task-engine PauseManager（FR-52 状态机所有者）经 [TaskEnginePauseGate] 适配
 * ```
 *
 * 观测面（主界面数据源）：
 * - [statusTracker]：连接/心跳时间戳（经 [StatusTrackingTransportFactory] 包装 WS 传输）；
 * - [events]：回路事件环形缓冲（状态 tab 日志）；日志开关开 = 追加落盘 filesDir/logs/；
 * - [snapshotOutcomeByType]：指令列表「上次执行状态」（DeviceSessionLoop.onLocalExecResult）。
 *
 * 会话生命周期（BP-5/SP-2 改造，2026-11-03）：
 * - 单例经 [SessionRuntimeHolder] 装配，生命周期归 [SessionForegroundService]
 *   （foregroundServiceType=dataSync + 常驻通知「机器人运行中」）——start 时经
 *   [foreground] 钩子拉起前台服务、stop 时停，Activity onDestroy **不再**停止会话
 *   （熄屏/后台不被杀 = 持续在线；进程被系统回收期间指令由服务端 queued 暂存 +
 *   重连 flushQueued 补投（docs/05 FR-46 取证链）兜底，不丢）。
 * - 已知边界（如实登记，dodDeferred）：FR-50 悬浮窗控制为后续任务卡；配对时
 *   X25519 临时私钥不持久化（spec §5.1.3 语义：每次配对新生成）→ 重启后的会话为
 *   encryptType 0（TLS + 逐帧 HMAC；spec 允许形态），加密会话 encryptType 2 仅配对
 *   当次有效。持久化加密会话 = 后续任务卡。
 */
class SessionRuntime(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val securityGatesStore: AppSettingsPersistence? = null,
    private val ordinaryTrustedSendProvision: () -> TrustedSendV2Configuration? = { null },
) {

    /** FR-52 暂停状态机（task-engine 所有者；主界面暂停/恢复按钮直接绑定）。 */
    private val homeNavigationGeneration = java.util.concurrent.atomic.AtomicLong()
    val pauseManager = PauseManager(clock)

    /** 状态卡数据源（主界面 1s 轮询 snapshot）。 */
    val statusTracker = SessionStatusTracker()

    /**
     * U1 运行时段调度器（docs/16）：每分钟 tick——出窗 → PauseManager.pause
     * （休眠中，指令只入队不执行）；入窗 → 预授权自动恢复（仅 runtime-window 来源
     * 的暂停）。配置经 [configProvider] 每 tick 实时读取 AppSettings（改设置下一
     * 分钟生效，无需重启会话）。随 start/stop 启停。
     */
    val windowScheduler = RuntimeWindowScheduler(
        configProvider = {
            val s = settingsSnapshot()
            RuntimeWindowConfig(
                enabled = s.runtimeWindowEnabled,
                startMinuteOfDay = s.runtimeWindowStartMinute,
                endMinuteOfDay = s.runtimeWindowEndMinute,
            )
        },
        pauseManager = pauseManager,
        onSleepNotice = { inWindow ->
            appendEvent(if (inWindow) "进入运行时段，机器人已唤醒" else "机器人休眠中，您可在设置页修改工作时段")
        },
        onEvent = { line -> appendEvent(line) },
    )

    /** 会话事件 UI 观察口（主线程回调不保证——UI 侧自行 runOnUiThread）。 */
    var onEventLine: ((String) -> Unit)? = null

    /** 902 凭据撤销（外部走强制重配对 → 引导流）。 */
    var onCredentialRevoked: ((CredentialRevocationNotice) -> Unit)? = null

    /**
     * 前台服务拉起/停止钩子（BP-5/SP-2；由 [SessionRuntimeHolder] 装配 Android 实现
     * [AndroidSessionForegroundController]）。接口隔离：SessionRuntime 本体不触碰
     * Service API（可装配出无前台服务的形态），缺省 null = 不拉前台服务。
     */
    interface Foreground {
        /** 会话启动成功后拉起前台服务（常驻通知）。 */
        fun startRequested()

        /** 会话停止后停掉前台服务（撤常驻通知）。 */
        fun stopRequested()
    }

    @Volatile
    var foreground: Foreground? = null

    private val appContext = context.applicationContext
    private val lock = Any()
    private var loop: DeviceSessionLoop? = null

    /**
     * 受控可靠面句柄（Wave11 §3.3）：随会话生命周期开关——start 装配、stop/替换/
     * credential rotation 失效（close 仅释放 journal 文件锁 + mode 断连，不删文件，
     * 历史保留）。重复 start：先 close 旧 handle 再 open 新的。
     */
    private var reliablePlane: cn.worktool.open.core.protocol.android.ControlledReliablePlane.ReliablePlaneHandle? = null
    private val eventBuffer = ArrayDeque<String>()
    private val lastOutcome = LinkedHashMap<Int, CommandCatalog.Row.Outcome>()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** FR-49 日期分区日志目录（LogStoreWriter：worktool_(yyyy_MM_dd).log + 30 天窗口）。 */
    private val logsDir: File get() = File(appContext.filesDir, "logs")
    private val logFile: File get() = LogStoreWriter.fileFor(logsDir, Date(clock()))

    private val ordinarySendClaimStore by lazy {
        cn.worktool.open.core.protocol.android.SqliteOrdinarySendClaimStore(appContext)
    }
    private val configStore by lazy { securityGatesStore ?: SharedPreferencesAppSettingsPersistence(appContext) }
    private val securityConfiguration = SecurityConfigurationGate({ configStore.load() }, SecurityConfigurationWrites::revision)
    val logEnabled: Boolean get() = securityConfiguration.snapshot()?.logEnabled ?: false
    val dryRunEnabled: Boolean get() = securityConfiguration.snapshot()?.dryRunEnabled ?: true
    val expiredTtlMillis: Long? get() = securityConfiguration.snapshot()?.let {
        if (it.skipExpiredEnabled) it.expiredTtlHours * 3_600_000L else null
    }
    val retryCount: Int get() = securityConfiguration.snapshot()?.retryCount ?: 0
    internal fun reloadSecurityConfiguration(): Boolean = securityConfiguration.refresh()
    fun securityConfigurationDiagnostic(): String? = SecurityConfigurationWrites.diagnostic()
        ?: if (securityConfiguration.snapshot() == null) "安全配置未可靠加载，业务执行关闭；请点击启动重试" else null

    /** 当前会话心跳间隔（start 时取自凭据 heartbeatIntervalSeconds；主界面在线判定口径）。 */
    @Volatile
    var heartbeatIntervalMillis: Long = 15_000

    /** 会话是否在跑（主界面状态卡 not_started 判定）。 */
    private var messageCollection: MessageCollectionSubscription? = null
    @Volatile private var captureConsent: RuntimeCaptureConsent? = null
    private val captureDenialLock = Any()
    private var lastCaptureDenialKey: String? = null
    private var lastCaptureDenialAt = 0L
    private fun currentCaptureConsent() = captureConsent
    internal fun captureRows()=currentCaptureConsent()?.rows().orEmpty()
    internal fun captureStatus()=currentCaptureConsent()?.diagnostic() ?: "尚无运行会话；采集关闭"
    internal fun refreshCaptureScopes() { currentCaptureConsent()?.begin() }
    internal fun decideCaptureScope(row: CaptureConsentRow, allow: Boolean, result: (Boolean) -> Unit = {}) =
        dispatchCaptureConsentDecision(::currentCaptureConsent, row, allow, result)
    internal fun captureDecisionApplied(row: CaptureConsentRow, allow: Boolean): Boolean {
        val controller = currentCaptureConsent() ?: return false
        return controller.decisionApplied(row.decision, allow) { currentCaptureConsent() === controller }
    }
    internal fun revokeCaptureConsent() { currentCaptureConsent()?.revoke() }

    private val messageCollectionWorker = java.util.concurrent.ThreadPoolExecutor(1,1,30L,
        java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.SynchronousQueue<Runnable>(),
        { runnable -> Thread(runnable,"worktool-calibrated-message").apply { isDaemon=true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    fun trustedSendDiagnostic() = "可信发送关闭：缺少企微账号与目标会话的独立核验证据"

    fun messageCollectionDiagnostic(): String = synchronized(lock) {
        messageCollection?.diagnostic() ?: "未就绪：持续消息采集未启动"
    }

    /** WP-3（2026-11-17）：状态卡可靠面行——只读快照，不推断在线/业务状态。 */
    fun reliablePlaneDiagnostic(): String {
        val l = synchronized(lock) { loop }
        return reliableStatusLine(
            running = l != null,
            assembled = ReliablePlaneAssembly.assembled(appContext),
            hasLane = l?.hasReliableLane ?: false,
            holdReason = l?.reliableHoldReason(),
        )
    }

    fun isRunning(): Boolean = synchronized(lock) { loop != null }

    /**
     * Startup identity is per-attempt; preparation never shares the active signing lock.
     */
    private var activeSigningIdentity: SessionSigningIdentity? = null
    private val startGate = SessionStartGate()
    // A blocked Keystore operation must not accumulate an unbounded queue of retired UI requests.
    private val startupWorker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "wt-session-start").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    fun cancelPendingStart(owner: Any) = startGate.cancelPending(owner)

    fun isStartingOrRunning(): Boolean = startGate.pending() || isRunning()

    /** Accepted for preparation, not a claim of connection/hello_ack success. */
    fun start(credentials: DeviceCredentials, baseUrl: String, owner: Any? = null, replacePendingAfterPairing: Boolean = false, pairedCrypto: PairedSessionCrypto? = null): Boolean {
        require(pairedCrypto == null || replacePendingAfterPairing) { "Pairing crypto requires committed pairing start" }
        repeat(if (replacePendingAfterPairing) 2 else 1) {
            if (isRunning()) {
                if (owner != null) return false // automatic UI restore never replaces an active loop
                stop()
            }
            val ticket = startGate.request(restore = owner != null, owner = owner,
                replacePending = replacePendingAfterPairing, available = { !isRunning() })
            if (ticket != null) {
                enqueueStart(ticket, pairedCrypto = pairedCrypto) { credentials to baseUrl }
                return true
            }
            if (!replacePendingAfterPairing || !isRunning()) return false
        }
        return false
    }

    enum class StartupFailure { CREDENTIALS_UNAVAILABLE, PREPARATION_FAILED, FOREGROUND_FAILED }
    @Volatile var startupFailure: StartupFailure? = null
        private set
    fun isStarting(): Boolean = startGate.pending()

    /** A deliberate local click can resume a stopped session, never a revoked identity. */
    fun startStoredSessionByUser(owner: Any): Boolean {
        if (isRunning()) {
            if (securityConfiguration.version() != null) return false
            return try {
                startupWorker.execute { reloadSecurityConfiguration() }
                true
            } catch (_: java.util.concurrent.RejectedExecutionException) { false }
        }

        val ticket = startGate.request(owner = owner, available = { !isRunning() }) ?: return false
        enqueueStart(ticket) {
            val address = AppSettings(appContext).serverAddress
            val credentials = cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext).loadForRestore()
            if (credentials == null || address == null) null else credentials to address
        }
        return true
    }

    /** Boot/service recovery shares the same cancellation generation as explicit stop. */
    fun restoreStoredSession(onNotStarted: () -> Unit = {}): Boolean {
        if (isRunning()) return true
        if (startGate.observePendingCompletion(onNotStarted)) return true
        val ticket = startGate.request(restore = true, available = { !isRunning() })
            ?: return isRunning() || startGate.observePendingCompletion(onNotStarted)
        startGate.observePendingCompletion(onNotStarted)
        enqueueStart(ticket) {
            val address = AppSettings(appContext).serverAddress
            val credentials = cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext).loadForRestore()
            if (credentials == null || address == null || address != AppSettings(appContext).serverAddress) null
            else credentials to address
        }
        return true // Preparation accepted, not hello_ack or foreground confirmation.
    }

    internal fun stopForegroundIfIdle(stop: () -> Unit) = startGate.ifIdle({ !isRunning() }, stop)

    internal fun foregroundFailed() {
        stop()
        startupFailure = StartupFailure.FOREGROUND_FAILED
        appendEvent("前台服务不可用，会话已停止；请返回应用检查系统限制后明确重试")
    }

    private fun finishReliableRenewal(
        ticket: Long,
        endpoint: String,
        credentials: DeviceCredentials,
        crypto: cn.worktool.open.core.protocol.session.SessionCrypto?,
        bindingCommitted: Boolean,
    ) {
        try {
            startGate.enqueueRenewal(ticket, { task -> startupWorker.execute { task() } }) {
                startGate.finishRenewal(ticket, bindingCommitted && crypto != null,
                    retireCurrent = { stopInternal(expected = it) },
                    available = { !isRunning() },
                    held = { appendEvent("可靠会话已停止：换发绑定或密钥不可确认") },
                ) { replacement ->
                    val sessionCrypto = PairedSessionCrypto.renewed(credentials, endpoint, requireNotNull(crypto))
                    enqueueStart(replacement, pairedCrypto = sessionCrypto, requireReliable = true) { credentials to endpoint }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            startGate.observe(ticket) { appendEvent("可靠会话传输已停止：无法预约换发后启动") }
        }
    }

    private fun enqueueStart(
        ticket: Long,
        onNotStarted: () -> Unit = {},
        pairedCrypto: PairedSessionCrypto? = null,
        requireReliable: Boolean = false,
        load: () -> Pair<DeviceCredentials, String>?,
    ) {
        startGate.observe(ticket) { startupFailure = null }
        try { startupWorker.execute {
            try {
                if (!startGate.current(ticket)) return@execute
                check(reloadSecurityConfiguration()) { "Security settings unavailable" }
                val loaded = load()
                if (loaded == null) {
                    startGate.observe(ticket) { startupFailure = StartupFailure.CREDENTIALS_UNAVAILABLE }
                    return@execute
                }
                val (stored, identityRevision) = CredentialCommitAuthority.snapshot(
                    cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext))
                check(identityRevision == CredentialCommitAuthority.revision() &&
                    sameCredentialIdentity(stored, loaded.first) &&
                    AppSettings(appContext).serverAddress == loaded.second) { "Stored startup identity changed" }
                if (!startGate.current(ticket)) return@execute
                if (!assembleStart(loaded.first, loaded.second, ticket, pairedCrypto, identityRevision, requireReliable)) {
                    startGate.observe(ticket) { startupFailure = StartupFailure.PREPARATION_FAILED }
                }
            } catch (error: Exception) {
                startGate.observe(ticket) { startupFailure = StartupFailure.PREPARATION_FAILED }
                appendEvent("会话启动失败 error=${error.javaClass.simpleName}")
            } finally {
                if (startGate.current(ticket) && !isRunning()) onNotStarted()
                startGate.finish(ticket)
            }
        }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            startGate.observe(ticket) { startupFailure = StartupFailure.PREPARATION_FAILED }
            startGate.finish(ticket)
            onNotStarted()
        }
    }

    private fun handleCredentialRevocation(ticket: Long, identity: SessionSigningIdentity) {
        // DeviceSessionLoop has already stopped its transport/queue before this callback.
        var retiredCapture:RuntimeCaptureConsent?=null
        var retiredPlane: cn.worktool.open.core.protocol.android.ControlledReliablePlane.ReliablePlaneHandle? = null
        val revokedGeneration = startGate.retire(ticket) {
            synchronized(lock) { retiredCapture=captureConsent;captureConsent=null; messageCollection?.stop(); messageCollection=null; loop = null; activeSigningIdentity = null
                retiredPlane = reliablePlane; reliablePlane = null }
            statusTracker.onSessionStopped()
            windowScheduler.stop()
            foreground?.stopRequested()
        } ?: return
        retiredCapture?.stop()
        retiredPlane?.close()
        RecoveryReadOnlyRuntimeHolder.invalidate()
        Thread {
            try {
                val expected = identity.boundIdentity() ?: return@Thread
                identity.invalidate()
                val revision = CredentialCommitAuthority.clearIfMatches(
                    cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext), expected)
                    ?: return@Thread
                val notice = CredentialRevocationNotice {
                    startGate.valid(revokedGeneration) && CredentialCommitAuthority.revision() == revision
                }
                if (notice.isCurrent()) onCredentialRevoked?.invoke(notice)
            } catch (error: Exception) {
                appendEvent("撤销凭据清理未确认 error=${error.javaClass.simpleName}; 会话保持停止")
            }
        }.apply { name = "wt-credential-revoke"; isDaemon = true }.start()
    }

    private fun assembleStart(
        credentials: DeviceCredentials, baseUrl: String, ticket: Long, pairedCrypto: PairedSessionCrypto?,
        identityRevision: Long, requireReliable: Boolean,
    ): Boolean {
        RecoveryReadOnlyRuntimeHolder.invalidate()
        val wsPath = credentials.wsPath
        if (wsPath.isNullOrBlank() && credentials.sessionId.isNullOrBlank()) {
            appendEvent("凭据缺 wsPath/sessionId，会话不可启动（请重新配对）")
            return false
        }
        val signingIdentity = SessionSigningIdentity()
        val signer = signingIdentity.capture(credentials,
            loadSeed = { SigningSeedStore(appContext).loadSeedHex() },
            currentCredentials = {
                cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext).load()
            },
            onDiagnostic = ::appendEvent)
        // W-M6：全量批（62 执行器，docs/10 §B B1~B4）+ 16 端口真实装配。
        // 回路自有端口经 RuntimePortHub（batch/structured/sessionControl/receiveLoop/
        // console/queue），设备侧端口见 DevicePortImpls（边界如实：510/514 打包=
        // Phase B 日志落盘器、243 扫码=FR-56 未交付诚实失败、223 企业名=null）。
        val homeGeneration = homeNavigationGeneration.get()
        val portHub = RuntimePortHub(
            pauseManager = pauseManager,
            clock = clock,
            homeNavigationActive = { homeNavigationGeneration.get() == homeGeneration &&
                synchronized(lock) { loop != null } },
            notifier = { errorCode, errorReason, stopMain ->
                DevicePortImpls.ConsoleToast(appContext).notice(errorCode, errorReason, stopMain)
                if (stopMain) this.stop()
            },
            onEvent = { appendEvent(it) },
        )
        val bindings = cn.worktool.open.feature.executor.ports.ExecutorBindings(
                querySink = QueryResultSink { _, _ -> error("No query execution owner") },
                files = object : LocalFilePort {
                    override fun defaultLogFilePath(): String = logFile.absolutePath
                    override fun stat(path: String): FileInfo? =
                        File(path).takeIf { it.isFile }?.let { FileInfo(it.name, it.absolutePath, it.length()) }
                },
                structured = portHub,
                batch = portHub,
                report = cn.worktool.open.feature.executor.report.MessageReportSink { beans ->
                    // FR-01 端→云上报（101/102）：socketType=2 上行；回路未连=不可投递
                    // （false，调用方 MessageEventReporter 内存暂存重试）。
                    portHub.loop?.sendReportBeans(beans) ?: false
                },
                session = portHub,
                loop = portHub,
                console = portHub,
                queue = portHub,
                resources = DevicePortImpls.Resources(appContext),
                logs = DevicePortImpls.Logs { logsDir },
                logUpload = DevicePortImpls.LogUpload(authorization = { portHub.loop?.logUploadAuthorization() }),
                remoteFiles = DevicePortImpls.RemoteFiles(appContext),
                qrJoin = DevicePortImpls.QrJoin(appContext),
                // 307 生产落地（2026-11-19 WF1）：经认证拉取 /api/v2/device-config
                // 快照→校验→原子落盘→读回（授权源同 510：会话活性门控凭据）。
                appConfig = DevicePortImpls.AppConfig(appContext, authorization = { portHub.loop?.logUploadAuthorization() }),
                corp = DevicePortImpls.CurrentCorp,
                // M3-4 设备域试点（WAVE5-T2a）：601 配置指令落盘口（AppSettings
                // 三键+版本同 commit）；301 configVersions 数据源同源。
                deviceConfig = DevicePortImpls.DeviceConfig(appContext),
        )
        // R12：controllerLog 唯一装配源=ControllerLogSink（lab 配对回路同源,装配分叉根因消除）。
        val executorRegistries = ProductionExecutorRegistry.fromContext(appContext, controllerLog = ControllerLogSink.of({ logEnabled }, logsDir, clock))
        fun queryRegistry(querySink: QueryResultSink,
            structured: cn.worktool.open.feature.executor.ports.StructuredResultSink) =
            executorRegistries.create(bindings.withQueryOutputs(querySink, structured))
        val registry = executorRegistries.create(bindings)
        var consentController:RuntimeCaptureConsent?=null
        // Lab 校准属性只登记界面选择器。可信发送仍需用户裁决和独立账号、会话证据。
        LabSendCalibration.install(appContext.getString(cn.worktool.open.app.R.string.wt_lab_send_calibration))
        val reliablePlaneAssembled = ReliablePlaneAssembly.assembled(appContext)
        val preparedPlane = if (reliablePlaneAssembled)
            cn.worktool.open.core.protocol.android.ControlledReliablePlane.open(appContext, true, baseUrl, credentials)
        else null
        var transferredPlane = false
        try {
        val reliablePlaneMode = preparedPlane?.mode
        if (reliablePlaneAssembled && reliablePlaneMode == null) appendEvent("可靠面未装配：身份或分区不匹配")
        check(!requireReliable || reliablePlaneMode != null) { "Renewed reliable scope unavailable" }
        val l = DeviceSessionLoop(
            credentials = credentials,
            baseUrl = baseUrl,
            sessionCrypto = pairedCrypto?.forSession(credentials, baseUrl), // cold restore has no private key: max0, never pretend AES-GCM
            // 2026-11-09 503 闭环修复装配核验：journal（SqliteJournalStore）即 503
            // 持久确认存储（query503_receipt 表，随库升级建表）——生产装配真实接入，
            // 非仅测试实例化；executionQueueFactory 不注入 = SerialCommandExecutionQueue
            //（单线程有界串行执行队列，耗时 UI 与连接回调分离）。
            journal = SqliteJournalStore(appContext),
            ordinarySendClaims = ordinarySendClaimStore,
            ordinaryTrustedSendV2 = if (TrustedSendV2EnableSwitch.enabled()) ordinaryTrustedSendProvision() else null,
            scheduler = Scheduler.shared(),
            clock = clock,
            registry = registry,
            queryRegistryFactory = ::queryRegistry,
            driverProvider = { AccessibilityUiDriver() },
            // D1=③（2026-12-03）：203 的校准路径——持机人在设置页显式开启后，装配屏幕证据发送适配器
            //（ScreenEvidenceTextSend：同一 durable claim 下发送 + 上屏校验；LOCAL_SENT 才成功，UNKNOWN 不重发）。
            // 默认关 = 203 保持既有阻断语义（require-trusted-send-evidence）。
            screenEvidenceSend = screenEvidenceSendConfigurationFor(AppSettings(appContext).screenEvidenceSendEnabled),
            // 配对设备 ID 和显示标题只描述请求，逐指令装配必须独立核验当前企微账号和会话。
            trustedSendV2 = trustedSendV2SessionConfiguration(
                driverProvider = { AccessibilityUiDriver() },
                scopeFor = { targetRoom, installedVersion ->
                    cn.worktool.open.feature.executor.commands.SendScope(
                        device = credentials.deviceId,
                        account = credentials.deviceId,
                        appVersion = installedVersion,
                        windowGeneration = "",
                        targetId = targetRoom,
                    )
                },
                installedTargetVersion = {
                    installedTargetAppVersion(appContext)?.toString().orEmpty()
                },
                watchProvider = { AccessibilityForeignWindowWatch() },
            ),
            pauseManager = TaskEnginePauseGate(pauseManager, ready = { securityConfiguration.version() != null }),
            configurationVersion = securityConfiguration::version,
            clientVersion = AppInfo.installedVersion(appContext),
            transportFactory = StatusTrackingTransportFactory(
                delegate = OkHttpWsTransport.Factory(OkHttpWsTransport.defaultClient()),
                tracker = statusTracker,
                clock = clock,
                observe = { update -> startGate.observe(ticket, update) },
            ),
            onHandshakeAccepted = { startGate.observe(ticket) { statusTracker.onHelloAccepted() } },
            persistRenewedCredentials = signingIdentity.rotationCommitter(
                cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext),
            ),
            onCredentialRotated = { _, _, _ ->
                consentController?.revoke();RecoveryReadOnlyRuntimeHolder.invalidate()
                // The 901 announcement has no authenticated recovery binding.
                reliablePlaneMode?.let {
                    it.hold("unbound_credential_rotation")
                    finishReliableRenewal(ticket, baseUrl, credentials, null, false)
                }
            },
            onCaptureScopeResponse = { generation, body -> consentController?.receive(generation,body) },
            onCredentialRevoked = { handleCredentialRevocation(ticket, signingIdentity) },
            onEvent = { line -> appendEvent(line) },
            onLocalExecResult = { _, commandType, errorCode, success, deviceDryRun, localTextSent ->
                synchronized(lock) {
                    lastOutcome[commandType] = CommandCatalog.Row.Outcome(
                        success, errorCode, clock(), commandType = commandType,
                        deviceDryRun = deviceDryRun, localTextSent = localTextSent,
                    )
                    if (lastOutcome.size > 64) { // 有界（指令号空间小，护栏而已）
                        val it = lastOutcome.entries.iterator()
                        it.next(); it.remove()
                    }
                }
            },
            dryRunGate = { dryRunEnabled },
            onDeferred = { commandId, commandType, receivedAtMillis ->
                // U1/U3：暂停拦截指令 → task-engine PauseManager 暂存（FR-52 只入队
                // 不执行；待执行队列视图/清空与运行时段休眠共用此数据源）。
                if (pauseManager.isPaused) {
                    pauseManager.enqueue(
                        PauseManager.DeferredCommand(
                            commandId = commandId,
                            commandType = commandType,
                            receivedAtMillis = receivedAtMillis,
                        ),
                        now = clock(),
                    )
                }
            },
            expiredTtlMillis = { expiredTtlMillis },
            retryCountProvider = { retryCount },
            takeBatchOutcomes = portHub::takeBatchOutcomes,
            // 会话 21 自愈（spec §5.5.1）：服务端重启凭据失忆 → 重建 POST 401 →
            // 以配对时注册的同一 Ed25519 签名密钥重协商换发新凭据（PairingActivity
            // 同源解析：JCA 优先/回退种子持久化 → 公钥稳定）。签名失败由协议层
            // 捕获落事件日志并回退重试路径，不撕裂重连循环。
            renegotiationSigner = signer,
            // Wave11 可靠面：Lab 装配位 ⇒ 协商绑定请求 + 换发断言回调（§3.3 接线）。
            reliableMode = reliablePlaneMode,
            recoveryBindingRequested = reliablePlaneAssembled,
            commitRecoveryRenewal = if (reliablePlaneAssembled) signingIdentity.recoveryRotationCommitter(
                cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore(appContext),
                current = { startGate.valid(ticket) && AppSettings(appContext).serverAddress == baseUrl },
            ) { previous, renewed, grant, stillCurrent ->
                try {
                    cn.worktool.open.core.protocol.android.ControlledReliablePlane.install(
                        appContext, grant, baseUrl, renewed, previous, stillCurrent,
                    )
                    true
                } catch (error: Exception) {
                    appendEvent("可靠面换发绑定未确认 error=${error.javaClass.simpleName}")
                    false
                }
            } else null,
            onRecoveryRenewalFinished = { renewed, crypto, installed ->
                finishReliableRenewal(ticket, baseUrl, renewed, crypto, installed)
            },
        )
        portHub.attach(l) // 端口解环：回路构造完成即挂（structured/report 经此转发）
        val consentIdentity=MessageCollectionProfiles.sha256((baseUrl+"\n"+credentials.deviceId+"\n"+
            credentials.pairedSigningPublicKeyHex+"\n"+credentials.tokenVersion+"\n"+credentials.deviceTokenHex).toByteArray(Charsets.UTF_8))
        val captureLoad = BundledCaptureProfiles.load(appContext, clock)
        val captureProfile = captureLoad.profile
        val reviewFor: (CaptureScope) -> String? = { scope -> captureProfile?.reviewFor(scope) }
        val captureState = CaptureConsent(consentIdentity, reviewFor, clock, { android.os.SystemClock.elapsedRealtime() })
        val attemptBudget = if (captureProfile?.isCurrent?.invoke() == true) runCatching {
            val store = cn.worktool.open.core.protocol.android.SqliteCaptureAttemptStore(appContext)
            CaptureAttemptBudget(store.spentGrantIds(), store::claim)
        }.getOrNull() else null
        val controller = RuntimeCaptureConsent(
            captureState, l, Scheduler.shared(), captureLoad.availability.diagnostic, attemptBudget,
        ) {
            // Read package metadata on the worker before deciding, outside capture/protocol locks.
            val installed = installedTargetAppVersion(appContext)
            val freshReview: (CaptureScope) -> String? = { scope ->
                if (captureProfile?.profile?.identity?.let { TargetAppVersion(it.versionName, it.versionCode) } == installed)
                    reviewFor(scope) else null
            }
            freshReview
        }
        consentController = controller
        var previousCapture:RuntimeCaptureConsent?=null
        val activated = try {
            l.prepareStart() // SQLite and key/package preparation stay off the UI/lifecycle lock.
            CredentialCommitAuthority.withRevision(identityRevision) { startGate.activate(ticket) {
            check(securityConfiguration.version() != null) { "Security settings changed during startup" }
            synchronized(lock) {
                check(reliablePlane == null) { "An active reliable plane still owns its journal" }
                reliablePlane = preparedPlane
                transferredPlane = true
                loop = l; activeSigningIdentity = signingIdentity
                previousCapture=captureConsent;captureConsent=controller
                messageCollection?.stop()
                messageCollection = MessageCollectionSubscription(
                    // W2G-6：会话在跑时失绑（用户中途关闭无障碍）→ 事件行提示。
                    // 此前只有指令失败回执间接暴露，后台期用户无感（审计 §3.1 缺口）。
                    onServiceLost = { appendEvent(A11yUnbindNotice.MESSAGE) },
                    onServiceRetired = controller::revoke,
                ) { service, serviceCurrent ->
                    fun activeBinding() = serviceCurrent() && startGate.valid(ticket)
                    createRuntimeCaptureConsumer(
                        profile = captureProfile,
                        clock = clock,
                        installedVersion = { installedTargetAppVersion(appContext) },
                        authorized = { a, i ->
                            val ok = controller.allowed(a, i)
                            if (!ok) {
                                val why = "采集授权拒绝：${controller.denial()}"
                                // 去重键抹掉数字：租约剩余毫秒数每次都不同，按原文比较永远「不相等」。
                                val key = why.replace(Regex("\\d+"), "#")
                                val nowMs = clock()
                                synchronized (captureDenialLock) {
                                    if (key != lastCaptureDenialKey || nowMs - lastCaptureDenialAt > 30000) {
                                        lastCaptureDenialKey = key; lastCaptureDenialAt = nowMs; appendEvent(why)
                                    }
                                }
                            }
                            ok
                        },
                        openAttempt = { generation, approval, identity ->
                            if (!activeBinding()) null else controller.openAttempt(generation, approval, identity) {
                                serviceCurrent() && currentCaptureConsent() === controller
                            }
                        },
                        windowSource = AndroidWindowCaptureSource(service),
                        asNode = ::AndroidUiNode,
                        bindingCurrent = ::activeBinding,
                        generation = l::observationGeneration,
                        execute = { action -> messageCollectionWorker.execute { action() } },
                    )
                }.also { it.start() }
            }
            statusTracker.onSessionStarted()
            check(l.startPrepared())
            foreground?.startRequested()
            heartbeatIntervalMillis = credentials.heartbeatIntervalSeconds * 1000L
            windowScheduler.startWith(clock())
        } } } catch (error: Exception) {
            if (synchronized(lock) { loop === l }) stopInternal(expected = ticket)
            else l.stop()
            throw error
        }
        previousCapture?.stop()
        if (!activated) {
            controller.stop()
            signingIdentity.invalidate()
            l.stop()
            return false
        }
        appendEvent("会话启动 tokenVersion=${credentials.tokenVersion} deviceId=${credentials.deviceId} → $baseUrl")
        // Stop invalidates the session's publication authority; this uses the existing journal path.
        if (synchronized(lock) { loop === l }) sendEnvSnapshot301(portHub)
        return true
        } finally {
            if (!transferredPlane) preparedPlane?.close()
        }
    }

    /**
     * FR-49 ③ / 契约 301 S1：会话建立即上报环境快照（appVersion/workVersion/
     * 分辨率/processSessionId/previousExitReason/logHealth + M3-4 configVersions
     * 块[设备域运行中生效版本，可选携带]）——socketType=2、
     * 无 commandId（自动上报非指令产物，服务端 301 上报分支消费）。
     * previousExitReason：SP 标记位近似（stop 正常落 marker，下次启动读后清；
     * 进程被杀无 marker → "unexpected_process_death" 无法区分冷启，v0.1 登记近似口径）。
     */
    private fun sendEnvSnapshot301(portHub: RuntimePortHub) {
        runCatching {
            val pm = appContext.packageManager.getPackageInfo("com.tencent.wework", 0).versionName ?: "?"
            val dm = android.util.DisplayMetrics().let { appContext.resources.displayMetrics }
            val prefs = appContext.getSharedPreferences("wt_runtime", android.content.Context.MODE_PRIVATE)
            val prevExit = prefs.getString("prev_exit", "first_run") ?: "first_run"
            prefs.edit().remove("prev_exit").apply()
            val today = LogStoreWriter.fileFor(logsDir, Date(clock()))
            val bean = cn.worktool.open.core.protocol.WeworkMessageBean(
                type = 301,
                extras = buildJsonObject {
                    put("appVersion", AppInfo.installedVersion(appContext))
                    put("workVersion", pm)
                    put("resolution", "${dm.widthPixels}x${dm.heightPixels}")
                    put("processSessionId", processSessionId)
                    put("previousExitReason", prevExit)
                    put("logHealth", buildJsonObject {
                        put("enabled", logEnabled)
                        put("todayFile", today.name)
                        put("todayBytes", if (today.isFile) today.length() else 0L)
                    })
                    // M3-4 设备域回报②（WAVE5-T2a，docs/17 §4.4）：configVersions
                    // 块=各域运行中生效版本（服务端据以推进 config_state.runtime；
                    // 伪版本拒收）。runtime_window 数据源=AppSettings 版本键——
                    // 未经过 601 服务端配置（或本地编辑后清除）=无键=域不回报
                    //（unreportable 如实，不伪报）。
                    AppSettings(appContext).runtimeWindowConfigVersion?.let { v ->
                        put("configVersions", buildJsonObject { put("runtime_window", v) })
                    }
                },
            )
            portHub.loop?.sendReportBeans(listOf(bean))
        }
    }

    fun stop() { stopInternal() }

    private fun stopInternal(expected: Long? = null): Long? {
        var detached: DeviceSessionLoop? = null
        var detachedCapture:RuntimeCaptureConsent?=null
        var identity: SessionSigningIdentity? = null
        var detachedPlane: cn.worktool.open.core.protocol.android.ControlledReliablePlane.ReliablePlaneHandle? = null
        val stopped = startGate.cancel(expected = expected) {
            homeNavigationGeneration.incrementAndGet()
            RecoveryReadOnlyRuntimeHolder.invalidate()
            startupFailure = null
            synchronized(lock) {
                detachedCapture=captureConsent;captureConsent=null; messageCollection?.stop(); messageCollection=null
                detached = loop; loop = null
                identity = activeSigningIdentity; activeSigningIdentity = null
                detachedPlane = reliablePlane; reliablePlane = null
            }
        } ?: return null
        try {
            detachedCapture?.stop()
            identity?.invalidate()
            // FR-49 ③：正常停止落 marker（下次启动 301 previousExitReason 数据源）
            if (detached != null) runCatching {
                appContext.getSharedPreferences("wt_runtime", android.content.Context.MODE_PRIVATE)
                    .edit().putString("prev_exit", "user_stop").apply()
            }
            // Stop never writes an unknown/default configuration back to storage.
            SessionStopCleanup.run(
                transport = detached?.let { current -> { current.stop() } },
                scheduling = { windowScheduler.stop() },
                status = { statusTracker.onSessionStopped() },
                foreground = { foreground?.stopRequested() },
            )
            appendEvent("会话停止")
        } finally {
            try {
                detachedPlane?.close()
            } finally {
                startGate.endStop()
            }
        }
        return stopped
    }

    /** 指令列表「上次执行状态」快照（type → 最近回执）。 */
    fun snapshotOutcomeByType(): Map<Int, CommandCatalog.Row.Outcome> =
        synchronized(lock) { lastOutcome.toMap() }

    /**
     * U3 清空待执行队列（docs/16 U3 / FR-37 设备侧面）：丢弃全部暂存指令并落审计
     * （SR-12）；暂停态不变（清空 ≠ 恢复）。返回被丢弃条数（UI toast 用）。
     */
    fun discardDeferredQueue(reason: String = "user-clear"): Int {
        val discarded = pauseManager.discardDeferred(reason = reason, actor = "app-main", now = clock())
        if (discarded.isNotEmpty()) {
            appendEvent("待执行队列已清空：${discarded.size} 条（$reason，SR-12 审计留痕）")
        }
        return discarded.size
    }

    /** 当前重连序号（采纳项「重连中(第N次)」文案；无会话 = 0）。 */
    fun reconnectAttempts(): Int = synchronized(lock) { loop }?.reconnectAttempts() ?: 0

    /** W2G-4：设备侧 UI 组件（悬浮窗服务等，无自有事件面）的审计事件入口（状态 tab 日志留痕）。 */
    internal fun appendDeviceSideEvent(line: String) = appendEvent(line)

    /** 事件环形缓冲快照（最新在末尾）。 */
    fun events(): List<String> = synchronized(lock) { eventBuffer.toList() }

    private val droppedLogLines = java.util.concurrent.atomic.AtomicLong()
    private val logWriter = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(256),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "wt-event-log").apply { isDaemon = true } },
        java.util.concurrent.RejectedExecutionHandler { _, _ -> droppedLogLines.incrementAndGet() },
    )

    private fun appendEvent(line: String) {
        // S9（线程安全 review）：SimpleDateFormat 非线程安全，回调来自 WS/调度器
        // 多线程——format 与环形缓冲写同锁串行化。
        val stamped = synchronized(lock) {
            "[${timeFmt.format(Date(clock()))}] $line".also {
                eventBuffer.addLast(it)
                while (eventBuffer.size > EVENT_BUFFER_MAX) eventBuffer.removeFirst()
                if (logEnabled) logWriter.execute { runCatching {
                        val dropped = droppedLogLines.getAndSet(0)
                        if (dropped > 0) LogStoreWriter.appendLine(logsDir, clock, "Event log overflow: dropped=$dropped")
                        LogStoreWriter.appendLine(logsDir, clock, it)
                    } }
            }
        }
        onEventLine?.invoke(stamped)
    }

    /** 运行时段配置快照（U1：windowScheduler 每 tick 实时读取 SharedPreferences）。 */
    private fun settingsSnapshot(): AppSettings = AppSettings(appContext)

    private companion object {
        /** 进程级会话标识（301 快照 processSessionId；进程存活期恒定）。 */
        private val processSessionId: String = java.util.UUID.randomUUID().toString()
        const val EVENT_BUFFER_MAX = 200
    }
}


/** WP-3（2026-11-17）：状态卡可靠面行纯函数（JVM 可测全分支）。
 *  只描述事实，不推断在线/业务状态。 */
internal fun reliableStatusLine(running: Boolean, assembled: Boolean, hasLane: Boolean, holdReason: String?): String = when {
    !running -> "可靠面：会话未运行"
    !assembled -> "可靠面：未装配（生产默认关闭）"
    !hasLane -> "可靠面：本次会话为普通车道（未协商）"
    holdReason != null -> "可靠面：暂停（$holdReason）"
    else -> "可靠面：就绪"
}
/**
 * task-engine [PauseManager]（FR-52 状态机）→ feature:executor 执行暂停门
 * （[ExecPauseGate]）适配器：执行器在执行前/步间断点查询的只读视图。
 */
class TaskEnginePauseGate(private val delegate: PauseManager, private val ready: () -> Boolean = { true }) : ExecPauseGate {
    override fun isPaused(): Boolean = !ready() || delegate.isPaused
    override fun pauseSource(): String? = if (!ready()) "security_configuration_not_ready" else delegate.pauseSource()
}

/**
 * WS 传输包装（状态卡观测桥）：连接开/断、入向帧、成功写出的出向帧（稳态 = 15s
 * 心跳帧）喂给 [SessionStatusTracker]。零协议语义改动——纯回调转发。
 */
class StatusTrackingTransportFactory(
    private val delegate: WsTransport.Factory,
    private val tracker: SessionStatusTracker,
    private val clock: () -> Long,
    private val observe: (() -> Unit) -> Unit = { it() },
) : WsTransport.Factory {

    private class ConnectionObservation { var closed = false }
    private val observationLock = Any()
    private var current: ConnectionObservation? = null

    private fun record(connection: ConnectionObservation?, terminal: Boolean = false, action: () -> Unit) {
        if (connection == null) return
        observe {
            synchronized(observationLock) {
                if (current === connection && !connection.closed) {
                    action()
                    if (terminal) connection.closed = true
                }
            }
        }
    }

    override fun create(): WsTransport = TrackingTransport(delegate.create())

    private inner class TrackingTransport(private val inner: WsTransport) : WsTransport {
        @Volatile private var connection: ConnectionObservation? = null

        override fun connect(url: String, listener: TransportListener) {
            val owner = synchronized(observationLock) {
                ConnectionObservation().also { current = it; connection = it }
            }
            // Starting a new connection cannot inherit an older authenticated online state.
            record(owner) { tracker.onDisconnected(clock()) }
            inner.connect(url, object : TransportListener {
                override fun onOpen() {
                    record(owner) { tracker.onConnected(clock()) }
                    listener.onOpen()
                }
                override fun onMessage(text: String) {
                    record(owner) { tracker.onFrameReceived(clock()) }
                    listener.onMessage(text)
                }
                override fun onFailure(t: Throwable?) {
                    record(owner, terminal = true) { tracker.onDisconnected(clock()) }
                    listener.onFailure(t)
                }
                override fun onClosed(code: Int, reason: String) {
                    record(owner, terminal = true) { tracker.onDisconnected(clock()) }
                    listener.onClosed(code, reason)
                }
            })
        }

        override fun send(text: String): Boolean {
            val owner = connection // A blocked old send must not credit its successor.
            return inner.send(text).also { ok -> if (ok) record(owner) { tracker.onFrameSent(clock()) } }
        }

        override fun close(code: Int, reason: String) {
            record(connection, terminal = true) { tracker.onDisconnected(clock()) }
            inner.close(code, reason)
        }
    }
}
