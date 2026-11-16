package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection
import java.io.Closeable

internal interface MessageCaptureWindowLease : Closeable {
    val initialRoot: UiNode
    fun confirmRoot(): UiNode
    fun checkpoint()
}

internal fun <W : Any, R : Any> createRuntimeCaptureConsumer(
    profile: CaptureProfileRegistry.ActiveCaptureProfile?,
    clock: () -> Long,
    installedVersion: () -> TargetAppVersion?,
    authorized: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean,
    windowSource: WindowCaptureSource<W, R>,
    asNode: (R) -> UiNode,
    bindingCurrent: () -> Boolean,
    generation: () -> Long?,
    admit: (Long, WeworkMessageBean) -> Boolean,
    execute: (() -> Unit) -> Unit,
    monotonicClock: () -> Long = System::nanoTime,
): ContinuousMessageCollection {
    val extractor = profile?.extractor(clock, installedVersion, authorized) { eventWindowId ->
        openMessageCaptureWindow(windowSource, asNode, bindingCurrent, eventWindowId, monotonicClock)
    }
    return ContinuousMessageCollection(
        extractor = extractor,
        generation = { if (bindingCurrent()) generation() else null },
        admit = { observed, bean -> bindingCurrent() && admit(observed, bean) },
        execute = execute,
    )
}

internal fun <W : Any, R : Any> openMessageCaptureWindow(
    source: WindowCaptureSource<W, R>,
    asNode: (R) -> UiNode,
    bindingCurrent: () -> Boolean,
    expectedWindowId: Int,
    clock: () -> Long,
): MessageCaptureWindowLease? {
    if (expectedWindowId < 0 || !bindingCurrent()) return null
    val started = clock()
    val reads = WindowCaptureReads(source, {
        if (!bindingCurrent()) throw QueryWindowRejected(QueryWindowRejection.EXECUTION_INVALID)
        if (clock() - started !in 0L..WINDOW_OBSERVATION_BUDGET_NANOS) {
            throw QueryWindowRejected(QueryWindowRejection.WINDOW_OBSERVATION_BUDGET)
        }
    }, { throw QueryWindowRejected(QueryWindowRejection.WINDOW_CONTEXT_CHANGED) })
    try {
        val before = queryWindowEndpoint(reads)
        if (before.windowId != expectedWindowId) throw QueryWindowRejected(QueryWindowRejection.WINDOW_ID_MISMATCH)
        val root = selectQueryWindowRoot(reads, before, asNode)
        return object : MessageCaptureWindowLease {
            @Volatile private var closed = false
            private var confirmationAttempted = false

            override val initialRoot: UiNode = CaptureReadNode(root, ::checkpoint)

            override fun checkpoint() {
                if (closed) throw QueryWindowRejected(QueryWindowRejection.EXECUTION_CLOSED)
                reads.checkpoint()
            }

            override fun confirmRoot(): UiNode {
                check(!confirmationAttempted)
                confirmationAttempted = true
                checkpoint()
                val after = queryWindowEndpoint(reads)
                if (!before.context.agreesWith(after.context)) {
                    throw QueryWindowRejected(QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
                }
                return CaptureReadNode(selectQueryWindowRoot(reads, after, asNode), ::checkpoint)
            }

            override fun close() {
                if (closed) return
                closed = true
                reads.close()
            }
        }
    } catch (failure: Throwable) {
        reads.close()
        throw failure
    }
}

/** Preserve the reader's existing tree API and bounds while checking the lease around each read. */
private class CaptureReadNode(
    private val node: UiNode,
    private val checkpoint: () -> Unit,
) : UiNode {
    private inline fun <T> read(value: () -> T): T {
        checkpoint()
        val result = value()
        checkpoint()
        return result
    }

    override val packageName get() = read { node.packageName }
    override val windowId get() = read { node.windowId }
    override val isVisibleToUser get() = read { node.isVisibleToUser }
    override val isEnabled get() = read { node.isEnabled }
    override val text get() = read { node.text }
    override val contentDescription get() = read { node.contentDescription }
    override val viewIdResourceName get() = read { node.viewIdResourceName }
    override val className get() = read { node.className }
    override val isClickable get() = read { node.isClickable }
    override val isScrollable get() = read { node.isScrollable }
    override val isEditable get() = read { node.isEditable }
    override val childCount get() = read { node.childCount }
    override val bounds get() = read { node.bounds }
    override val parent get() = read { node.parent }?.let { CaptureReadNode(it, checkpoint) }
    override fun childAt(index: Int): UiNode? = read { node.childAt(index) }?.let { CaptureReadNode(it, checkpoint) }
    override fun performAction(action: Int, textArgument: String?): Boolean = false
}
