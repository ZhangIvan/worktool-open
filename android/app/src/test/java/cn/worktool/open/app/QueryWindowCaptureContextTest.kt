package cn.worktool.open.app

import android.view.accessibility.AccessibilityWindowInfo
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.feature.executor.runtime.QueryWindowGuard
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection
import org.junit.Assert.*
import org.junit.Test

class QueryWindowCaptureContextTest {
    private val foreground = TestCaptureWindow()
    private val extra = TestCaptureWindow(id = 19, active = false, focused = false, layer = 7)

    private fun TestWindowCaptureSource.guard(back: () -> Boolean = { false }): QueryWindowGuard =
        AccessibilityUiDriver().openQueryWindowDriver(source = { this }, asNode = { it },
            clock = { clock }, back = back)

    private fun refusal(source: TestWindowCaptureSource, reason: QueryWindowRejection) {
        var backs = 0
        val guard = source.guard { backs++; true }
        assertFalse(guard.ensureTargetForeground())
        assertEquals(reason, guard.firstRejection)
        val counts = listOf(source.windowReads, source.activeReads, source.selectedReads)
        assertThrows(IllegalStateException::class.java) { guard.currentRoot() }
        assertThrows(IllegalStateException::class.java) { guard.goBack() }
        assertEquals(counts, listOf(source.windowReads, source.activeReads, source.selectedReads))
        assertEquals(0, backs)
        assertTrue(source.acquired.all { it.textReads == 0 && it.childReads == 0 && it.actionReads == 0 && it.released == 1 })
    }

    @Test fun reorderedWindowSetAndStableInactiveApplicationPreserveActiveRoot() {
        val source = TestWindowCaptureSource().apply {
            windowsNow = listOf(foreground, extra)
            active = { TestCaptureRoot(foreground.id) }
            beforeWindows = { if (it % 2 == 0) windowsNow = windowsNow.reversed() }
        }
        val guard = source.guard()
        val root = guard.currentRoot()
        assertEquals(2, source.windowReads)
        assertEquals(4, source.geometryReads)
        assertEquals(2, source.activeReads)
        assertEquals(listOf(7, 7), source.selectedWindows)
        assertEquals(listOf(1, 1, 0, 1), source.acquired.map { it.released })
        assertEquals(listOf(0, 0, 1, 0), source.acquired.map { it.textReads })
        assertEquals("active", root.text)
        assertEquals(4, source.windowReads)
    }

    @Test fun sameIdGeometryAndLayerDriftIsRejectedBeforeTreeRead() {
        for (changed in listOf(extra.copy(layer = 8), extra.copy(bounds = NodeRect(1, 2, 3, 4)),
            extra.copy(type = AccessibilityWindowInfo.TYPE_SYSTEM), extra.copy(id = 20))) {
            val source = TestWindowCaptureSource().apply {
                windowsNow = listOf(foreground, extra)
                beforeWindows = { if (it == 2) windowsNow = listOf(foreground, changed) }
            }
            refusal(source, QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
            assertEquals(2, source.windowReads)
            assertEquals(4, source.geometryReads)
            assertEquals(listOf(7, 7), source.selectedWindows)
            val diagnostic = source.guard()
            assertTrue(diagnostic.ensureTargetForeground()) // a fresh execution may start from still-stable new metadata
        }
    }

    @Test fun additionAndRemovalAreDetectedAndNewForegroundUsesExistingPolicy() {
        for (initiallyExtra in listOf(false, true)) {
            val source = TestWindowCaptureSource().apply {
                windowsNow = if (initiallyExtra) listOf(foreground, extra) else listOf(foreground)
                beforeWindows = {
                    if (it == 2) windowsNow = if (initiallyExtra) listOf(foreground) else listOf(foreground, extra)
                }
            }
            refusal(source, QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
            assertEquals(2, source.windowReads)
            assertEquals(3, source.geometryReads)
        }

        for (newForeground in listOf(extra.copy(active = true), extra.copy(focused = true))) {
            val source = TestWindowCaptureSource().apply {
                windowsNow = listOf(foreground, extra)
                beforeWindows = { if (it == 2) windowsNow = listOf(foreground, newForeground) }
            }
            refusal(source, QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS)
            assertEquals(listOf(7), source.selectedWindows)
        }
    }

    @Test fun secondRootMustStillMatchActiveAndSelectedFacts() {
        TestWindowCaptureSource().apply {
            active = { read -> TestCaptureRoot(7, if (read == 2) "private.other.package" else WETARGET_PACKAGE) }
            refusal(this, QueryWindowRejection.ACTIVE_PACKAGE_MISMATCH)
            assertEquals(1, selectedReads)
        }
        TestWindowCaptureSource().apply {
            active = { read -> TestCaptureRoot(if (read == 2) 8 else 7) }
            refusal(this, QueryWindowRejection.WINDOW_ID_MISMATCH)
            assertEquals(1, selectedReads)
        }
        for ((root, reason) in listOf(
            TestCaptureRoot(7, "private.other.package") to QueryWindowRejection.WINDOW_ROOT_PACKAGE_MISMATCH,
            TestCaptureRoot(8) to QueryWindowRejection.WINDOW_ROOT_ID_MISMATCH,
            null to QueryWindowRejection.WINDOW_ROOT_MISSING,
        )) {
            val source = TestWindowCaptureSource().apply {
                selected = { window, read -> if (read == 2) root else TestCaptureRoot(window.id) }
            }
            refusal(source, reason)
            assertEquals(2, source.selectedReads)
        }
        TestWindowCaptureSource().apply {
            active = { null }
            refusal(this, QueryWindowRejection.ACTIVE_ROOT_MISSING)
            assertEquals(0, windowReads)
        }
    }

    @Test fun invalidIdsMetadataFailureAndOversizeStopBeforeAnySelectedRootRead() {
        for (invalid in listOf(extra.copy(id = -1), extra.copy(id = foreground.id))) {
            val source = TestWindowCaptureSource().apply { windowsNow = listOf(foreground, invalid) }
            refusal(source, QueryWindowRejection.WINDOW_METADATA_READ_FAILED)
            assertEquals(0, source.selectedReads)
        }
        TestWindowCaptureSource().apply {
            onGeometry = { error("private.exception.1234") }
            val guard = guard()
            assertFalse(guard.ensureTargetForeground())
            assertEquals(QueryWindowRejection.WINDOW_METADATA_READ_FAILED, guard.firstRejection)
            assertFalse(guard.lastTargetForegroundFailure.contains("private.exception"))
            assertEquals(0, selectedReads)
        }
        TestWindowCaptureSource().apply {
            windowsNow = listOf(foreground) + (100..131).map { extra.copy(id = it) }
            refusal(this, QueryWindowRejection.WINDOW_METADATA_READ_FAILED)
            assertEquals(0, geometryReads)
            assertEquals(0, selectedReads)
        }
    }

    @Test fun serviceReplacementOrBudgetExpiryReleasesJustAcquiredHandleAndStops() {
        TestWindowCaptureSource().apply {
            afterRootAcquire = { currentService = Any() }
            refusal(this, QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
            assertEquals(1, windowReads)
            assertEquals(1, metadataReads)
        }
        TestWindowCaptureSource().apply {
            afterRootAcquire = { clock = 2_000_000_001L }
            refusal(this, QueryWindowRejection.WINDOW_OBSERVATION_BUDGET)
            assertEquals(1, windowReads)
            assertEquals(1, metadataReads)
        }
        TestWindowCaptureSource().apply {
            onGeometry = { clock = 2_000_000_001L }
            refusal(this, QueryWindowRejection.WINDOW_OBSERVATION_BUDGET)
            assertEquals(0, selectedReads)
        }
    }

    @Test fun aliasedRootHandlesAreReleasedAtMostOnce() {
        val shared = TestCaptureRoot(7)
        val source = TestWindowCaptureSource().apply {
            active = { shared }
            selected = { _, _ -> shared }
            beforeWindows = { if (it == 2) windowsNow = listOf(foreground.copy(layer = 1)) }
        }
        val guard = source.guard()
        assertFalse(guard.ensureTargetForeground())
        assertEquals(QueryWindowRejection.WINDOW_CONTEXT_CHANGED, guard.firstRejection)
        assertEquals(1, shared.released)
    }

    @Test fun aliasedActiveAndSelectedHandleIsRetainedOnSuccess() {
        val shared = TestCaptureRoot(7)
        val source = TestWindowCaptureSource().apply {
            active = { shared }
            selected = { _, _ -> shared }
        }
        assertEquals("active", source.guard().currentRoot().text)
        assertEquals(0, shared.released)
        assertEquals(4, source.windowReads)
    }

    @Test fun captureContextOwnsItsWindowValues() {
        val service = Any()
        val facts = CaptureWindowFacts(7, AccessibilityWindowInfo.TYPE_APPLICATION,
            CaptureWindowFlags(true, true), CaptureWindowGeometry(0, NodeRect(0, 0, 100, 100)))
        val mutableWindows = mutableListOf(facts)
        val root = CaptureRootFacts(7, WETARGET_PACKAGE)
        val captured = WindowCaptureContext(service, mutableWindows, root, 7, root)
        mutableWindows.clear()
        assertTrue(captured.agreesWith(WindowCaptureContext(service, listOf(facts), root, 7, root)))
        assertFalse(captured.agreesWith(WindowCaptureContext(service, mutableWindows, root, 7, root)))
    }

    @Test fun navigationCanEstablishFreshStageWhileUnannouncedIdChangeRefuses() {
        val source = TestWindowCaptureSource()
        source.onAction = { source.windowsNow = listOf(TestCaptureWindow(id = 9)); true }
        val guard = source.guard { source.windowsNow = listOf(foreground); true }
        assertTrue(guard.click(guard.currentRoot()))
        assertEquals(9, guard.currentRoot().windowId)
        assertTrue(guard.goBack())
        assertEquals(7, guard.currentRoot().windowId)
        source.windowsNow = listOf(TestCaptureWindow(id = 11))
        assertFalse(guard.ensureTargetForeground())
        assertEquals(QueryWindowRejection.STAGE_WINDOW_CHANGED, guard.firstRejection)
        assertEquals(1, source.acquired.sumOf { it.actionReads })
    }
}
