package cn.worktool.open.app

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.feature.executor.runtime.*

/** Best effort on rejection only. Never read window roots, titles, text or arbitrary package names. */
internal fun windowRejectionInventory(windows: List<AccessibilityWindowInfo>, owner: ActiveWindowOwner,
    activeId: Int?, budget: () -> Unit = {}, triggerApplications: Int? = null): QueryWindowInventory {
    val entries = mutableListOf<WindowInventoryEntry>()
    for (window in windows.take(QueryWindowInventory.LIMIT)) {
        budget()
        val entry = try { WindowInventoryEntry(window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
            window.isActive, window.isFocused, activeId != null && activeId >= 0 && window.id == activeId) }
            catch (_: Exception) { break }
        entries.add(entry)
    }
    return QueryWindowInventory.summarize(windows.size, entries, owner, triggerApplications)
}
