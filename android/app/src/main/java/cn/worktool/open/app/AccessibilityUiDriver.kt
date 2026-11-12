/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.android.AndroidUiNode
import cn.worktool.open.core.accessibility.ops.AtomicOperations
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.QueryWindowDriverFactory
import cn.worktool.open.feature.executor.runtime.QueryWindowGuard
import cn.worktool.open.feature.executor.runtime.QueryWindowObservation
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection
import cn.worktool.open.feature.executor.runtime.QueryWindowPolicy
import cn.worktool.open.feature.executor.runtime.ActiveWindowOwner
import cn.worktool.open.feature.executor.runtime.QueryWindowFacts

/**
 * 真机 UiDriver（T3.4 执行回路接线）：把 T2.4 无障碍通道（服务根节点 + 原子操作库）
 * 适配为 T3.1 [UiDriver] 接缝——W-M3R 缺失的「真机可替换」实现。
 *
 * - [currentRoot]：服务 rootInActiveWindow 快照（界面不可得/服务未连接 → null，
 *   计划首步 NODE_NOT_FOUND 失败路径，与 JVM Fake 同语义）；
 * - click/inputText/scroll：原子操作库（含手势/剪贴板回退，docs/02 §3）；
 * - goBack：GLOBAL_ACTION_BACK；
 * - sleep/nowMillis：真实时钟（超时语义归 [UiDriver.awaitNode] 轮询循环）。
 *
 * 服务未连接（用户未授权无障碍）时一切界面操作返回 null/false——执行计划按步失败
 * 上报错误码，不抛异常（崩溃面收敛）。
 */
class AccessibilityUiDriver(
    /**
     * 前台 Activity 上下文提供者（会话 9 系列收口：MIUI 对**服务上下文**的
     * startActivity 按 BAL 间歇拦截（MIUIOP 10021 rejectTime 与尝试时刻吻合），
     * Activity 上下文恒放行——对齐原 APK「前台 UI 发起跳转」模型）。装配层
     * （Lab/主界面运行时）持有前台 Activity 时注入；null = 仅服务上下文路径。
     */
    private val foregroundActivityContext: (() -> android.content.Context?)? = null,
) : UiDriver, QueryWindowDriverFactory {

    private val service: WorkToolAccessibilityService?
        get() = WorkToolAccessibilityService.instance

    /** 原子操作库按服务实例懒建（服务重连后重建；gestures/clipboard 网关随之刷新）。 */
    private var opsHolder: AtomicOperations? = null
    private var opsService: WorkToolAccessibilityService? = null

    private fun ops(): AtomicOperations? {
        val s = service ?: return null
        if (opsHolder == null || opsService !== s) {
            opsHolder = s.atomicOperations
            opsService = s
        }
        return opsHolder
    }

    /** Query-only policy. Other commands retain currentRoot and AtomicOperations compatibility. */
    override fun openQueryWindowDriver(): QueryWindowGuard = QueryWindowGuard(
        timing = this,
        observe = {
            val s = queryRead(QueryWindowRejection.SERVICE_UNAVAILABLE) { service }
                ?: throw QueryWindowRejected(QueryWindowRejection.SERVICE_UNAVAILABLE)
            val active = queryRead(QueryWindowRejection.ACTIVE_ROOT_READ_FAILED) { s.rootInActiveWindow }
                ?: throw QueryWindowRejected(QueryWindowRejection.ACTIVE_ROOT_MISSING)
            val activeMetadata = queryRead(QueryWindowRejection.ACTIVE_ROOT_READ_FAILED) {
                (active.packageName == WETARGET_PACKAGE) to active.windowId
            }
            // Read each platform property once. Never combine two window.root observations.
            val windows = queryRead(QueryWindowRejection.WINDOWS_READ_FAILED) { s.windows.orEmpty() }
            fun refuse(reason: QueryWindowRejection): Nothing {
                val inventory = runCatching { windowRejectionInventory(windows,
                    if (activeMetadata.first) ActiveWindowOwner.TARGET else ActiveWindowOwner.UNKNOWN,
                    activeMetadata.second) }.getOrNull()
                throw QueryWindowRejected(reason, inventory)
            }
            val foreground = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) {
                windows.map { window ->
                    WindowMetadata(window, window.isActive, window.isFocused)
                }.filter { it.active || it.focused }
            }
            val selected = foreground.singleOrNull()
            // Preserve short circuiting: an inactive/unfocused/foreign observation needs no type/root read.
            val preliminary = QueryWindowFacts(activeMetadata.first, activeMetadata.second,
                foreground.size, selected?.active == true, selected?.focused == true,
                true, activeMetadata.second, false, false, null)
            QueryWindowPolicy.rejection(preliminary)?.takeUnless { it == QueryWindowRejection.WINDOW_ROOT_MISSING }
                ?.let { refuse(it) }
            val windowMetadata = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) {
                selected!!.window.type to selected.window.id
            }
            val initial = preliminary.copy(application = windowMetadata.first == AccessibilityWindowInfo.TYPE_APPLICATION,
                windowId = windowMetadata.second)
            QueryWindowPolicy.rejection(initial)?.takeUnless { it == QueryWindowRejection.WINDOW_ROOT_MISSING }
                ?.let { refuse(it) }
            val root = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) { selected!!.window.root }
            val rootMetadata = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) {
                (root?.packageName == WETARGET_PACKAGE) to root?.windowId
            }
            QueryWindowPolicy.rejection(initial.copy(rootPresent = root != null,
                rootPackageMatches = rootMetadata.first, rootWindowId = rootMetadata.second))
                ?.let { refuse(it) }
            // G5 root 选取缺陷修复（2026-11-12，507 live 诊断：企微 AI 助手常驻悬浮窗占据
            // rootInActiveWindow）：以上窗口清单/归属校验全部通过后，active root 仍可能是
            // 无主界面锚的辅助浮层。此时在已核 TARGET 属主 application 窗口内确定性选取
            // 主内容根（MainRootSelection：含 ibe 优先 → 节点数最大且面积≈最大观测根）。
            // 校验代码路径零改动；UNKNOWN 属主窗口绝入候选。决策按窗口集键缓存
            //（观察根本身每次仍取现窗新快照，页面导航不致读到陈树）。
            val windowKey = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) {
                windows.joinToString(",") { window -> "${window.id}:${window.type}" } + "@${activeMetadata.second}"
            }
            val cached = mainRootDecision
            val decision = if (cached != null && cached.key == windowKey) cached else {
                val computed = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) {
                    val candidates = windows.mapIndexed { index, window ->
                        val candidateRoot = try { window.root } catch (_: Exception) { null }
                        val wrapped = candidateRoot?.let(::AndroidUiNode)
                        MainRootSelection.Candidate(
                            ordinal = index,
                            root = wrapped,
                            windowId = window.id,
                            application = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                            targetOwner = wrapped?.packageName == WETARGET_PACKAGE,
                        )
                    }
                    MainRootSelection.select(AndroidUiNode(active), activeMetadata.second, candidates)
                }
                SelectionDecision(windowKey, computed.changedRoot,
                    computed.takeIf { it.changedRoot }?.windowId, computed.summary).also { mainRootDecision = it }
            }
            lastMainRootSelectionDiagnostic = decision.summary
            if (!decision.changedRoot) {
                QueryWindowObservation(AndroidUiNode(active), activeMetadata.second)
            } else {
                val freshRoot = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) {
                    windows.firstOrNull { window -> window.id == decision.selectedWindowId }?.root
                } ?: throw QueryWindowRejected(QueryWindowRejection.WINDOW_ROOT_READ_FAILED)
                val wrapped = AndroidUiNode(freshRoot)
                val freshWindowId = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) {
                    wrapped.windowId ?: decision.selectedWindowId
                } ?: throw QueryWindowRejected(QueryWindowRejection.ACTIVE_WINDOW_ID_UNKNOWN)
                QueryWindowObservation(wrapped, freshWindowId)
            }
        },
        back = { service?.performGlobalAction(AccessibilityServiceHelper.GLOBAL_ACTION_BACK) == true },
    )

    /** Cached main-root decision; the key covers the window set (id:type) plus the active window id. */
    private class SelectionDecision(
        val key: String,
        val changedRoot: Boolean,
        val selectedWindowId: Int?,
        val summary: String?,
    )

    @Volatile private var mainRootDecision: SelectionDecision? = null

    /** G5 选取诊断（本地取证元数据；单窗/主界面锚在场恒 null）。 */
    @Volatile private var lastMainRootSelectionDiagnostic: String? = null

    override val mainRootSelectionDiagnostic: String? get() = lastMainRootSelectionDiagnostic

    private data class WindowMetadata(val window: AccessibilityWindowInfo, val active: Boolean,
        val focused: Boolean)

    private inline fun <T> queryRead(reason: QueryWindowRejection, block: () -> T): T = try { block() }
        catch (_: Exception) { throw QueryWindowRejected(reason) }

    override fun currentRoot(): UiNode? {
        val s = service ?: return null
        // 观测面（2026-11-04 会话 9l 修正）：企微多窗（主活动窗 + 半屏 Panel 窗）时
        // interactiveRoots 的**第一个**企微窗口可能是 Panel（内容树不含列表容器，
        // 502 实证「滚动容器缺失」）。优先 rootInActiveWindow：包名命中目标即用
        // （= 真正聚焦的活动页）；未命中再扫交互窗口；最后回退活动窗根。
        val active: AccessibilityNodeInfo? = s.rootInActiveWindow
        if (active?.packageName == WETARGET_PACKAGE) return AndroidUiNode(active)
        s.interactiveRoots().firstOrNull { it.packageName == WETARGET_PACKAGE }
            ?.let { return AndroidUiNode(it) }
        return active?.let { AndroidUiNode(it) }
    }

    override fun currentActiveRoot(): UiNode? = service?.rootInActiveWindow?.let(::AndroidUiNode)

    /**
     * 检测企微是否在前台（2026-11-04 所有者安全指令）：**只检测不操作**——
     * 禁止对企微主动拉起/高频操作。企微须由用户手动打开到前台，
     * 驱动只在企微已前台时才执行 UI 操作。不在前台→如实 false。
     */
    override fun ensureTargetForeground(): Boolean {
        val s = service ?: run {
            lastForegroundFailure = "无障碍服务未连接"
            return false
        }
        if (hasTargetRoot()) return true
        lastForegroundFailure = "企微不在前台——请手动将企微切到前台后再下发指令（自动拉起已禁用）"
        return false
    }

    /**
     * 目标**前台**判定（会话 10 系列收口）：只认活动窗口——服务 windows 列表
     * 包含**后台**企微窗（会话 10d 实证：后台窗命中导致误判前台 → 对后台窗
     * 点击无效 → 首发群头超时）。活动窗=rootInActiveWindow 包名命中或 windows
     * 中 isActive 的企微窗；后台企微窗不算（detect-only：须用户手动切前台）。
     */
    private fun hasTargetRoot(): Boolean {
        val s = service ?: return false
        if (s.rootInActiveWindow?.packageName == WETARGET_PACKAGE) return true
        return s.windows?.any { it.isActive && it.root?.packageName == WETARGET_PACKAGE } == true
    }

    /** 最近一次 ensureTargetForeground 失败原因（执行报告 errorReason 透传）。 */
    private var lastForegroundFailure: String? = null

    override val lastTargetForegroundFailure: String?
        get() = lastForegroundFailure

    override fun click(node: UiNode): Boolean =
        ops()?.click(node) is cn.worktool.open.core.accessibility.ops.OpResult.Ok

    override fun inputText(node: UiNode, text: String): Boolean =
        ops()?.inputText(node, text) is cn.worktool.open.core.accessibility.ops.OpResult.Ok

    override fun scroll(node: UiNode, direction: ScrollDirection): Boolean =
        ops()?.scroll(node, direction) is cn.worktool.open.core.accessibility.ops.OpResult.Ok

    override fun goBack(): Boolean =
        service?.performGlobalAction(AccessibilityServiceHelper.GLOBAL_ACTION_BACK) == true

    override fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun nowMillis(): Long = System.currentTimeMillis()
}

/** 框架常量隔离（AccessibilityService.GLOBAL_ACTION_BACK；防直接依赖 android 类阻塞 JVM 测试引用本文件符号表）。 */
internal object AccessibilityServiceHelper {
    const val GLOBAL_ACTION_BACK: Int = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
}

/** 企微目标包名（前台检测用，集中一处防散落；自动拉起已移除——44a16bb detect-only）。 */
internal const val WETARGET_PACKAGE: String = "com.tencent.wework"
