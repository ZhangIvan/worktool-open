package cn.worktool.open.app.lab

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.app.TestCaptureRoot
import cn.worktool.open.app.TestCaptureWindow
import cn.worktool.open.app.TestWindowCaptureSource
import cn.worktool.open.core.accessibility.tree.NodeRect
import org.junit.Assert.*
import org.junit.Test

class LabStructureCaptureWindowTest {
    private val main = TestCaptureWindow()
    private val extra = TestCaptureWindow(id = 23, type = AccessibilityWindowInfo.TYPE_SYSTEM,
        active = false, focused = false, layer = 1)

    private class Node(
        override val windowId: Int,
        override val packageName: String?,
        private val leaf: Boolean = false,
        private val onChild: () -> Unit,
    ) : StructureProbeNode {
        override val className = "android.widget.FrameLayout"
        override val resourceId: String? = null
        override val bounds = listOf(0, 0, 40, 60)
        override val childCount = if (leaf) 0 else 1
        override val clickable = false
        override val checked = false
        override val editable = false
        override val textLength = 4
        override fun child(index: Int): StructureProbeNode {
            onChild()
            return Node(windowId, packageName, leaf = true, onChild = onChild)
        }
    }

    private class Attempt(val source: TestWindowCaptureSource = TestWindowCaptureSource()) {
        var captures = 0
        var children = 0
        var ambiguousCount: Int? = null

        fun capture(): String = captureLabStructure(source, budget = {
            if (source.clock > 2000) throw StructureProbeRejected("TIMEOUT")
        }, ambiguous = { _, count, _ ->
            ambiguousCount = count
            StructureProbeRejected("APPLICATION_WINDOW_AMBIGUOUS")
        }, snapshot = { root, id, check ->
            captures++
            assertEquals(0, root.released)
            LabStructureProbeCore.snapshot(Node(id, root.packageName) { children++ }, id,
                clock = { source.clock }, current = { check(); true }, started = 0)
        })

        fun reject(reason: String) {
            val error = assertThrows(StructureProbeRejected::class.java) { capture() }
            assertEquals(reason, error.code)
            assertTrue(source.acquired.all { it.released == 1 })
        }
    }

    @Test fun stableOrderedValuesRenderOnceAndReleaseBothEndpointRoots() {
        val attempt = Attempt(TestWindowCaptureSource().apply {
            windowsNow = listOf(main, extra)
            active = { TestCaptureRoot(main.id) }
            beforeWindows = { if (it == 2) windowsNow = windowsNow.reversed() }
        })
        assertEquals(2, attempt.capture().lineSequence().count { it.isNotEmpty() })
        assertEquals(1, attempt.captures)
        assertEquals(1, attempt.children)
        assertEquals(2, attempt.source.windowReads)
        assertEquals(4, attempt.source.geometryReads)
        assertEquals(listOf(7, 7), attempt.source.selectedWindows)
        assertEquals(listOf(1, 1, 1, 1), attempt.source.acquired.map { it.released })
    }

    @Test fun sameIdLayerAndBoundsDriftWithholdsEntireStructure() {
        for (second in listOf(listOf(main.copy(layer = 5), extra),
            listOf(main, extra.copy(bounds = NodeRect(1, 2, 4, 8))), listOf(main))) {
            val attempt = Attempt(TestWindowCaptureSource().apply {
                windowsNow = listOf(main, extra)
                beforeWindows = { if (it == 2) windowsNow = second }
            })
            attempt.reject("WINDOW_CHANGED")
            assertEquals(1, attempt.captures)
            assertEquals(1, attempt.children)
            assertEquals(2, attempt.source.windowReads)
            assertEquals(listOf(7, 7), attempt.source.selectedWindows)
        }
    }

    @Test fun secondApplicationStillRefusesBeforeRootsOrTree() {
        val attempt = Attempt(TestWindowCaptureSource().apply {
            windowsNow = listOf(main, extra.copy(type = AccessibilityWindowInfo.TYPE_APPLICATION))
        })
        attempt.reject("APPLICATION_WINDOW_AMBIGUOUS")
        assertEquals(2, attempt.ambiguousCount)
        assertEquals(1, attempt.source.windowReads)
        assertEquals(0, attempt.source.activeReads + attempt.source.selectedReads)
        assertEquals(0, attempt.captures + attempt.children)
    }

    @Test fun changedRootsAndMissingOrInvalidFirstEvidenceCannotProduceStructure() {
        val source = TestWindowCaptureSource().apply {
            selected = { window, count -> TestCaptureRoot(window.id, if (count == 2) null else LabStructureProbeCore.PACKAGE) }
        }
        Attempt(source).reject("WINDOW_POLICY_REJECTED")
        val missing = Attempt(TestWindowCaptureSource().apply { selected = { _, _ -> null } })
        missing.reject("WINDOW_ROOT_MISSING")
        assertEquals(0, missing.captures + missing.children)
        val duplicate = Attempt(TestWindowCaptureSource().apply { windowsNow = listOf(main, extra.copy(id = main.id)) })
        duplicate.reject("WINDOW_POLICY_REJECTED")
        assertEquals(0, duplicate.source.selectedReads)
        assertEquals(0, duplicate.captures + duplicate.children)
    }

    @Test fun oversizedWindowEnumerationStopsBeforeMetadataRootsOrTree() {
        val attempt = Attempt(TestWindowCaptureSource().apply {
            windowsNow = listOf(main) + (100..131).map { extra.copy(id = it) }
        })
        attempt.reject("WINDOW_LIMIT")
        assertEquals(1, attempt.source.windowReads)
        assertEquals(0, attempt.source.geometryReads)
        assertEquals(0, attempt.source.activeReads + attempt.source.selectedReads)
        assertEquals(0, attempt.captures + attempt.children)
    }

    @Test fun budgetAndServiceInstanceAreCheckedAroundRootReads() {
        val expired = Attempt(TestWindowCaptureSource().apply { onGeometry = { clock = 2001 } })
        expired.reject("TIMEOUT")
        assertEquals(0, expired.source.selectedReads)
        assertEquals(0, expired.captures + expired.children)

        val replaced = Attempt(TestWindowCaptureSource().apply { afterRootAcquire = { currentService = Any() } })
        replaced.reject("SERVICE_CHANGED")
        assertEquals(1, replaced.source.windowReads)
        assertEquals(1, replaced.source.metadataReads)
        assertEquals(0, replaced.captures + replaced.children)
    }
}
