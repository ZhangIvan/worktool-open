/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.app.CAPTURE_WINDOW_LIMIT
import cn.worktool.open.app.WindowCaptureContext
import cn.worktool.open.app.WindowCaptureReads
import cn.worktool.open.app.WindowCaptureSource
import cn.worktool.open.app.hasValidWindowIds
import cn.worktool.open.feature.executor.runtime.QueryWindowFacts
import cn.worktool.open.feature.executor.runtime.QueryWindowPolicy

private data class LabCaptureEndpoint<R>(
    val root: R,
    val windowId: Int,
    val context: WindowCaptureContext,
)

/** The receiver uses this to withhold the entire snapshot unless both endpoints agree. */
internal fun <W : Any, R : Any> captureLabStructure(
    source: WindowCaptureSource<W, R>,
    budget: () -> Unit,
    ambiguous: (List<W>, Int, WindowCaptureReads<W, R>) -> StructureProbeRejected,
    snapshot: (R, Int, () -> Unit) -> String,
): String = WindowCaptureReads(source, budget, { throw StructureProbeRejected("SERVICE_CHANGED") }).use { reads ->
    val before = labCaptureEndpoint(reads, ambiguous)
    val structure = reads.read { snapshot(before.root, before.windowId, reads::checkpoint) }
    val after = labCaptureEndpoint(reads, ambiguous)
    if (!before.context.agreesWith(after.context)) throw StructureProbeRejected("WINDOW_CHANGED")
    reads.checkpoint()
    structure
}

private fun <W : Any, R : Any> labCaptureEndpoint(
    reads: WindowCaptureReads<W, R>,
    ambiguous: (List<W>, Int, WindowCaptureReads<W, R>) -> StructureProbeRejected,
): LabCaptureEndpoint<R> {
    val windows = reads.windows()
    if (windows.size > CAPTURE_WINDOW_LIMIT) throw StructureProbeRejected("WINDOW_LIMIT")
    val types = windows.map(reads::type)
    val applicationCount = types.count { it == AccessibilityWindowInfo.TYPE_APPLICATION }
    // 2026-11-26：不再要求「恰好一个应用窗口」。企微 5.0.13 右缘常驻一个侧边栏折叠把手——
    // 企微自己的、非激活非获焦的小应用窗口（110×259 @[970,445]），旧规则在真机上恒判
    // APPLICATION_WINDOW_AMBIGUOUS（11-16 与 11-26 两次实证，结构取证因此停滞十天）。
    // 改为与生产采集同口径（app/QueryWindowObservationSource.kt queryWindowEndpoint）：
    // 只要求唯一「激活且获焦」的窗口是企微的应用窗口、活动根与所选根都属企微——即下方
    // 六道检查；非获焦的其它应用窗口不参与取证，也不会被遍历到（遍历从活动根开始，
    // 且逐节点校验 windowId）。一个应用窗口都没有才立即判歧义。
    if (applicationCount == 0) throw ambiguous(windows, applicationCount, reads)

    val flags = windows.map(reads::flags)
    val foreground = flags.indices.filter { flags[it].active || flags[it].focused }
    val selected = foreground.singleOrNull() ?: throw StructureProbeRejected("FOREGROUND_AMBIGUOUS")
    val selectedFlags = flags[selected]
    if (!selectedFlags.active || !selectedFlags.focused || types[selected] != AccessibilityWindowInfo.TYPE_APPLICATION) {
        throw StructureProbeRejected("FOREGROUND_INVALID")
    }

    val active = reads.activeRoot() ?: throw StructureProbeRejected("ACTIVE_ROOT_MISSING")
    val activeMetadata = reads.rootFacts(active)
    if (activeMetadata.packageName != LabStructureProbeCore.PACKAGE) throw StructureProbeRejected("FOREIGN_FOREGROUND")
    val metadata = windows.mapIndexed { index, window ->
        reads.facts(window, flags[index], types[index], reads.id(window))
    }
    if (!metadata.hasValidWindowIds()) throw StructureProbeRejected("WINDOW_POLICY_REJECTED")

    val id = metadata[selected].id
    val root = reads.root(windows[selected]) ?: throw StructureProbeRejected("WINDOW_ROOT_MISSING")
    val rootMetadata = reads.rootFacts(root)
    val facts = QueryWindowFacts(true, activeMetadata.windowId, foreground.size,
        selectedFlags.active, selectedFlags.focused, true, id, true,
        rootMetadata.packageName == LabStructureProbeCore.PACKAGE, rootMetadata.windowId)
    if (QueryWindowPolicy.rejection(facts) != null) throw StructureProbeRejected("WINDOW_POLICY_REJECTED")
    return LabCaptureEndpoint(root, id, WindowCaptureContext(reads.serviceIdentity, metadata, activeMetadata, id, rootMetadata))
}
