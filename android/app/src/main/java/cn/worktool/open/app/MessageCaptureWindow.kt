package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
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
    openAttempt: (Long, MessageCaptureApproval, MessageCalibrationIdentity) -> CaptureObservationAttempt?,
    windowSource: WindowCaptureSource<W, R>,
    asNode: (R) -> UiNode,
    bindingCurrent: () -> Boolean,
    generation: () -> Long?,
    execute: (() -> Unit) -> Unit,
    monotonicClock: () -> Long = System::nanoTime,
): ContinuousMessageCollection {
    val skip = CaptureSkipReason()
    // 只看窗口元数据（不读节点）：事件所属窗口必须是唯一的前台窗口且激活+获焦+应用类型——与
    // queryWindowEndpoint 的选窗规则同口径。任何读失败都按「不是」处理（保守）。
    val eventWindowActive: (Int) -> String? = { id -> eventWindowCheck(windowSource, id) }
    val extractor = profile?.extractor(clock, installedVersion, authorized, openAttempt, capture = { eventWindowId ->
        openMessageCaptureWindow(windowSource, asNode, bindingCurrent, eventWindowId, monotonicClock)
    }, reject = { reason -> skip.set(reason) }, eventWindowActive = eventWindowActive)
    return ContinuousMessageCollection(
        extractor = extractor,
        generation = { if (bindingCurrent()) generation() else null },
        execute = execute,
        skipReason = skip,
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

/**
 * 只看窗口元数据（不读节点）：返回 null = 事件所属窗口就是当前唯一前台窗口（激活+获焦+应用类型，
 * 与 queryWindowEndpoint 的选窗规则同口径）；否则给出简短原因（窗口 id/激活/获焦/类型，不含任何内容）。
 * 任何读失败都按「不是」处理（保守）。真机上据此判断「会话窗口自己的事件到底来没来、来的时候前台是谁」。
 */
internal fun <W : Any, R : Any> eventWindowCheck(source: WindowCaptureSource<W, R>, id: Int): String? = runCatching {
    if (!source.isCurrentService()) return@runCatching "service-not-current"
    val wins = source.windows()
    fun describe(w: W) = "${source.id(w)}" + (if (source.flags(w).active) "a+" else "a-") +
        (if (source.flags(w).focused) "f+" else "f-") + "t${source.type(w)}"
    val all = wins.joinToString(",", prefix = "[", postfix = "]") { describe(it) }
    val foreground = wins.filter { source.flags(it).let { f -> f.active || f.focused } }
    val selected = foreground.singleOrNull()
    when {
        wins.size > CAPTURE_WINDOW_LIMIT -> "windows=${wins.size} > $CAPTURE_WINDOW_LIMIT"
        selected == null -> "foreground=${foreground.size} wins=$all"
        source.id(selected) != id -> "evt-window=$id active=${describe(selected)} wins=$all"
        !(source.flags(selected).active && source.flags(selected).focused) -> "evt-window=$id flags=${describe(selected)} wins=$all"
        source.type(selected) != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "evt-window=$id type=${source.type(selected)} wins=$all"
        else -> null
    }
}.getOrElse { "window-metadata-read-failed: ${it.javaClass.simpleName}" }
