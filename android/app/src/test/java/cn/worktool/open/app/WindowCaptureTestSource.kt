package cn.worktool.open.app

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode

internal data class TestCaptureWindow(
    val id: Int = 7,
    val type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
    val active: Boolean = true,
    val focused: Boolean = true,
    val layer: Int = 0,
    val bounds: NodeRect = NodeRect(0, 0, 1080, 2400),
)

internal class TestCaptureRoot(
    override val windowId: Int,
    override val packageName: String? = WETARGET_PACKAGE,
    private val marker: String = "active",
    private val action: () -> Boolean = { false },
) : UiNode {
    var textReads = 0
    var childReads = 0
    var actionReads = 0
    var released = 0
    override val text: String
        get() {
            check(released == 0)
            textReads++
            return marker
        }
    override val contentDescription: String? = null
    override val viewIdResourceName: String? = null
    override val className = "android.widget.FrameLayout"
    override val isClickable = true
    override val isScrollable = false
    override val isEditable = false
    override val isVisibleToUser = true
    override val isEnabled = true
    override val childCount = 0
    override val bounds = NodeRect(0, 0, 1080, 2400)
    override val parent: UiNode? = null
    override fun childAt(index: Int): UiNode? {
        childReads++
        return null
    }
    override fun performAction(action: Int, textArgument: String?): Boolean {
        check(released == 0)
        actionReads++
        return this.action()
    }
}

internal class TestWindowCaptureSource : WindowCaptureSource<TestCaptureWindow, TestCaptureRoot> {
    override val serviceIdentity = Any()
    var currentService: Any = serviceIdentity
    var windowsNow = listOf(TestCaptureWindow())
    var windowReads = 0
    var geometryReads = 0
    var activeReads = 0
    var selectedReads = 0
    var metadataReads = 0
    var clock = 0L
    val acquired = mutableListOf<TestCaptureRoot>()
    val selectedWindows = mutableListOf<Int>()
    var beforeWindows: (Int) -> Unit = {}
    var afterRootAcquire: () -> Unit = {}
    var onGeometry: () -> Unit = {}
    var onAction: () -> Boolean = { false }
    var active: (Int) -> TestCaptureRoot? = {
        TestCaptureRoot(windowsNow.first().id, action = { onAction() })
    }
    var selected: (TestCaptureWindow, Int) -> TestCaptureRoot? = { window, _ ->
        TestCaptureRoot(window.id, marker = "selected")
    }

    override fun isCurrentService(): Boolean = currentService === serviceIdentity
    override fun windows(): List<TestCaptureWindow> {
        beforeWindows(++windowReads)
        return windowsNow
    }
    override fun flags(window: TestCaptureWindow) = CaptureWindowFlags(window.active, window.focused)
    override fun type(window: TestCaptureWindow) = window.type
    override fun id(window: TestCaptureWindow) = window.id
    override fun geometry(window: TestCaptureWindow): CaptureWindowGeometry {
        geometryReads++
        onGeometry()
        return CaptureWindowGeometry(window.layer, window.bounds)
    }
    override fun activeRoot(): TestCaptureRoot? = active(++activeReads)?.also { acquired.add(it) }
    override fun root(window: TestCaptureWindow): TestCaptureRoot? {
        check(window.active && window.focused)
        selectedWindows.add(window.id)
        val result = selected(window, ++selectedReads)
        if (result != null) acquired.add(result)
        afterRootAcquire()
        return result
    }
    override fun rootFacts(root: TestCaptureRoot): CaptureRootFacts {
        check(root.released == 0)
        metadataReads++
        return CaptureRootFacts(root.windowId, root.packageName)
    }
    override fun releaseRoot(root: TestCaptureRoot) {
        root.released++
    }
}
