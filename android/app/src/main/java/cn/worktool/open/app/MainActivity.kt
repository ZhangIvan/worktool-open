/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore

/**
 * 主界面（产品冲刺 A 车道）：状态卡 + 快捷操作 + 底部标签页（状态|指令|设置）。
 *
 * 结构（activity_main.xml）：
 * - 顶部状态卡：机器人在线/离线（绿/灰圆点）+ server 地址 + 最后心跳时间。
 *   在线判定 = 会话在跑 && 连接开 && 最近心跳 ≤ 心跳间隔（默认 15s，随凭据），
 *   数据源 [SessionRuntime.statusTracker]（对 core:protocol V2Session 的传输层观测）。
 *   另有无障碍服务观测行（CR UI-02 + W2G-1 三态）：[WorkToolAccessibilityService.instance]
 *   为 null 时按 enabled 设置项快照区分「未授权」（警示 + 跳系统设置入口）与
 *   「已授权未绑定」（BP-3 陷阱态：MIUI enabled 已写但绑定延迟）两种文案——此时
 *   一切指令执行都会失败（AccessibilityUiDriver 无通道），不提示则用户无从知道原因。
 * - 中部快捷操作：暂停/恢复（FR-52，直接绑定 task-engine PauseManager；两步恢复
 *   状态机由 [PausePanelState] 映射，不可绕过）+ 干跑开关（FR-54 端侧干跑门，
 *   [SessionRuntime.dryRunEnabled] → DeviceSessionLoop.dryRunGate：下发指令只产出
 *   预览零副作用，回执 metaJson.deviceDryRun=true 标记）。
 *   FR-50 悬浮窗控制已实现接线（FloatControlService/FloatControlUi + 设置页开关与
 *   悬浮权限门，见本文件悬浮窗入口段；历史 dodDeferred 注释已随实现移除）。
 * - 底部标签页：状态（设备/会话信息 + 事件日志）| 指令（P0 置顶快捷 8 条 + 服务端
 *   权威目录全量 52 条（D2+P3，与管理台同源）+ 上次执行状态 + 详情干跑预览 FR-54）|
 *   设置（server 地址 / 断开配对 / 日志开关 / 关于）。
 *
 * 启动路由（BP-1/SP-1 + BP-7/SP-3 接线，判定 [AppLaunchRoute]）：**未授权无障碍 →
 * [SetupGuideActivity]（三卡引导，全绿放行）→ 未配对（无凭据或缺 server 地址）→
 * [PairingActivity] → 已配对 → 主界面 + onStart 自动 [SessionRuntime.start]（幂等，
 * [SessionAutoStart] 判定；会话生命周期归 [SessionForegroundService]，Activity
 * onDestroy 不再停止会话 = 持续在线）**。
 * SR-10：无任何伪装命名；G3：零遥测（所有数据仅本地 + 用户自配 server 会话）。
 */
/**
 * DEC-4/E8（2026-11-14）：NodeTreeDebugActivity 已迁 labDebug 源集——release/debug
 * 变体无入口无活动（设置页按钮默认 gone 且零绑定、清单无声明）；labDebug 变体由
 * LabApp.onCreate 安装 lab 专属入口绑定器（无反射；产品变体恒 null）。按钮留而
 * 活动走=release 崩溃的隐患随之清偿：产品变体里按钮不可见也不可点。
 */
var labNodeTreeDebugEntryBinder: ((MainActivity) -> Unit)? = null

class MainActivity : Activity() {

    private lateinit var settings: AppSettings
    private lateinit var credentialStore: AndroidKeystoreCredentialStore
    private lateinit var runtime: SessionRuntime
    private lateinit var commandAdapter: CommandListAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private data class PreparedUi(val settings: AppSettings, val credentials: AndroidKeystoreCredentialStore,
        val catalog: List<CommandCatalog.FixtureEntry>, val version: String)
    private val preparation = BackgroundPreparation<PreparedUi>(ActivityPreparationWorker) { action -> mainHandler.post(action) }
    private var activityStarted = false
    private var uiReady = false
    private var installedVersion = ""

    /** D1 启动加载状态机（onStart 后台解密在途去重 + 路由判定的单测锚点）。 */
    private val startupLoad = StartupLoadCoordinator()
    private val startupOwner = Any()
    private var loadedIdentity: DeviceCredentials? = null
    private var loadedIdentityRevision: Long = -1
    private var loadedEndpoint: String? = null
    private var credentialChangeBusy = false

    /**
     * W2G-1：无障碍 enabled 设置项快照（双源之一）。onStart 后台加载块内刷新
     * （Settings.Secure binder 读不落主线程），renderStatusCard 三态展示只读缓存。
     */
    @Volatile
    private var a11yAuthorizedSnapshot: Boolean = false

    private val tick = object : Runnable {
        override fun run() {
            if (runtime.isRunning()) NotificationPermissionGate.requestOnce(this@MainActivity)
            renderStatusCard()
            renderPausePanel()
            renderRecentEvents()
            commandAdapter.refresh(runtime.snapshotOutcomeByType())
            if (::queueContent.isInitialized && queueContent.visibility == View.VISIBLE) refreshQueueSegment()
            mainHandler.postDelayed(this, TICK_MILLIS)
        }
    }

    // 状态卡
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statusServer: TextView
    private lateinit var statusHeartbeat: TextView
    private lateinit var statusA11y: TextView
    private lateinit var openA11yButton: Button
    private lateinit var statusRtt: TextView
    private lateinit var statusWecom: TextView
    private lateinit var statusWindow: TextView

    /** U6 企微版本检测结果缓存（PackageManager 查询按 onStart 一次，不随 1s tick 刷新）。 */
    private var wecomResult: WecomCompatCheck.Result = WecomCompatCheck.Result(
        WecomCompatCheck.Verdict.NOT_CHECKED, null,
    )

    // 快捷操作
    private lateinit var pauseButton: Button
    private lateinit var cancelResumeButton: Button

    // 标签页
    private lateinit var tabStatus: View
    private lateinit var tabCommands: View
    private lateinit var tabSettings: View
    private lateinit var tabButtons: List<TextView>

    // 状态 tab
    private lateinit var sessionDetail: TextView
    private lateinit var eventLog: TextView
    private lateinit var eventLogRenderer: RecentEventLogRenderer

    // 指令 tab 分段（docs/16 U3）：目录 / 待执行
    private lateinit var commandListView: ListView
    private lateinit var queueContent: View
    private lateinit var queueSummary: TextView
    private lateinit var queueAdapter: DeferredQueueAdapter

    /**
     * D2+P3 服务端权威目录条目（APK assets 内 `admin-command-examples.json` 的解析缓存；
     * bindCommandsTab 读一次，tick 刷新只做条目→行映射不重复解析）。三份字节一致
     * （protocol/fixtures 权威源 / main assets / test resources）由
     * CommandCatalogFixtureTest 锁定。
     */
    private var catalogFixtureEntries: List<CommandCatalog.FixtureEntry> = emptyList()

    // 设置 tab
    private lateinit var settingsServerValue: TextView
    private lateinit var logSwitch: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prepareUi()
    }

    private fun prepareUi() {
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val message = TextView(this).apply { text = "正在加载本机设置与功能目录…" }
        val retry = Button(this).apply { text = "重试加载"; visibility = View.GONE }
        panel.addView(message); panel.addView(retry)
        setContentView(panel)
        retry.setOnClickListener { prepareUi() }
        val app = applicationContext
        preparation.start(load = {
            val loadedSettings = AppSettings(app).also { it.prepareForUi() }
            PreparedUi(loadedSettings, AndroidKeystoreCredentialStore(app),
                CommandCatalog.parseFixture(app.assets.open(CATALOG_FIXTURE_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }),
                AppInfo.installedVersion(app))
        }) { result ->
            if (isFinishing || isDestroyed) return@start
            val loaded = result.getOrNull()
            if (loaded == null) {
                message.text = "本机设置或功能目录加载失败。账号与配对未更改，请重试加载。"
                retry.visibility = View.VISIBLE
                return@start
            }
            settings = loaded.settings
            credentialStore = loaded.credentials
            catalogFixtureEntries = loaded.catalog
            installedVersion = loaded.version
            bindPreparedUi()
            uiReady = true
            if (activityStarted) loadSessionData()
        }
    }

    private fun bindPreparedUi() {
        // Preference disk read, catalog parsing and package query have completed off the UI thread.
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.main_btn_recovery).setOnClickListener {
            startActivity(Intent(this, RecoveryHistoryActivity::class.java))
        }
        // 进程级唯一运行时（SessionRuntimeHolder）：会话生命周期归前台服务，
        // 主界面只是观测面/控制面（BP-5/SP-2 改造）。
        runtime = SessionRuntimeHolder.get(this)
        // Security settings load on the existing startup worker, before any business execution.
        runtime.onCredentialRevoked = { notice ->
            // Runtime已停止原会话并在后台按原身份CAS清理；UI仅消费仍当前的通知。
            // 新配对持久化即废弃旧通知，即使其start回填尚未执行。
            mainHandler.post {
                if (!notice.isCurrent() || isFinishing || isDestroyed) return@post
                startupLoad.invalidate(suppressAutoStart = true)
                Toast.makeText(this, R.string.main_credential_revoked, Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(this, PairingActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    },
                )
            }
        }

        bindStatusCard()
        bindQuickActions()
        bindTabs()
        bindStatusTab()
        bindCommandsTab()
        bindSettingsTab()
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        if (uiReady) loadSessionData()
    }

    private fun loadSessionData() {
        if (credentialChangeBusy || ::runtime.isInitialized.not()) return // 未配对路由已 finish
        // Read failure must not freeze the status UI or hide a later deliberate reconnect.
        mainHandler.removeCallbacks(tick)
        mainHandler.post(tick)
        // D1（2026-11-10）：credentialStore.load()（AndroidKeystore AES-GCM 解密，硬件
        // keystore 往返）与 PackageManager 企微版本查询移后台 Thread——onStart 每次回
        // 前台都会执行，两项阻塞调用落主线程构成 ANR 风险（范式同 PairingActivity
        // onProbeConnection 的 Thread+post）。凭据就绪前界面如实显示「加载中」不阻塞；
        // 结果 post 回主线程后仅应用当前有效代次（保留路由及渲染，见
        // applyStartupData）。在途加载未回填时重复 onStart 不重复派发。
        val ticket = startupLoad.beginLoad(settings.serverAddress) ?: return
        if (::sessionDetail.isInitialized) {
            sessionDetail.text = getString(R.string.main_session_detail_loading)
        }
        Thread {
            // 阻塞面集中在后台线程（与 UI 无关）：Keystore 解密 + binder 查询。
            // W2G-1：无障碍 enabled 设置项（Settings.Secure binder 读）并入本块——
            // renderStatusCard 三态展示消费快照 a11yAuthorizedSnapshot，1s tick 主线程
            // 零 binder（不以周期轮询新引主线程 Settings 读，与 U1/U2 消除方向一致）。
            // W2G-3：overlay 授权（Settings.canDrawOverlays binder 读）并入本块——
            // applyStartupData 的悬浮窗启动判定改为纯消费快照。
            // 两项 Settings 读自身失败不拖垮凭据加载（默认按未授权/未授权呈现，
            // 随下次 onStart 重查）。
            val a11yAuthorized = runCatching { AccessibilityServiceGate.isAuthorized(this@MainActivity) }
                .getOrDefault(false)
            val overlaysAllowed = runCatching { Settings.canDrawOverlays(this@MainActivity) }
                .getOrDefault(false)
            val loaded = runCatching {
                CredentialCommitAuthority.snapshot(credentialStore) to WecomCompatCheck.readInstalledResult(packageManager)
            }
            mainHandler.post {
                if (!startupLoad.markApplied(ticket, settings.serverAddress)) return@post
                if (isFinishing || isDestroyed) return@post // 已 finish/销毁：丢弃本轮结果
                val data = loaded.getOrNull()
                if (data == null) {
                    sessionDetail.text = getString(R.string.main_session_load_failed)
                    return@post // unreadable storage is not "unpaired"; never clear/re-pair implicitly
                }
                wecomResult = data.second
                a11yAuthorizedSnapshot = a11yAuthorized
                loadedIdentity = data.first.first
                loadedIdentityRevision = data.first.second
                loadedEndpoint = ticket.serverAddress
                applyStartupData(data.first.first, ticket.serverAddress, a11yAuthorized, overlaysAllowed)
            }
        }.start()
    }

    /**
     * 当前有效代次的后台启动加载结果回主线程应用：
     * 路由判定（凭据/server 任一缺失 → 配对流）→ 四门设置同步 → 悬浮窗 →
     * SessionAutoStart 幂等自启 → 通知权限一次性请求 → 会话信息/事件渲染 → tick。
     * W2G-3：无障碍授权与 overlay 授权均以 onStart 后台块产出的快照入参
     * （[a11yAuthorized]/[overlaysAllowed]）——本段（主线程 post 回调）零 binder 直调。
     */
    private fun applyStartupData(creds: DeviceCredentials?, loadedAddress: String?, a11yAuthorized: Boolean, overlaysAllowed: Boolean) {
        if (creds != null && loadedAddress == null) {
            sessionDetail.text = "原配对仍在，但服务器地址不可用；请检查设置，不会自动重新配对。"
            return
        }
        when (AppLaunchRoute.decide(creds != null && loadedAddress != null,
            a11yAuthorized, settings.guideSkipAccessibility)) {
            AppLaunchRoute.Route.SETUP_GUIDE -> {
                startActivity(Intent(this, SetupGuideActivity::class.java)); finish(); return
            }
            AppLaunchRoute.Route.PAIRING -> {
                startActivity(Intent(this, PairingActivity::class.java)); finish(); return
            }
            AppLaunchRoute.Route.MAIN -> Unit
        }
        val decision = StartupLoadCoordinator.decide(creds, loadedAddress)
        if (decision !is StartupLoadCoordinator.Decision.StartSession) {
            startActivity(Intent(this, PairingActivity::class.java))
            finish()
            return
        }
        val creds = decision.credentials
        val baseUrl = decision.baseUrl
        // U4 TTL 门 + 采纳项 #12 重试次数（AppSettings → SessionRuntime → DeviceSessionLoop）。
        // U2 悬浮窗：开关开 + 已授权（W2G-3 快照，后台块查询）→ 拉起（进程重启后恢复常驻气泡）。
        if (settings.floatWindowEnabled && overlaysAllowed) {
            FloatControlService.start(this)
        }
        // BP-1/SP-1 ②：已配对 → 自动恢复会话。幂等（SessionAutoStart.KEEP_RUNNING =
        // 在跑不重启，避免每次 onStart 重拨 WS 抖动）；重配对的新会话由 PairingActivity
        // 成功回调显式 stop-then-start。前台服务随 start/stop 由 SessionRuntime.foreground 钩子联动。
        when (SessionAutoStart.decide(runtime.isStartingOrRunning(), creds, baseUrl)) {
            SessionAutoStart.Decision.START -> if (startupLoad.mayAutoStart()) runtime.start(creds, baseUrl, owner = startupOwner)
            else -> Unit // KEEP_RUNNING / SKIP_*：路由层已保证主界面只在已配对时可达
        }
        // CR Q4：主界面路径补 POST_NOTIFICATIONS 一次性请求——引导页只在「无障碍未授权」
        // 时可达，已开无障碍的设备永不进引导页 → API 33+ 常驻通知（「机器人运行中」）
        // 会被静默抑制。会话在跑时请求一次（进程级共享门，拒绝后不重复骚扰，与引导页同语义）。
        if (runtime.isRunning()) {
            NotificationPermissionGate.requestOnce(this)
        }
        renderSessionDetail(creds.deviceId, creds.sessionId)
        renderRecentEvents()
        // 异步回填可能落在上一轮 tick 钩子之后：先撤再挂，保证至多一条 tick 链。
        mainHandler.removeCallbacks(tick)
        mainHandler.post(tick)
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && ::eventLogRenderer.isInitialized) renderRecentEvents()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // W2G-5：通知权限拒绝 → 一次性恢复提示（深链入口在设置 tab）。
        if (requestCode == NotificationPermissionGate.REQUEST_CODE) {
            NotificationPermissionGate.onPermissionResult(this, grantResults)
        }
    }

    override fun onStop() {
        activityStarted = false
        startupLoad.invalidate()
        if (::runtime.isInitialized) runtime.cancelPendingStart(startupOwner)
        super.onStop()
        mainHandler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        preparation.close()
        // BP-5/SP-2：会话生命周期归 SessionForegroundService（前台服务常驻），Activity
        // 销毁**不再**停止会话（离开界面/熄屏后机器人仍在线）。显式停止只在：断开配对/
        // 修改 server（设置页）/ 902 凭据撤销。进程被系统回收时服务自愈重启见
        // SessionForegroundService.selfHealSessionIfNeeded。
        super.onDestroy()
    }

    // ---- 状态卡 ----

    private fun bindStatusCard() {
        statusDot = findViewById(R.id.main_status_dot)
        statusText = findViewById(R.id.main_status_text)
        statusServer = findViewById(R.id.main_status_server)
        statusHeartbeat = findViewById(R.id.main_status_heartbeat)
        statusRtt = findViewById(R.id.main_status_rtt)
        statusWecom = findViewById(R.id.main_status_wecom)
        statusWindow = findViewById(R.id.main_status_window)
        statusA11y = findViewById(R.id.main_status_a11y)
        openA11yButton = findViewById(R.id.main_btn_open_a11y)
        // CR UI-02：服务未开启时的一键入口（系统无障碍设置页；用户开启后返回本页，
        // 下一个 tick 即观测到连接并隐藏本入口）。
        openA11yButton.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }.onFailure {
                Toast.makeText(this, "无法打开系统页面，请手动进入系统无障碍设置；当前权限未改变", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderStatusCard() {
        val snap = runtime.statusTracker.snapshot()
        val status = RobotStatusComputer.compute(
            sessionStarted = snap.sessionStarted,
            connectionOpen = snap.connectionOpen,
            lastHeartbeatAtMillis = snap.lastHeartbeatAtMillis,
            handshakeAccepted = snap.handshakeAccepted,
            nowMillis = System.currentTimeMillis(),
            heartbeatIntervalMillis = runtime.heartbeatIntervalMillis,
        )
        val (dotRes, textRes) = when (status.stateCode) {
            RobotStatusComputer.STATE_ONLINE ->
                R.drawable.dot_online to R.string.main_status_online
            RobotStatusComputer.STATE_OFFLINE ->
                R.drawable.dot_offline to R.string.main_status_offline
            else -> R.drawable.dot_offline to R.string.main_status_not_started
        }
        statusDot.setBackgroundResource(dotRes)
        // 采纳项 #14：离线态显式「重连中(第N次)」（重连计数经 V2Session 透出；
        // 不弹模态框，状态卡文案承载）。
        val start = findViewById<Button>(R.id.main_btn_start_session)
        val stop = findViewById<Button>(R.id.main_btn_stop_session)
        start.isEnabled = !credentialChangeBusy && !runtime.isStarting() &&
            (!runtime.isRunning() || runtime.securityConfigurationDiagnostic() != null)
        stop.isEnabled = runtime.isStartingOrRunning()
        findViewById<TextView>(R.id.main_collection_status).text = listOfNotNull(
            runtime.securityConfigurationDiagnostic(), runtime.trustedSendDiagnostic(),
            runtime.messageCollectionDiagnostic(), runtime.reliablePlaneDiagnostic()).joinToString("\n")
        val attempts = runtime.reconnectAttempts()
        if (runtime.isStarting()) {
            statusText.setText(R.string.main_status_starting)
        } else if (snap.sessionStarted && snap.connectionOpen && !snap.handshakeAccepted) {
            statusText.setText(R.string.main_status_handshaking)
        } else if (!runtime.isRunning() && runtime.startupFailure != null) {
            statusText.setText(when (runtime.startupFailure) {
                SessionRuntime.StartupFailure.FOREGROUND_FAILED -> R.string.main_start_foreground_failed
                SessionRuntime.StartupFailure.CREDENTIALS_UNAVAILABLE -> R.string.main_start_missing_credentials
                else -> R.string.main_start_failed
            })
        } else if (status.stateCode == RobotStatusComputer.STATE_OFFLINE && attempts > 0) {
            statusText.text = getString(R.string.main_status_reconnecting, attempts)
        } else {
            statusText.setText(textRes)
        }
        statusServer.text = settings.serverAddress.orEmpty()
        statusHeartbeat.text =
            getString(R.string.main_status_heartbeat, RobotStatusComputer.heartbeatAgeText(status.heartbeatAgeMillis))
        // 采纳项 #8：RTT 彩条（<100ms 绿 / <999ms 黄 / 其余红；观测口径见
        // SessionStatusTracker.Snapshot.lastRttMillis 注——出向→入向配对上界近似）。
        val rtt = snap.lastRttMillis
        statusRtt.text = getString(R.string.main_status_rtt, rtt ?: -1L)
        statusRtt.setTextColor(
            getColor(
                when (RobotStatusComputer.rttBand(rtt)) {
                    RobotStatusComputer.RttBand.GREEN -> R.color.status_online
                    RobotStatusComputer.RttBand.YELLOW -> R.color.status_warn
                    RobotStatusComputer.RttBand.RED -> R.color.status_error
                    RobotStatusComputer.RttBand.UNKNOWN -> R.color.status_offline
                },
            ),
        )
        statusRtt.visibility = if (rtt == null) View.GONE else View.VISIBLE
        renderWecomRow()
        // U1：非时段内休眠行（非模态；判定源 = 会话的运行时段调度器当前口径）。
        val windowEnabled = settings.runtimeWindowEnabled
        val outOfWindow = windowEnabled &&
            runtime.windowScheduler.currentVerdict(System.currentTimeMillis()) ==
            cn.worktool.open.core.task.WindowVerdict.OUT_OF_WINDOW
        statusWindow.visibility = if (outOfWindow) View.VISIBLE else View.GONE
        // CR UI-02 + W2G-1 无障碍三态观测（enabled≠Bound 同屏可辨，BP-3 陷阱显形）：
        // 双源 = instance（绑定真值，本行实时读）+ a11yAuthorizedSnapshot（enabled
        // 设置项快照，onStart 后台块刷新）。三态：
        // ① 未授权（enabled=false）→ 警示 + 跳系统设置入口（服务连接后自动隐藏）；
        // ② 已授权未绑定（enabled=true 且 instance=null，MIUI 绑定延迟态）→ 如实
        //   告知「开关已开、服务未连接」，指引等待或重启应用，不再冒称未授权；
        // ③ 已连接 → 整块隐藏。观测点与服务/调试页同源（instance）。
        val a11yConnected = WorkToolAccessibilityService.instance != null
        statusA11y.visibility = if (a11yConnected) View.GONE else View.VISIBLE
        openA11yButton.visibility = if (a11yConnected) View.GONE else View.VISIBLE
        if (!a11yConnected) {
            if (a11yAuthorizedSnapshot) {
                statusA11y.text = getString(R.string.main_a11y_pending_bound)
                statusA11y.setTextColor(getColor(R.color.status_warn))
            } else {
                statusA11y.text = getString(R.string.main_a11y_off)
                statusA11y.setTextColor(getColor(R.color.status_offline))
            }
        }
    }

    /** U6 企微版本行（docs/05 兼容矩阵只读副本；onStart 重查，tick 不重复查 PackageManager）。 */
    private fun renderWecomRow() {
        val r = wecomResult
        when (r.verdict) {
            WecomCompatCheck.Verdict.NOT_INSTALLED -> {
                statusWecom.text = getString(R.string.main_wecom_not_installed)
                statusWecom.setTextColor(getColor(R.color.status_offline))
            }
            WecomCompatCheck.Verdict.COMPATIBLE -> {
                statusWecom.text = getString(R.string.main_wecom_compatible, r.versionName)
                statusWecom.setTextColor(getColor(R.color.status_online))
            }
            WecomCompatCheck.Verdict.UNVERIFIED -> {
                statusWecom.text = getString(R.string.main_wecom_unverified, r.versionName ?: "?")
                statusWecom.setTextColor(getColor(R.color.status_warn))
            }
            WecomCompatCheck.Verdict.UNKNOWN -> {
                statusWecom.text = getString(R.string.main_wecom_unknown,
                    r.versionName?.takeUnless { it.isBlank() } ?: "?")
                statusWecom.setTextColor(getColor(R.color.status_warn))
            }
            WecomCompatCheck.Verdict.QUERY_DENIED -> {
                statusWecom.text = getString(R.string.main_wecom_query_denied)
                statusWecom.setTextColor(getColor(R.color.status_warn))
            }
            WecomCompatCheck.Verdict.QUERY_FAILED -> {
                statusWecom.text = getString(R.string.main_wecom_query_failed)
                statusWecom.setTextColor(getColor(R.color.status_warn))
            }
            WecomCompatCheck.Verdict.NOT_CHECKED -> {
                statusWecom.text = getString(R.string.main_wecom_not_checked)
                statusWecom.setTextColor(getColor(R.color.status_offline))
            }
            WecomCompatCheck.Verdict.INCOMPATIBLE -> {
                statusWecom.text = getString(R.string.main_wecom_incompatible, r.versionName)
                statusWecom.setTextColor(getColor(R.color.status_error))
            }
        }
    }

    // ---- 快捷操作（FR-52 暂停/恢复 + 悬浮窗开关）----

    private fun bindQuickActions() {
        pauseButton = findViewById(R.id.main_btn_pause)
        cancelResumeButton = findViewById(R.id.main_btn_cancel_resume)
        pauseButton.setOnClickListener {
            val panel = PausePanelState.of(runtime.pauseManager.state)
            PausePanelState.dispatchPrimary(
                runtime.pauseManager, panel.action,
                nowMillis = System.currentTimeMillis(), actor = ACTOR,
            )
            renderPausePanel()
            renderRecentEvents()
        }
        cancelResumeButton.setOnClickListener {
            runtime.pauseManager.cancelResumeRequest(System.currentTimeMillis())
            renderPausePanel()
            renderRecentEvents()
        }

        // FR-54 端侧干跑开关：开 = 下发指令只产出「将要做什么」预览（零副作用），
        // 持久化 AppSettings + 注入 SessionRuntime.dryRunEnabled（下次会话生效延续）。
        val dryRunSwitch = findViewById<Switch>(R.id.main_switch_dry_run)
        dryRunSwitch.isChecked = settings.dryRunEnabled
        dryRunSwitch.setOnCheckedChangeListener { _, checked ->
            settings.dryRunEnabled = checked
        }
    }

    private fun renderPausePanel() {
        val panel = PausePanelState.of(runtime.pauseManager.state)
        pauseButton.setText(
            when (panel.action) {
                PausePanelState.Action.PAUSE -> R.string.main_pause
                PausePanelState.Action.REQUEST_RESUME -> R.string.main_resume_request
                PausePanelState.Action.CONFIRM_RESUME -> R.string.main_resume_confirm
            },
        )
        cancelResumeButton.visibility = if (panel.showCancelResume) View.VISIBLE else View.GONE
    }

    // ---- 底部标签页 ----

    private fun bindTabs() {
        tabStatus = findViewById(R.id.main_tab_status_content)
        tabCommands = findViewById(R.id.main_tab_commands_content)
        tabSettings = findViewById(R.id.main_tab_settings_content)
        tabButtons = listOf(
            findViewById(R.id.main_tab_btn_status),
            findViewById(R.id.main_tab_btn_commands),
            findViewById(R.id.main_tab_btn_settings),
        )
        tabButtons.forEachIndexed { index, button ->
            button.setOnClickListener { selectTab(index) }
        }
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        val contents = listOf(tabStatus, tabCommands, tabSettings)
        contents.forEachIndexed { i, content -> content.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { i, button ->
            val selected = i == index
            button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            button.setTextColor(getColor(if (selected) R.color.primary else R.color.text_secondary))
        }
    }

    // ---- 状态 tab：会话信息 + 事件日志 ----

    private fun bindStatusTab() {
        sessionDetail = findViewById(R.id.main_session_detail)
        eventLog = findViewById(R.id.main_event_log)
        findViewById<Button>(R.id.main_btn_toggle_events).setOnClickListener { button ->
            val show = eventLog.visibility != View.VISIBLE
            eventLog.visibility = if (show) View.VISIBLE else View.GONE
            (button as Button).setText(if (show) R.string.main_hide_events else R.string.main_show_events)
        }
        eventLogRenderer = RecentEventLogRenderer(
            getString(R.string.ui_events_empty), currentText = { eventLog.text },
        ) { text -> eventLog.text = text }
        renderRecentEvents()
    }

    private fun renderSessionDetail(deviceId: String, pairedSessionId: String?) {
        sessionDetail.text = getString(R.string.main_session_detail, deviceId, pairedSessionId ?: "—")
    }

    private fun renderRecentEvents() {
        eventLogRenderer.render(runtime.events())
    }

    // ---- 指令 tab：目录 / 待执行 分段（docs/16 U3）----

    private fun bindCommandsTab() {
        // Catalog was validated on the preparation worker; failure leaves the explicit retry screen.
        commandAdapter = CommandListAdapter()
        commandAdapter.refresh(runtime.snapshotOutcomeByType())
        commandListView = findViewById(R.id.main_command_list)
        commandListView.adapter = commandAdapter
        commandListView.setOnItemClickListener { _, _, position, _ ->
            (commandAdapter.itemAt(position) as? CatalogItem.Entry)
                ?.let { showCommandDetail(it.row) }
        }

        queueContent = findViewById(R.id.main_cmd_queue_content)
        queueSummary = findViewById(R.id.main_queue_summary)
        queueAdapter = DeferredQueueAdapter()
        findViewById<ListView>(R.id.main_queue_list).adapter = queueAdapter

        findViewById<Button>(R.id.main_cmd_seg_catalog).setOnClickListener { showCommandsSegment(catalog = true) }
        findViewById<Button>(R.id.main_cmd_seg_queue).setOnClickListener { showCommandsSegment(catalog = false) }
        findViewById<Button>(R.id.main_btn_clear_queue).setOnClickListener { confirmClearQueue() }
        showCommandsSegment(catalog = true)
    }

    /** 目录/待执行分段切换（U3；APK「查看待执行消息列表」对话框的页面化等价）。 */
    private fun showCommandsSegment(catalog: Boolean) {
        commandListView.visibility = if (catalog) View.VISIBLE else View.GONE
        queueContent.visibility = if (catalog) View.GONE else View.VISIBLE
        // UI v2（R14-M1.2-②）：分段选中染色，与底栏 selectTab 同语法（粗体+pine，未选=石墨）。
        val segCatalog = findViewById<Button>(R.id.main_cmd_seg_catalog)
        val segQueue = findViewById<Button>(R.id.main_cmd_seg_queue)
        segCatalog.setTypeface(null, if (catalog) Typeface.BOLD else Typeface.NORMAL)
        segCatalog.setTextColor(getColor(if (catalog) R.color.primary else R.color.text_secondary))
        segQueue.setTypeface(null, if (!catalog) Typeface.BOLD else Typeface.NORMAL)
        segQueue.setTextColor(getColor(if (!catalog) R.color.primary else R.color.text_secondary))
        if (!catalog) refreshQueueSegment()
    }

    private fun refreshQueueSegment() {
        val deferred = runtime.pauseManager.deferred()
        queueAdapter.rows = deferred
        queueSummary.text = getString(R.string.main_queue_summary, deferred.size)
    }

    /** 清空待执行队列（确认对话框 → PauseManager.discardDeferred，SR-12 全量审计）。 */
    private fun confirmClearQueue() {
        val count = runtime.pauseManager.deferred().size
        if (count == 0) {
            Toast.makeText(this, R.string.main_queue_cleared_toast, Toast.LENGTH_SHORT).show()
            refreshQueueSegment()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.main_queue_clear_title)
            .setMessage(getString(R.string.main_queue_clear_message, count))
            .setPositiveButton(R.string.main_queue_clear_confirm) { _, _ ->
                runtime.discardDeferredQueue(reason = "user-clear")
                Toast.makeText(this, R.string.main_queue_cleared_toast, Toast.LENGTH_SHORT).show()
                refreshQueueSegment()
            }
            .setNegativeButton(R.string.main_dialog_cancel, null)
            .show()
    }

    /** 待执行队列行适配器（U3：commandId/type/入队时间；数据源 PauseManager.deferred）。 */
    private inner class DeferredQueueAdapter : BaseAdapter() {

        var rows: List<cn.worktool.open.core.task.PauseManager.DeferredCommand> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_command, parent, false)
            val row = rows[position]
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(row.receivedAtMillis))
            view.findViewById<TextView>(R.id.cmd_row_title).text =
                getString(R.string.main_queue_item, row.commandId, row.commandType)
            view.findViewById<TextView>(R.id.cmd_row_types).text = fmt
            view.findViewById<TextView>(R.id.cmd_row_last).text = ""
            return view
        }
    }

    private fun showCommandDetail(row: CommandCatalog.Row) {
        val body = layoutInflater.inflate(R.layout.dialog_command_detail, null as ViewGroup?)
        body.findViewById<TextView>(R.id.cmd_detail_types).text =
            getString(R.string.cmd_detail_types, row.allTypes.joinToString("/"), CommandCatalog.riskLabel(row.risk))
        body.findViewById<TextView>(R.id.cmd_detail_params).text = row.paramsNote
        body.findViewById<TextView>(R.id.cmd_detail_last).text =
            getString(R.string.cmd_detail_last, CommandCatalog.lastStatusText(row.lastOutcome))
        val preview = body.findViewById<TextView>(R.id.cmd_detail_preview)
        val previewButton = body.findViewById<Button>(R.id.cmd_detail_dry_run)
        previewButton.setOnClickListener {
            // FR-54 干跑预览：task-engine DryRunRunner 同引擎同路径，零副作用（本地渲染）
            preview.text = CommandCatalog.dryRunPreview(row) { System.currentTimeMillis() }.toString()
        }
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setView(body)
            .setPositiveButton(R.string.main_dialog_ok, null)
            .show()
    }

    /** 指令 tab 列表项（D2+P3）：分组标题或目录行（ListView 双视图类型）。 */
    sealed class CatalogItem {
        class Header(val text: String) : CatalogItem()
        class Entry(val row: CommandCatalog.Row) : CatalogItem()
    }

    /**
     * 目录适配器（D2+P3）：两段式 = P0 置顶快捷段（docs/05 首批 8 条，快捷位不变）
     * + 服务端权威目录全量段（fixture 顺序全部条目，名称/示例逐条来自 fixture）。
     * tick 每秒 refresh：只做条目→行映射（含执行回执回填），fixture 解析已缓存。
     */
    private inner class CommandListAdapter : BaseAdapter() {

        private var items: List<CatalogItem> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        fun itemAt(position: Int): CatalogItem = items[position]

        fun refresh(outcomes: Map<Int, CommandCatalog.Row.Outcome>) {
            val p0Rows = CommandCatalog.p0(outcomes)
            val fixtureRows = CommandCatalog.fixtureRows(catalogFixtureEntries, outcomes)
            items = buildList {
                add(CatalogItem.Header(getString(R.string.catalog_section_p0)))
                addAll(p0Rows.map { CatalogItem.Entry(it) })
                add(CatalogItem.Header(getString(R.string.catalog_section_full, fixtureRows.size)))
                addAll(fixtureRows.map { CatalogItem.Entry(it) })
            }
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int =
            if (items[position] is CatalogItem.Header) VIEW_TYPE_HEADER else VIEW_TYPE_ENTRY

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = when (val item = items[position]) {
            is CatalogItem.Header ->
                (convertView ?: layoutInflater.inflate(R.layout.item_catalog_section, parent, false))
                    .also { it.findViewById<TextView>(R.id.catalog_section_title).text = item.text }
            is CatalogItem.Entry -> {
                val view = convertView ?: layoutInflater.inflate(R.layout.item_command, parent, false)
                val row = item.row
                view.findViewById<TextView>(R.id.cmd_row_title).text = row.title
                view.findViewById<TextView>(R.id.cmd_row_types).text =
                    getString(R.string.cmd_row_types, row.allTypes.joinToString("/"), CommandCatalog.riskLabel(row.risk))
                view.findViewById<TextView>(R.id.cmd_row_last).text =
                    getString(R.string.cmd_row_last, CommandCatalog.lastStatusText(row.lastOutcome))
                view
            }
        }
    }

    // ---- 设置 tab ----

    private fun bindSettingsTab() {
        settingsServerValue = findViewById(R.id.main_settings_server_value)
        logSwitch = findViewById(R.id.main_settings_log_switch)

        renderSettingsServer()
        // 关于（版本 + License + 致谢）：版本取实际安装包（含 Lab 后缀）
        findViewById<TextView>(R.id.main_about_body).text =
            getString(R.string.about_body, installedVersion)

        findViewById<Button>(R.id.main_btn_change_server).setOnClickListener { confirmChangeServer() }
        findViewById<Button>(R.id.main_btn_unpair).setOnClickListener { confirmUnpair() }
        // DEC-4/E8：调试入口按钮默认隐藏；lab 变体经 labNodeTreeDebugEntryBinder
        // （LabApp 安装）恢复可见并绑定跳转——产品变体 binder 恒 null。
        findViewById<Button>(R.id.main_btn_open_debug).apply {
            visibility = View.GONE
            labNodeTreeDebugEntryBinder?.invoke(this@MainActivity)
        }

        logSwitch.isChecked = settings.logEnabled
        logSwitch.setOnCheckedChangeListener { _, checked ->
            settings.logEnabled = checked
        }

        findViewById<Button>(R.id.main_btn_capture_consent).setOnClickListener { showCaptureConsent() }
        // W2G-5 通知拒绝恢复入口：深链系统应用通知设置页（一次性 toast 之外的常驻入口；fail-soft）。
        findViewById<Button>(R.id.main_btn_notification_settings).setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }.onFailure {
                Toast.makeText(this, R.string.notify_deep_link_failed, Toast.LENGTH_LONG).show()
            }
        }
        bindRuntimeWindowSettings()
        bindFloatWindowSwitch()
        bindSkipExpiredSettings()
        bindScreenEvidenceSendSettings()
        bindRetryCountSetting()
        findViewById<Button>(R.id.main_btn_start_session).setOnClickListener {
            if (!runtime.startStoredSessionByUser(startupOwner)) {
                Toast.makeText(this, R.string.main_start_not_admitted, Toast.LENGTH_LONG).show()
            }
            renderStatusCard()
        }
        findViewById<Button>(R.id.main_btn_stop_session).setOnClickListener { confirmStopSession() }
    }

    private fun showCaptureConsent() {
        val rows=runtime.captureRows()
        val layout=android.widget.LinearLayout(this).apply {
            orientation=android.widget.LinearLayout.VERTICAL;setPadding(32,16,32,16)
            addView(TextView(this@MainActivity).apply { text=runtime.captureStatus()+
                "\n本机同意仅当前会话有效，断线、停止或重启后需重新同意。服务器范围不等于本机授权。" })
            if(rows.isEmpty())addView(TextView(this@MainActivity).apply { text="\n暂无有效范围；缺少真实校准记录时无法启用。" })
            rows.forEach { row ->
                addView(Button(this@MainActivity).apply {
                    text = row.title + when {
                        row.serverSpent -> " · 服务端观察额度已用"
                        row.localBudget == CaptureAttemptBudget.Status.SPENT -> " · 本机尝试已用"
                        row.localBudget == CaptureAttemptBudget.Status.UNKNOWN -> " · 本机预算状态不明"
                        row.approved -> " · 已同意"
                        row.available -> " · 待同意"
                        else -> " · 未校准，不可同意"
                    }
                    setOnClickListener { showCaptureScope(row) }
                })
            }
        }
        val scroll=android.widget.ScrollView(this).apply { addView(layout) }
        AlertDialog.Builder(this).setTitle(R.string.capture_consent_title).setView(scroll)
            .setPositiveButton("刷新范围（一次）") { _,_->
                runtime.refreshCaptureScopes()
                Toast.makeText(this,runtime.captureStatus()+"\n稍后重新打开查看实际结果；失败不会自动重试。",Toast.LENGTH_LONG).show()
            }.setNeutralButton("全部撤销") { _,_->runtime.revokeCaptureConsent();showCaptureConsent() }
            .setNegativeButton("关闭",null).show()
    }
    private fun showCaptureScope(row:CaptureConsentRow) {
        val expires=java.text.DateFormat.getDateTimeInstance().format(java.util.Date(row.expiresAt))
        val budget = if (!row.singleSnapshot) "" else "\nzcode 一次验收模式只允许一次有界可见快照尝试，可能含旧内容或多条入向，空结果或失败也耗额。服务端最多尝试一次回调。" +
            "\n本机预算：${when (row.localBudget) {
                CaptureAttemptBudget.Status.SPENT -> "已用"
                CaptureAttemptBudget.Status.AVAILABLE -> "本机尚未记录使用，执行前会核验"
                else -> "状态不明"
            }}" + if (row.serverSpent) "；服务端观察额度已用" else "；服务器尚未接纳观察"
        val builder=AlertDialog.Builder(this).setTitle(row.title)
            .setMessage("范围：所有当前或未来显示此标题的会话，可能包含同名会话；只读可见收到的纯文本快照，首批可能是旧消息。\n有效至：$expires\n版本：${row.appVersion}\n校准档案：${row.profileId}\n授权记录：${row.id}$budget\n"+
                if(row.available)"同意不会持久保存，断线或停止即清除。" else "当前范围、校准或预算条件未满足，不能同意。")
            .setNegativeButton("拒绝 / 撤销") { _, _ -> applyCaptureDecision(row, allow = false) }
            .setNeutralButton("返回") { _,_->showCaptureConsent() }
        if (row.available) builder.setPositiveButton("明确同意此范围") { _, _ ->
            applyCaptureDecision(row, allow = true)
        }
        builder.show()
    }

    private fun applyCaptureDecision(row: CaptureConsentRow, allow: Boolean) {
        runtime.decideCaptureScope(row, allow) { accepted ->
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val applied = accepted && runtime.captureDecisionApplied(row, allow)
                val message = when {
                    applied && allow -> "已同意当前范围"
                    applied -> "已拒绝或撤销当前范围的本机同意"
                    allow -> "界面所示范围、校准或租约已失效，未启用"
                    else -> "该范围已变化或失效，请查看当前范围状态"
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                showCaptureConsent()
            }
        }
    }

    /** U1 运行时段设置区：总开关 + 双 TimePicker（默认 8:00–22:00，跨零点支持）。 */
    private fun bindRuntimeWindowSettings() {
        val windowSwitch = findViewById<Switch>(R.id.main_settings_window_switch)
        val startButton = findViewById<Button>(R.id.main_btn_window_start)
        val endButton = findViewById<Button>(R.id.main_btn_window_end)
        val summary = findViewById<TextView>(R.id.main_settings_window_summary)

        fun render() {
            windowSwitch.isChecked = settings.runtimeWindowEnabled
            startButton.text = getString(R.string.settings_window_start, minuteText(settings.runtimeWindowStartMinute))
            endButton.text = getString(R.string.settings_window_end, minuteText(settings.runtimeWindowEndMinute))
            summary.text = if (settings.runtimeWindowEnabled) {
                getString(
                    R.string.settings_window_summary_on,
                    minuteText(settings.runtimeWindowStartMinute),
                    minuteText(settings.runtimeWindowEndMinute),
                )
            } else {
                getString(R.string.settings_window_summary_off)
            }
        }

        windowSwitch.setOnCheckedChangeListener { _, checked ->
            settings.runtimeWindowEnabled = checked
            // 配置变更即重置调度器基线（避免用旧窗口态误判边界迁移）
            runtime.windowScheduler.rebase(System.currentTimeMillis())
            render()
        }
        startButton.setOnClickListener {
            pickTime(settings.runtimeWindowStartMinute) { minute ->
                settings.runtimeWindowStartMinute = minute
                runtime.windowScheduler.rebase(System.currentTimeMillis())
                render()
            }
        }
        endButton.setOnClickListener {
            pickTime(settings.runtimeWindowEndMinute) { minute ->
                settings.runtimeWindowEndMinute = minute
                runtime.windowScheduler.rebase(System.currentTimeMillis())
                render()
            }
        }
        render()
    }

    private fun pickTime(currentMinute: Int, onPicked: (Int) -> Unit) {
        android.app.TimePickerDialog(
            this,
            { _, hour, minute -> onPicked(hour * 60 + minute) },
            currentMinute / 60,
            currentMinute % 60,
            true,
        ).show()
    }

    private fun minuteText(minuteOfDay: Int): String =
        "${minuteOfDay / 60}:${"%02d".format(minuteOfDay % 60)}"

    /** U2 悬浮窗开关：缺 overlay 授权跳系统设置页（复用引导式授权，fail-soft）。 */
    private fun bindFloatWindowSwitch() {
        val floatSwitch = findViewById<Switch>(R.id.main_settings_float_switch)
        floatSwitch.isChecked = settings.floatWindowEnabled
        floatSwitch.setOnCheckedChangeListener { _, checked ->
            settings.floatWindowEnabled = checked
            if (checked) {
                if (Settings.canDrawOverlays(this)) {
                    FloatControlService.start(this)
                } else {
                    Toast.makeText(this, R.string.float_no_permission, Toast.LENGTH_LONG).show()
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }.onFailure {
                        Toast.makeText(this, "无法打开悬浮窗授权页面，请在系统应用权限中手动设置", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                FloatControlService.stop(this)
            }
        }
    }

    /**
     * D1=③（2026-12-03）：203 文本发送（上屏校验）开关。默认关；打开前弹确认（LOCAL_SENT 只是本地证据、
     * 对端送达未知不重发、同账号并发同文无法归因），取消则回弹。关闭不需要确认。
     */
    private fun bindScreenEvidenceSendSettings() {
        val switch = findViewById<Switch>(R.id.main_settings_screen_evidence_send_switch)
        switch.isChecked = settings.screenEvidenceSendEnabled
        switch.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                settings.screenEvidenceSendEnabled = false
                return@setOnCheckedChangeListener
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_screen_evidence_send_confirm_title)
                .setMessage(R.string.settings_screen_evidence_send_confirm_body)
                .setPositiveButton(R.string.settings_screen_evidence_send_confirm_ok) { _, _ ->
                    settings.screenEvidenceSendEnabled = true
                    switch.isChecked = true
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> switch.isChecked = false }
                .setOnCancelListener { switch.isChecked = false }
                .show()
        }
    }

    /** U4 跳过过期指令：开关 + TTL 小时数（1/2/4/8 单选）。 */
    private fun bindSkipExpiredSettings() {
        val skipSwitch = findViewById<Switch>(R.id.main_settings_skip_expired_switch)
        val ttlButton = findViewById<Button>(R.id.main_btn_ttl_hours)
        skipSwitch.isChecked = settings.skipExpiredEnabled
        skipSwitch.setOnCheckedChangeListener { _, checked ->
            settings.skipExpiredEnabled = checked
        }
        val hoursOptions = intArrayOf(1, 2, 4, 8)
        ttlButton.text = getString(R.string.settings_ttl_button, settings.expiredTtlHours)
        ttlButton.setOnClickListener {
            val labels = hoursOptions.map { "$it 小时" }.toTypedArray()
            val checkedIndex = hoursOptions.indexOf(settings.expiredTtlHours).takeIf { it >= 0 } ?: 1
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_ttl_title)
                .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                    settings.expiredTtlHours = hoursOptions[which]
                    ttlButton.text = getString(R.string.settings_ttl_button, hoursOptions[which])
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.main_dialog_cancel, null)
                .show()
        }
    }

    /** 采纳项 #12：513本地资源采集失败重试次数（0/1/2/3/5 单选；0 = 首错即停）。 */
    private fun bindRetryCountSetting() {
        val retryButton = findViewById<Button>(R.id.main_btn_retry_count)
        val options = intArrayOf(0, 1, 2, 3, 5)
        fun render() {
            retryButton.text = getString(R.string.settings_retry_button, settings.retryCount)
        }
        retryButton.setOnClickListener {
            val labels = options.map { if (it == 0) "0（不重试）" else "$it 次" }.toTypedArray()
            val checkedIndex = options.indexOf(settings.retryCount).takeIf { it >= 0 } ?: 0
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_retry_title)
                .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                    settings.retryCount = options[which]
                    render()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.main_dialog_cancel, null)
                .show()
        }
        render()
    }

    /** 采纳项 #11 停止会话（确认后 SessionRuntime.stop；不用 System.exit）。 */
    private fun confirmStopSession() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_stop_session)
            .setMessage(R.string.session_stop_confirm)
            .setPositiveButton(R.string.settings_stop_session) { _, _ ->
                startupLoad.invalidate(suppressAutoStart = true)
                runtime.stop()
                Toast.makeText(this, R.string.session_stopped_toast, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.main_dialog_cancel, null)
            .show()
    }

    private fun renderSettingsServer() {
        settingsServerValue.text = settings.serverAddress.orEmpty()
    }

    /** 修改 server 地址：凭据由原 server 签发，换地址必须重新配对（如实告知）。 */
    private fun confirmChangeServer() {
        val input = EditText(this).apply { hint = getString(R.string.settings_server_hint) }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_change_server_title)
            .setMessage(R.string.settings_change_server_message)
            .setView(input)
            .setPositiveButton(R.string.settings_change_server_confirm) { _, _ ->
                val verdict = OnboardingForms.validateServerAddress(input.text.toString())
                if (verdict is OnboardingForms.ServerAddress.Invalid) {
                    Toast.makeText(this, R.string.pair_addr_error_format, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val normalized = (verdict as OnboardingForms.ServerAddress.Valid).normalized
                if (OnboardingForms.securityCheck(normalized) != null) {
                    Toast.makeText(this, R.string.pair_addr_error_security_generic, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                removeCurrentCredentials(normalized)
            }
            .setNegativeButton(R.string.main_dialog_cancel, null)
            .show()
    }

    /** 断开配对：清除加密凭据（server 侧凭据仍在，可重新配对复活）。 */
    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_unpair_title)
            .setMessage(R.string.settings_unpair_message)
            .setPositiveButton(R.string.settings_unpair_confirm) { _, _ ->
                removeCurrentCredentials(null)
            }
            .setNegativeButton(R.string.main_dialog_cancel, null)
            .show()
    }

    private fun removeCurrentCredentials(nextEndpoint: String?) {
        if (credentialChangeBusy) return
        val expected = loadedIdentity
        if (expected == null) {
            Toast.makeText(this, "设备身份尚未读取，请返回后重新读取", Toast.LENGTH_LONG).show()
            return
        }
        val revision = loadedIdentityRevision
        val endpoint = loadedEndpoint
        credentialChangeBusy = true
        startupLoad.invalidate(suppressAutoStart = true)
        runtime.stop()
        findViewById<Button>(R.id.main_btn_change_server).isEnabled = false
        findViewById<Button>(R.id.main_btn_unpair).isEnabled = false
        sessionDetail.text = "正在确认并清理原配对凭据，请勿重复操作"
        renderStatusCard()
        Thread {
            val result = runCatching {
                CredentialCommitAuthority.clearOwnedEndpoint(credentialStore, expected, revision, endpoint,
                    readEndpoint = { settings.serverAddress }, writeEndpoint = {
                        settings.serverAddress = nextEndpoint
                        check(settings.serverAddress == nextEndpoint)
                    })
            }
            mainHandler.post {
                credentialChangeBusy = false
                if (isFinishing || isDestroyed) return@post
                findViewById<Button>(R.id.main_btn_change_server).isEnabled = true
                findViewById<Button>(R.id.main_btn_unpair).isEnabled = true
                val committed = result.getOrNull()
                loadedIdentity = null // require fresh load before any later removal
                if (committed != null && CredentialCommitAuthority.revision() == committed) {
                    goPairing()
                } else {
                    sessionDetail.text = "配对清理未确认或身份已变化，未进入配对；请返回后重新读取状态"
                    Toast.makeText(this, "操作未确认，未自动重试", Toast.LENGTH_LONG).show()
                }
                renderStatusCard()
            }
        }.start()
    }

    private fun goPairing() {
        startActivity(
            Intent(this, PairingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            },
        )
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val ACTOR = "app-main"

        /** D2+P3 目录资产（src/main/assets 双份拷贝之一；与 protocol fixture 字节一致）。 */
        const val CATALOG_FIXTURE_ASSET = "admin-command-examples.json"
        const val VIEW_TYPE_HEADER = 0
        const val VIEW_TYPE_ENTRY = 1
    }
}
