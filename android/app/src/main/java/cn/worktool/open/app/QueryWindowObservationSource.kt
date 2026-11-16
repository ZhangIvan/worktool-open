/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.ActiveWindowOwner
import cn.worktool.open.feature.executor.runtime.QueryWindowFacts
import cn.worktool.open.feature.executor.runtime.QueryWindowInventory
import cn.worktool.open.feature.executor.runtime.QueryWindowObservation
import cn.worktool.open.feature.executor.runtime.QueryWindowPolicy
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection

internal const val WINDOW_OBSERVATION_BUDGET_NANOS = 2_000_000_000L

internal fun <W : Any, R : Any> observeQueryWindow(
    source: WindowCaptureSource<W, R>,
    asNode: (R) -> UiNode,
    clock: () -> Long,
    inventory: (List<W>, ActiveWindowOwner, Int, () -> Unit) -> QueryWindowInventory?,
): QueryWindowObservation {
    val started = clock()
    WindowCaptureReads(source, {
        if (clock() - started !in 0L..WINDOW_OBSERVATION_BUDGET_NANOS) {
            throw QueryWindowRejected(QueryWindowRejection.WINDOW_OBSERVATION_BUDGET)
        }
    }, { throw QueryWindowRejected(QueryWindowRejection.WINDOW_CONTEXT_CHANGED) }).use { reads ->
        val before = queryWindowEndpoint(reads, inventory)
        val after = queryWindowEndpoint(reads, inventory)
        if (!before.context.agreesWith(after.context)) {
            throw QueryWindowRejected(QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
        }
        val root = selectQueryWindowRoot(reads, after, asNode)
        reads.keep(after.active)
        return QueryWindowObservation(root, after.windowId)
    }
}

internal data class QueryWindowEndpoint<R>(
    val context: WindowCaptureContext,
    val active: R,
    val selected: R,
    val windowId: Int,
)

internal fun <W : Any, R : Any> selectQueryWindowRoot(
    reads: WindowCaptureReads<W, R>,
    observed: QueryWindowEndpoint<R>,
    asNode: (R) -> UiNode,
): UiNode = reads.read {
    MainRootSelection.select(asNode(observed.active), observed.windowId,
        listOf(MainRootSelection.Candidate(0, asNode(observed.selected), observed.windowId,
            application = true, targetOwner = true))).root
}

internal fun <W : Any, R : Any> queryWindowEndpoint(
    reads: WindowCaptureReads<W, R>,
    inventory: (List<W>, ActiveWindowOwner, Int, () -> Unit) -> QueryWindowInventory? = { _, _, _, _ -> null },
): QueryWindowEndpoint<R> {
    val active = queryRead(QueryWindowRejection.ACTIVE_ROOT_READ_FAILED) { reads.activeRoot() }
        ?: throw QueryWindowRejected(QueryWindowRejection.ACTIVE_ROOT_MISSING)
    val activeMetadata = queryRead(QueryWindowRejection.ACTIVE_ROOT_READ_FAILED) { reads.rootFacts(active) }
    val activeMatches = activeMetadata.packageName == WETARGET_PACKAGE
    val windows = queryRead(QueryWindowRejection.WINDOWS_READ_FAILED) { reads.windows() }

    fun refuse(reason: QueryWindowRejection): Nothing {
        val diagnostic = runCatching {
            inventory(windows, if (activeMatches) ActiveWindowOwner.TARGET else ActiveWindowOwner.UNKNOWN,
                activeMetadata.windowId, reads::checkpoint)
        }.getOrNull()
        throw QueryWindowRejected(reason, diagnostic)
    }

    if (windows.size > CAPTURE_WINDOW_LIMIT) refuse(QueryWindowRejection.WINDOW_METADATA_READ_FAILED)
    val flags = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) { windows.map(reads::flags) }
    val foreground = flags.indices.filter { flags[it].active || flags[it].focused }
    val selectedIndex = foreground.singleOrNull()
    val selectedFlags = selectedIndex?.let(flags::get)
    val preliminary = QueryWindowFacts(activeMatches, activeMetadata.windowId,
        foreground.size, selectedFlags?.active == true, selectedFlags?.focused == true,
        true, activeMetadata.windowId, false, false, null)
    QueryWindowPolicy.rejection(preliminary)?.takeUnless { it == QueryWindowRejection.WINDOW_ROOT_MISSING }
        ?.let { refuse(it) }

    val selectedWindow = windows[checkNotNull(selectedIndex)]
    val (type, id) = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) {
        reads.type(selectedWindow) to reads.id(selectedWindow)
    }
    val initial = preliminary.copy(application = type == AccessibilityWindowInfo.TYPE_APPLICATION, windowId = id)
    QueryWindowPolicy.rejection(initial)?.takeUnless { it == QueryWindowRejection.WINDOW_ROOT_MISSING }
        ?.let { refuse(it) }

    val metadata = queryRead(QueryWindowRejection.WINDOW_METADATA_READ_FAILED) {
        windows.mapIndexed { index, window ->
            if (index == selectedIndex) reads.facts(window, flags[index], type, id)
            else reads.facts(window, flags[index], reads.type(window), reads.id(window))
        }
    }
    if (!metadata.hasValidWindowIds()) refuse(QueryWindowRejection.WINDOW_METADATA_READ_FAILED)

    val selected = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) { reads.root(selectedWindow) }
        ?: refuse(QueryWindowRejection.WINDOW_ROOT_MISSING)
    val root = queryRead(QueryWindowRejection.WINDOW_ROOT_READ_FAILED) { reads.rootFacts(selected) }
    QueryWindowPolicy.rejection(initial.copy(rootPresent = true,
        rootPackageMatches = root.packageName == WETARGET_PACKAGE, rootWindowId = root.windowId))
        ?.let { refuse(it) }

    return QueryWindowEndpoint(WindowCaptureContext(reads.serviceIdentity, metadata, activeMetadata, id, root),
        active, selected, id)
}

private inline fun <T> queryRead(reason: QueryWindowRejection, block: () -> T): T = try {
    block()
} catch (failure: QueryWindowRejected) {
    throw failure
} catch (_: Exception) {
    throw QueryWindowRejected(reason)
}
