package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.tree.NodeAction
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode

/** Android adapters implement this capability; synthetic/other drivers retain their own contract. */
interface QueryWindowDriverFactory {
    fun openQueryWindowDriver(): QueryWindowGuard
}

/** The adapter must supply one unambiguous, active, focused application window, without fallback. */
data class QueryWindowObservation(val root: UiNode, val windowId: Int)

/** No page text, names, coordinates, or platform exception details may escape this failure. */
class QueryWindowRejected(val reason: QueryWindowRejection = QueryWindowRejection.OBSERVATION_UNAVAILABLE, val inventory: QueryWindowInventory? = null) : IllegalStateException("Query active window or node is no longer trusted")

/**
 * Per-execution observation guard for six read queries, not an OS/UI lock or account proof.
 * A node is a path through an observed tree, never a reusable raw Android action handle.
 * Each property/action reacquires that path and compares ancestor descriptions. These comparisons
 * reject changed evidence, but cannot distinguish two semantically different, identical trees.
 * No polling or business retry occurs here. Navigation click/back may establish a new window;
 * reads, input, and scrolling must remain in the current window stage.
 */
class QueryWindowGuard(
    private val timing: UiDriver,
    private val observe: () -> QueryWindowObservation?,
    private val back: () -> Boolean,
) : UiDriver {
    private var closed = false
    private var rejected = false
    var firstRejection: QueryWindowRejection? = null
        private set
    private var firstInventory: QueryWindowInventory? = null
    val rejectionDiagnostic: String? get() = firstRejection?.let { "Query active window or node is no longer trusted [query_window_v1:${it.name}]" + (firstInventory?.let { facts -> " [${facts.diagnostic()}]" } ?: "") }
    private var stageWindow: Int? = null
    private var lastRoot: GuardedNode? = null
    private var profileNavigation = false
    private var minimumActionSpacing = false
    private var attemptedAction = false

    /** 508 only: delay between actual attempts, independent of wall-clock jumps or polling time. */
    internal fun prepareMinimumActionSpacing(): QueryWindowGuard {
        check(!closed && !rejected && stageWindow == null && lastRoot == null)
        minimumActionSpacing = true
        return this
    }
    private fun beforeAction() {
        if (!minimumActionSpacing) return
        if (Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
        if (attemptedAction) safely(QueryWindowRejection.NAVIGATION_WAIT_FAILED) { timing.sleep(800L) } // 508 最小动作间隔（既有契约）
        if (Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
        // Callers reacquire the window and node after this delay, before any actual action.
        attemptedAction = true
    }
    private var executionValid: () -> Boolean = { true }

    internal fun bindExecutionValidity(valid: () -> Boolean) { executionValid = valid }

    /** Only the 503 runner opts in, before its first observation. This moves the
     * existing post-navigation check after a fixed settling interval; it does not
     * retry observations or accept a missing/foreign/ambiguous window. */
    internal fun prepareProfileNavigation(): QueryWindowGuard {
        check(!closed && !rejected && stageWindow == null && lastRoot == null)
        profileNavigation = true
        return this
    }

    private fun settleNavigation() {
        if (!profileNavigation) return
        if (Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
        safely(QueryWindowRejection.NAVIGATION_WAIT_FAILED) { timing.sleep(navigationSettleMs ?: NAVIGATION_SETTLE_MS) }
        if (Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
    }

    private var navigationSettleMs: Long? = null

    /**
     * 按执行覆盖导航落定时长（同时开启 [prepareProfileNavigation] 的落定语义）。2026-12-02 真机（产品变体）：
     * 511 点日期格后头部与当日列表在默认 750ms 之后仍在刷新，双读观测夹在刷新中间即抛 WINDOW_CONTEXT_CHANGED
     * 黏性毒化整发（12-03/12-05 四发皆拒，当天格无刷新则过）；502/503 的 750ms 配速契约不动。须在首次观测前设置。
     */
    internal fun prepareNavigationSettle(ms: Long): QueryWindowGuard {
        check(!closed && !rejected && stageWindow == null && lastRoot == null)
        require(ms > 0) { "navigation settle must be positive" }
        profileNavigation = true
        navigationSettleMs = ms
        return this
    }

    fun close() { closed = true }
    fun verifyWindow() { observation() }

    private inline fun <T> safely(reason: QueryWindowRejection = QueryWindowRejection.NODE_READ_FAILED, block: () -> T): T = try { block() }
        catch (e: QueryWindowRejected) { reject(e.reason, e.inventory) }
        catch (_: Exception) { reject(reason) }

    private fun reject(reason: QueryWindowRejection = QueryWindowRejection.NODE_CHANGED, inventory: QueryWindowInventory? = null): Nothing {
        if (firstRejection == null) { firstRejection = reason; firstInventory = inventory }
        rejected = true
        throw QueryWindowRejected(firstRejection!!, firstInventory)
    }

    private fun observation(): QueryWindowObservation {
        if (rejected) reject(firstRejection!!)
        if (closed) reject(QueryWindowRejection.EXECUTION_CLOSED)
        if (!safely(QueryWindowRejection.EXECUTION_INVALID) { executionValid() }) reject(QueryWindowRejection.EXECUTION_INVALID)
        val found = safely(QueryWindowRejection.OBSERVATION_READ_FAILED) { observe() }
            ?: reject(QueryWindowRejection.OBSERVATION_UNAVAILABLE)
        if (stageWindow != null && stageWindow != found.windowId) reject(QueryWindowRejection.STAGE_WINDOW_CHANGED)
        stageWindow = found.windowId
        return found
    }

    override fun ensureTargetForeground(): Boolean = try {
        observation()
        true
    } catch (_: QueryWindowRejected) { false }

    override val lastTargetForegroundFailure: String get() = rejectionDiagnostic ?: "Query requires an unambiguous active application window"

    /** Local main-root selection diagnostic from the underlying adapter; never an ownership input. */
    override val mainRootSelectionDiagnostic: String? get() = timing.mainRootSelectionDiagnostic

    override fun currentRoot(): UiNode {
        val observed = observation()
        return GuardedNode(emptyList(), listOf(stamp(observed.root)), observed.windowId).also { lastRoot = it }
    }

    override fun currentActiveRoot(): UiNode = currentRoot()

    private data class Stamp(
        val text: String?, val description: String?, val id: String?, val cls: String?,
        val bounds: NodeRect, val clickable: Boolean, val scrollable: Boolean, val editable: Boolean,
        val children: Int,
    )

    private fun stamp(node: UiNode) = safely { Stamp(node.text, node.contentDescription,
        node.viewIdResourceName, node.className, node.bounds, node.isClickable,
        node.isScrollable, node.isEditable, node.childCount) }

    private inner class GuardedNode(val path: List<Int>, val ancestry: List<Stamp>, val acquiredWindow: Int) : UiNode {
        // Ownership is checked by reference as inner classes from different sessions have one type.
        val owner: QueryWindowGuard get() = this@QueryWindowGuard

        fun fresh(): UiNode = safely {
            val observed = observation()
            if (observed.windowId != acquiredWindow) reject(QueryWindowRejection.NODE_WINDOW_CHANGED)
            var node = observed.root
            if (stamp(node) != ancestry[0]) reject()
            for ((depth, index) in path.withIndex()) {
                node = node.childAt(index) ?: reject(QueryWindowRejection.NODE_MISSING)
                if (stamp(node) != ancestry[depth + 1]) reject()
            }
            node
        }

        override val packageName: String? get() = safely { fresh().packageName }
        override val windowId: Int? get() = safely { fresh().windowId }
        override val isVisibleToUser: Boolean? get() = safely { fresh().isVisibleToUser }
        override val isEnabled: Boolean? get() = safely { fresh().isEnabled }
        override val text: String? get() = safely { fresh().text }
        override val contentDescription: String? get() = safely { fresh().contentDescription }
        override val viewIdResourceName: String? get() = safely { fresh().viewIdResourceName }
        override val className: String? get() = safely { fresh().className }
        override val isClickable: Boolean get() = safely { fresh().isClickable }
        override val isScrollable: Boolean get() = safely { fresh().isScrollable }
        override val isEditable: Boolean get() = safely { fresh().isEditable }
        override val childCount: Int get() = safely { fresh().childCount }
        override val bounds: NodeRect get() = safely { fresh().bounds }
        override fun childAt(index: Int): UiNode? = safely {
            // A corrupt/cyclic framework tree must not turn path reacquisition into unbounded work.
            if (path.size >= 128) reject(QueryWindowRejection.NODE_DEPTH_EXCEEDED)
            val child = fresh().childAt(index) ?: return@safely null
            GuardedNode(path + index, ancestry + stamp(child), acquiredWindow)
        }
        override val parent: UiNode? get() {
            fresh()
            return if (path.isEmpty()) null else GuardedNode(path.dropLast(1), ancestry.dropLast(1), acquiredWindow)
        }
        override fun performAction(action: Int, textArgument: String?): Boolean =
            act(this, action, textArgument)
    }

    private fun act(node: UiNode, action: Int, text: String? = null): Boolean = safely {
        val guarded = node as? GuardedNode ?: reject(QueryWindowRejection.NODE_FOREIGN)
        if (guarded.owner !== this) reject(QueryWindowRejection.NODE_FOREIGN)
        beforeAction()
        val current = guarded.fresh()
        if (current.isVisibleToUser != true || current.isEnabled != true) reject(QueryWindowRejection.NODE_NOT_ACTIONABLE)
        val navigation = action == NodeAction.CLICK
        if (action !in listOf(NodeAction.CLICK, NodeAction.SCROLL_FORWARD,
                NodeAction.SCROLL_BACKWARD, NodeAction.SET_TEXT)) reject(QueryWindowRejection.ACTION_UNSUPPORTED)
        // Node action only: no screen coordinates, clipboard writes, or paste fallback.
        if (profileNavigation && Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
        val accepted = safely(QueryWindowRejection.ACTION_FAILED) { current.performAction(action, text) }
        if (accepted && navigation) {
            stageWindow = null
            lastRoot = null
            settleNavigation()
        }
        observation() // Refusal/foreign/null after an action is not a normal list-end false.
        accepted
    }

    override fun click(node: UiNode): Boolean {
        val guarded = node as? GuardedNode ?: reject(QueryWindowRejection.NODE_FOREIGN)
        if (guarded.owner !== this) reject(QueryWindowRejection.NODE_FOREIGN)
        // Resolve before the sole action. A rejected click must never trigger another click.
        var target: UiNode? = node
        var depth = 0
        while (target != null && depth <= 12) {
            if (target.isClickable) return act(target, NodeAction.CLICK)
            target = target.parent
            depth++
        }
        return false
    }
    override fun longClick(node: UiNode): Boolean = reject(QueryWindowRejection.ACTION_UNSUPPORTED)
    override fun inputText(node: UiNode, text: String): Boolean =
        if (text.isEmpty()) false else act(node, NodeAction.SET_TEXT, text)
    override fun scroll(node: UiNode, direction: ScrollDirection): Boolean = act(node,
        if (direction == ScrollDirection.FORWARD) NodeAction.SCROLL_FORWARD else NodeAction.SCROLL_BACKWARD)

    override fun goBack(): Boolean {
        beforeAction()
        // If a plan inspected a page, do not apply back to a different page observed in its place.
        lastRoot?.fresh() ?: observation()
        if (profileNavigation && Thread.currentThread().isInterrupted) reject(QueryWindowRejection.NAVIGATION_INTERRUPTED)
        val accepted = safely(QueryWindowRejection.ACTION_FAILED) { back() }
        if (accepted) { stageWindow = null; lastRoot = null; settleNavigation() }
        observation()
        return accepted
    }

    override fun sleep(ms: Long) = timing.sleep(ms)
    override fun nowMillis(): Long = timing.nowMillis()

    companion object {
        /** 导航后的落定等待（窗口切换动画期观测会以 WINDOW_* 拒绝整发）。502 的动作配速是 800+抖动，本值避开 800。 */
        const val NAVIGATION_SETTLE_MS = 750L

        /** 511 专用导航落定（日期格点击后头部/列表刷新长于默认；见 [prepareNavigationSettle]）。 */
        const val CALENDAR_NAVIGATION_SETTLE_MS = 3_000L
    }
}
