package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection

/** Final root binding after QueryWindowPolicy checks active/focused ownership.
 * No alternate-window selection: matching content, package or geometry is not authority.
 */
internal object MainRootSelection {
    data class Candidate(val ordinal: Int, val root: UiNode?, val windowId: Int,
        val application: Boolean, val targetOwner: Boolean)
    data class Choice(val root: UiNode, val windowId: Int, val changedRoot: Boolean = false,
        val summary: String? = null)
    fun select(active: UiNode, activeWindowId: Int, candidates: List<Candidate>): Choice {
        val bound = candidates.singleOrNull { it.windowId == activeWindowId }
            ?: throw QueryWindowRejected(QueryWindowRejection.WINDOW_ID_MISMATCH)
        if (activeWindowId < 0 || active.windowId != activeWindowId ||
            bound.root?.windowId != activeWindowId)
            throw QueryWindowRejected(QueryWindowRejection.WINDOW_ID_MISMATCH)
        if (!bound.application || !bound.targetOwner ||
            active.packageName != "com.tencent.wework" || bound.root?.packageName != "com.tencent.wework")
            throw QueryWindowRejected(QueryWindowRejection.WINDOW_ROOT_PACKAGE_MISMATCH)
        return Choice(active, activeWindowId)
    }
}
