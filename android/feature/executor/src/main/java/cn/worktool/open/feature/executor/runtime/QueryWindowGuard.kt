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
class QueryWindowRejected : IllegalStateException("Query active window or node is no longer trusted")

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
    private var stageWindow: Int? = null
    private var lastRoot: GuardedNode? = null
    private var profileNavigation = false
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
        if (Thread.currentThread().isInterrupted) reject()
        safely { timing.sleep(800) }
        if (Thread.currentThread().isInterrupted) reject()
    }

    fun close() { closed = true }
    fun verifyWindow() { observation() }

    private inline fun <T> safely(block: () -> T): T = try { block() }
        catch (_: Exception) { reject() }

    private fun reject(): Nothing {
        rejected = true
        throw QueryWindowRejected()
    }

    private fun observation(): QueryWindowObservation {
        if (closed || rejected || !executionValid()) reject()
        val found = try { observe() } catch (_: Exception) { reject() } ?: reject()
        if (stageWindow != null && stageWindow != found.windowId) reject()
        stageWindow = found.windowId
        return found
    }

    override fun ensureTargetForeground(): Boolean = try {
        observation()
        true
    } catch (_: QueryWindowRejected) { false }

    override val lastTargetForegroundFailure: String = "Query requires an unambiguous active application window"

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
            if (observed.windowId != acquiredWindow) reject()
            var node = observed.root
            if (stamp(node) != ancestry[0]) reject()
            for ((depth, index) in path.withIndex()) {
                node = node.childAt(index) ?: reject()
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
            if (path.size >= 128) reject()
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
        val guarded = node as? GuardedNode ?: reject()
        if (guarded.owner !== this) reject()
        val current = guarded.fresh()
        if (current.isVisibleToUser != true || current.isEnabled != true) reject()
        val navigation = action == NodeAction.CLICK
        if (action !in listOf(NodeAction.CLICK, NodeAction.SCROLL_FORWARD,
                NodeAction.SCROLL_BACKWARD, NodeAction.SET_TEXT)) reject()
        // Node action only: no screen coordinates, clipboard writes, or paste fallback.
        if (profileNavigation && Thread.currentThread().isInterrupted) reject()
        val accepted = safely { current.performAction(action, text) }
        if (accepted && navigation) {
            stageWindow = null
            lastRoot = null
            settleNavigation()
        }
        observation() // Refusal/foreign/null after an action is not a normal list-end false.
        accepted
    }

    override fun click(node: UiNode): Boolean = act(node, NodeAction.CLICK)
    override fun longClick(node: UiNode): Boolean = reject()
    override fun inputText(node: UiNode, text: String): Boolean =
        if (text.isEmpty()) false else act(node, NodeAction.SET_TEXT, text)
    override fun scroll(node: UiNode, direction: ScrollDirection): Boolean = act(node,
        if (direction == ScrollDirection.FORWARD) NodeAction.SCROLL_FORWARD else NodeAction.SCROLL_BACKWARD)

    override fun goBack(): Boolean {
        // If a plan inspected a page, do not apply back to a different page observed in its place.
        lastRoot?.fresh() ?: observation()
        if (profileNavigation && Thread.currentThread().isInterrupted) reject()
        val accepted = safely { back() }
        if (accepted) { stageWindow = null; lastRoot = null; settleNavigation() }
        observation()
        return accepted
    }

    override fun sleep(ms: Long) = timing.sleep(ms)
    override fun nowMillis(): Long = timing.nowMillis()
}
