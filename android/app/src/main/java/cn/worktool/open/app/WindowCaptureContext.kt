/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.tree.NodeRect
import java.io.Closeable
import java.util.Collections
import java.util.IdentityHashMap

internal data class CaptureWindowFlags(val active: Boolean, val focused: Boolean)
internal data class CaptureWindowGeometry(val layer: Int, val bounds: NodeRect)
internal data class CaptureWindowFacts(
    val id: Int,
    val type: Int,
    val flags: CaptureWindowFlags,
    val geometry: CaptureWindowGeometry,
)
internal data class CaptureRootFacts(val windowId: Int, val packageName: String?)

internal const val CAPTURE_WINDOW_LIMIT = 32

/** Private, value-only endpoints. Equality detects observed drift, including unrelated window
 * metadata changes. Android cannot rule out changes that revert between these observations. */
internal class WindowCaptureContext(
    private val service: Any,
    windows: List<CaptureWindowFacts>,
    private val active: CaptureRootFacts,
    private val selectedWindowId: Int,
    private val selectedRoot: CaptureRootFacts,
) {
    private val windows = windows.sortedBy { it.id }

    fun agreesWith(other: WindowCaptureContext): Boolean =
        service === other.service && windows == other.windows && active == other.active &&
            selectedWindowId == other.selectedWindowId && selectedRoot == other.selectedRoot
}

/** Scoped platform reads, with the same entry points available to offline adapter tests. */
internal interface WindowCaptureSource<W : Any, R : Any> {
    val serviceIdentity: Any
    fun isCurrentService(): Boolean
    fun windows(): List<W>
    fun flags(window: W): CaptureWindowFlags
    fun type(window: W): Int
    fun id(window: W): Int
    fun geometry(window: W): CaptureWindowGeometry
    fun activeRoot(): R?
    fun root(window: W): R?
    fun rootFacts(root: R): CaptureRootFacts
    fun releaseRoot(root: R)
}

internal class AndroidWindowCaptureSource(
    private val service: WorkToolAccessibilityService,
) : WindowCaptureSource<AccessibilityWindowInfo, AccessibilityNodeInfo> {
    override val serviceIdentity: Any get() = service
    override fun isCurrentService(): Boolean = WorkToolAccessibilityService.instance === service
    override fun windows(): List<AccessibilityWindowInfo> = service.windows.orEmpty()
    override fun flags(window: AccessibilityWindowInfo) = CaptureWindowFlags(window.isActive, window.isFocused)
    override fun type(window: AccessibilityWindowInfo): Int = window.type
    override fun id(window: AccessibilityWindowInfo): Int = window.id
    override fun geometry(window: AccessibilityWindowInfo): CaptureWindowGeometry {
        val bounds = Rect()
        window.getBoundsInScreen(bounds)
        return CaptureWindowGeometry(window.layer, NodeRect(bounds.left, bounds.top, bounds.right, bounds.bottom))
    }

    override fun activeRoot(): AccessibilityNodeInfo? = service.rootInActiveWindow
    override fun root(window: AccessibilityWindowInfo): AccessibilityNodeInfo? = window.root
    override fun rootFacts(root: AccessibilityNodeInfo) = CaptureRootFacts(root.windowId, root.packageName?.toString())

    @Suppress("DEPRECATION")
    override fun releaseRoot(root: AccessibilityNodeInfo) = root.recycle()
}

/** Owns the acquired root handles for one observation, including those acquired just before a
 * budget or service failure. The production guard takes ownership of its one returned root. */
internal class WindowCaptureReads<W : Any, R : Any>(
    private val source: WindowCaptureSource<W, R>,
    private val budget: () -> Unit,
    private val serviceChanged: () -> Nothing,
) : Closeable {
    private val roots = Collections.newSetFromMap(IdentityHashMap<R, Boolean>())
    val serviceIdentity: Any get() = source.serviceIdentity

    fun checkpoint() {
        budget()
        if (!source.isCurrentService()) serviceChanged()
    }

    fun <T> read(block: () -> T): T {
        checkpoint()
        val result = block()
        checkpoint()
        return result
    }

    fun windows(): List<W> = read {
        val windows = source.windows()
        if (windows.size <= CAPTURE_WINDOW_LIMIT) windows.toList() else windows
    }
    fun flags(window: W): CaptureWindowFlags = read { source.flags(window) }
    fun type(window: W): Int = read { source.type(window) }
    fun id(window: W): Int = read { source.id(window) }

    fun facts(window: W, flags: CaptureWindowFlags, type: Int, id: Int): CaptureWindowFacts =
        CaptureWindowFacts(id, type, flags, read { source.geometry(window) })

    fun activeRoot(): R? = read { source.activeRoot()?.also { roots.add(it) } }
    fun root(window: W): R? = read { source.root(window)?.also { roots.add(it) } }
    fun rootFacts(root: R): CaptureRootFacts = read { source.rootFacts(root) }

    fun keep(root: R) { roots.remove(root) }

    override fun close() {
        for (root in roots) runCatching { source.releaseRoot(root) }
        roots.clear()
    }
}

internal fun List<CaptureWindowFacts>.hasValidWindowIds(): Boolean =
    all { it.id >= 0 } && map { it.id }.toSet().size == size
