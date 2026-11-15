/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.AccessibilitySendTargetEvidenceCollector
import cn.worktool.open.feature.executor.commands.AccessibilityTrustedTextUi
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceProfile
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.commands.SendScopeIdentityChain
import cn.worktool.open.feature.executor.commands.SendWindowWatch
import cn.worktool.open.feature.executor.commands.TrustedTextUiV2
import cn.worktool.open.feature.executor.runtime.UiDriver

/**
 * W1 block 1c — 生产装配面 for TrustedTextSend V2（V2 合同 §十.91：「不能永远只交空 adapter」，
 * 同时 203 关闭语义不动）。
 *
 * 装配是真实代码路径（非永远 null 的空 adapter），但默认保持阻断：组装一个生产
 * [TrustedTextV2Provision] 必须同时满足三个显式门：
 *  1. [TrustedSendV2EnableSwitch]——显式用户裁决开关（E-1 条款 + 平台残余风险的
 *     用户裁决；缺省 false，生产代码没有任何路径把它置 true）；
 *  2. [CalibratedChatEvidenceRegistry] 中存在与已安装企微版本匹配、经校准评审的
 *     chat-evidence profile（registry 缺省空 = 未校准 = 拒绝）；
 *  3. 块 1a 的实机身份核验链：[AccessibilitySendTargetEvidenceCollector] 对目标房间
 *     采集 BOUND 证据，[SendScopeIdentityChain.provisionScope] 只在绑定时铸造
 *     window-bound scope（配置复制的身份不足以启用手脚）。
 *
 * 任一门不满足 → 返回 null + 明确 blocked 原因（203 保持关闭，回执语义不变）。
 * LOCAL_SENT 始终只是本地证据，绝不宣称接收方送达；UNKNOWN 绝不触发自动重发。
 */

/** Explicit per-session v2 trusted-send provision (mirrors [TrustedTextConfiguration]). */
data class TrustedTextV2Provision(
    val scope: SendScope,
    val ui: TrustedTextUiV2,
    val profileEvidenceRef: String,
)

/**
 * 用户裁决开关（W1 块 1c）。缺省 false；没有任何生产代码路径置 true——唯一例外是
 * labDebug+显式构建属性的实验位（[LabSendCalibration]，W8 A3：-PworktoolLabCalibration
 * 注入 reviewed lab 档案时随之翻开；release/未带属性变体零装配零翻转）。翻转它 = 用户
 * 对 TrustedTextSendV2 E-1 条款（同账号并发同文单行归因）与平台残余风险的显式裁决，
 * 不是构建默认值。203 的关闭语义在开关翻开之前保持逐字不变。
 */
internal object TrustedSendV2EnableSwitch {
    @Volatile
    var explicitlyEnabledByUserAdjudication: Boolean = false

    fun enabled(): Boolean = explicitlyEnabledByUserAdjudication
}

/** Closed blocked reasons surfaced to assembly diagnostics (never platform strings). */
enum class TrustedSendV2BlockedReason {
    NOT_ADJUDICATED,
    NO_CALIBRATED_PROFILE,
    IDENTITY_EVIDENCE_UNBOUND,
}

/**
 * 装配器：给定 UiDriver + 外来窗口哨兵 + 已安装企微版本，按三重门组装生产 provision。
 * 纯 Kotlin（依赖注入的 driver/watch），全矩阵 JVM 可测。
 */
class TrustedSendV2Assembly(
    private val driver: UiDriver,
    private val windowWatch: SendWindowWatch?,
    private val targetPackage: String = "com.tencent.wework",
) {
    /**
     * 为一条目标为 [targetRoom] 的指令组装 provision。任何门失败 → null（调用方保持
     * 203 阻断路径）；[blocked] 回传首个失败门供诊断。
     */
    fun assemble(
        configured: SendScope,
        targetRoom: String,
        installedAppVersion: String,
        blocked: (TrustedSendV2BlockedReason) -> Unit = {},
    ): TrustedTextV2Provision? {
        if (!TrustedSendV2EnableSwitch.enabled()) {
            blocked(TrustedSendV2BlockedReason.NOT_ADJUDICATED)
            return null
        }
        val profile: CalibratedChatEvidenceProfile =
            CalibratedChatEvidenceRegistry.lookup(installedAppVersion)
                ?: run {
                    blocked(TrustedSendV2BlockedReason.NO_CALIBRATED_PROFILE)
                    return null
                }
        // 块 1a：实机身份核验链 —— 不猜选择器；证据非 BOUND 即拒绝。
        val collector = AccessibilitySendTargetEvidenceCollector(driver, profile, targetPackage = targetPackage)
        val evidence = collector.collect(targetRoom)
        val scope = SendScopeIdentityChain.provisionScope(configured, targetRoom, evidence)
            ?: run {
                blocked(TrustedSendV2BlockedReason.IDENTITY_EVIDENCE_UNBOUND)
                return null
            }
        val ui = AccessibilityTrustedTextUi(
            driver = driver,
            profile = profile,
            expectedScope = scope,
            windowWatch = windowWatch,
        )
        return TrustedTextV2Provision(scope, ui, profile.evidenceRef)
    }
}

/**
 * W1 块 1b 的 Android 实现：基于无障碍事件的外来窗口哨兵。
 *
 * - `foreignIntrusionCount`：统计自进程启动以来观测到的外来窗口状态变化
 *   （TYPE_WINDOW_STATE_CHANGED 且包名 ≠ 受信目标包 ≠ 本应用包）。外来窗口在
 *   两个树轮询之间出现又消失也能被计数（事件驱动的计数器，不依赖树可观测）。
 * - `foregroundWindows`：当前 active/focused 应用窗口清单（服务 windows 快照）。
 * - 任一观测面不可得（服务未连接/框架异常）→ 返回 null；适配器按 fail-closed 处理。
 *
 * 只读哨兵：本类不执行任何动作、不上报任何窗口文本/标题——仅包名/计数。
 */
internal open class AccessibilityForeignWindowWatch(
    private val targetPackage: String = WETARGET_PACKAGE,
    private val selfPackage: String? = null,
) : SendWindowWatch {

    private val intrusions = java.util.concurrent.atomic.AtomicLong(0L)

    /** Event sink facet: call from the accessibility service event dispatch (open for test observation). */
    open fun onEvent(event: cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot) {
        if (event.eventType != WINDOW_STATE_CHANGED) return
        val pkg = event.packageName ?: return
        if (pkg == targetPackage || pkg == selfPackage) return
        intrusions.incrementAndGet()
    }

    override fun foreignIntrusionCount(): Long? {
        val service = cn.worktool.open.core.accessibility.WorkToolAccessibilityService.instance
            ?: return null
        return runCatching { service.windows.orEmpty().size }.getOrNull()?.let { intrusions.get() }
    }

    override fun foregroundWindows(): List<SendWindowWatch.ForegroundWindowFacts>? {
        val service = cn.worktool.open.core.accessibility.WorkToolAccessibilityService.instance
            ?: return null
        return runCatching {
            // Bounded read: only the ACTIVE/FOCUSED application window roots (the same
            // fact channel every driver observation uses); never a full-window inventory
            // sweep, and no titles/text — package identity only. The framework exposes
            // a window's package only through its root node.
            service.windows.orEmpty()
                .filter { it.isActive || it.isFocused }
                .take(2)
                .map { window ->
                    SendWindowWatch.ForegroundWindowFacts(
                        packageName = window.root?.packageName?.toString(),
                        windowId = window.id,
                        active = window.isActive,
                        focused = window.isFocused,
                    )
                }
        }.getOrNull()
    }

    private companion object {
        /** android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED (32). */
        const val WINDOW_STATE_CHANGED = 0x00000020
    }
}

/**
 * 事件哨兵注册面（W6 LOW-1 修复：服务就绪回调挂接）。
 *
 * [mount] 经 [WorkToolAccessibilityService.addConnectionListener] 订阅服务生命周期：
 * - 装配时服务未连接 → **不再静默 no-op**：监听器立即登记，`addConnectionListener`
 *   会以当前（null）实例先行回调一次（无服务=零挂接，无副作用）；
 * - 服务**后连接**（onServiceConnected）→ 监听器收到非空实例 → 挂接事件 sink（watch 生效）；
 * - 服务断开/销毁（onDestroy，instance=null）→ 清除该 watch 的挂接登记；同一 watch
 *   在下一次连接的新服务实例上自动重挂（旧服务的 sink 列表随实例销毁废弃，无需摘除）。
 *
 * 幂等：同一 watch 只登记一个连接监听器；对同一服务实例只挂一次 sink；重复 mount
 * 同一 watch 无叠加计数。核心后动作门（[SendWindowWatch] 消费侧）保持不动。
 */
internal object AccessibilityForeignWindowWatchMount {
    /** Watches with a connection listener already registered (mount idempotence). */
    private val listenerRegistered = java.util.Collections.synchronizedSet(HashSet<AccessibilityForeignWindowWatch>())

    /** (watch, service-instance) pairs whose event sink is attached. */
    private val mounted = java.util.Collections.synchronizedSet(
        HashSet<Pair<AccessibilityForeignWindowWatch, cn.worktool.open.core.accessibility.WorkToolAccessibilityService>>(),
    )

    fun mount(watch: AccessibilityForeignWindowWatch) = mount(
        watch,
        addListener = { listener -> cn.worktool.open.core.accessibility.WorkToolAccessibilityService.addConnectionListener(listener) },
        registerSink = { service, sink -> service.addEventSink(sink) },
    )

    /**
     * Lifecycle mount with injectable edges (JVM test seam for the connect/disconnect
     * frames). The listener body and attach/detach bookkeeping below are the production
     * logic; only the two service touchpoints are injected.
     */
    internal fun mount(
        watch: AccessibilityForeignWindowWatch,
        addListener: (((cn.worktool.open.core.accessibility.WorkToolAccessibilityService?) -> Unit) -> Unit),
        registerSink: (cn.worktool.open.core.accessibility.WorkToolAccessibilityService,
            cn.worktool.open.core.accessibility.event.AccessibilityEventSink) -> Unit,
    ) {
        if (!listenerRegistered.add(watch)) return
        addListener { service -> onServiceChanged(watch, service, registerSink) }
    }

    /** Connection frame: attach on a (new) non-null instance; clear pairs on disconnect. */
    internal fun onServiceChanged(
        watch: AccessibilityForeignWindowWatch,
        service: cn.worktool.open.core.accessibility.WorkToolAccessibilityService?,
        registerSink: (cn.worktool.open.core.accessibility.WorkToolAccessibilityService,
            cn.worktool.open.core.accessibility.event.AccessibilityEventSink) -> Unit,
    ) {
        if (service == null) {
            mounted.removeAll { it.first === watch }
            return
        }
        if (!mounted.add(watch to service)) return
        val sink = object : cn.worktool.open.core.accessibility.event.AccessibilityEventSink {
            override fun onAccessibilityEvent(event: cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot) {
                watch.onEvent(event)
            }
        }
        runCatching { registerSink(service, sink) }
            .onFailure { mounted.remove(watch to service) }
    }
}

/** Session-level configuration carried into DeviceSessionLoop (mirrors TrustedTextConfiguration). */
data class TrustedSendV2Configuration(
    /**
     * Per-command administrative scope template factory: (targetRoom, installedVersion)
     * -> UNBOUND scope (blank windowGeneration; the evidence chain mints the observed
     * window token at assembly time). device/account are administrative identity fields
     * (single-account-device model) — NOT machine identity proof, which only the
     * evidence chain provides.
     */
    val scopeFor: (targetRoom: String, installedVersion: String) -> SendScope,
    /** Installed target (WeCom) version provider; package-manager-backed in production. */
    val installedTargetVersion: () -> String,
    val assembly: TrustedSendV2Assembly,
)

/**
 * SessionRuntime 装配入口：开关关闭（缺省）→ null（203 保持既有阻断语义，逐字不变）；
 * 开关打开 → 组装 [TrustedSendV2Configuration]（registry/证据门仍会在逐指令装配时拒绝）。
 * 本函数是"代码就绪 + 默认关 + 显式启用开关归用户裁决"的落点。
 */
internal fun trustedSendV2SessionConfiguration(
    driverProvider: () -> UiDriver,
    scopeFor: (targetRoom: String, installedVersion: String) -> SendScope,
    installedTargetVersion: () -> String,
    watchProvider: () -> AccessibilityForeignWindowWatch,
): TrustedSendV2Configuration? {
    if (!TrustedSendV2EnableSwitch.enabled()) return null
    val watch = watchProvider()
    AccessibilityForeignWindowWatchMount.mount(watch)
    return TrustedSendV2Configuration(scopeFor, installedTargetVersion,
        TrustedSendV2Assembly(driverProvider(), watch))
}
