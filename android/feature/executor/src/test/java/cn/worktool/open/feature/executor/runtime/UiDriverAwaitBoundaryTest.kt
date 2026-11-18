package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.commands.CommonSteps
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.fakeNode
import org.junit.Assert.*
import org.junit.Test

/** Synthetic clock/interruption contracts; no device or selector calibration. */
class UiDriverAwaitBoundaryTest {
    private class Probe : UiDriver by FakeUiDriver() {
        var clock = 0L
        var reads = 0
        var sleeps = 0
        var clicks = 0
        var frozen = false
        var interruptOnSleep = false
        var readyAfterSleep = false
        val node = fakeNode(text = "Synthetic group", resId = "com.tencent.wework:id/o6j")
        override fun nowMillis() = clock
        override fun currentRoot(): UiNode? { reads++; return if (readyAfterSleep && sleeps == 0) null else node }
        override fun sleep(ms: Long) {
            sleeps++
            check(sleeps <= 8) { "bounded sentinel: old waiter failed to stop" }
            if (!frozen) clock += ms
            if (interruptOnSleep) Thread.currentThread().interrupt()
        }
        override fun click(node: UiNode): Boolean { clicks++; return true }
        override fun awaitNode(timeoutMs: Long, pollIntervalMs: Long, what: String,
            condition: (UiNode) -> UiNode?): UiNode? = super<UiDriver>.awaitNode(timeoutMs, pollIntervalMs, what, condition)
    }
    @Test fun frozenClockHasFiniteReadBudget() {
        val p = Probe().apply { frozen = true }
        assertNull(p.awaitNode(300, 100, "synthetic") { null })
        assertEquals(3, p.sleeps)
        assertEquals(4, p.reads)
    }
    @Test fun backwardClockStillHasFiniteReadBudget() {
        val p = object : UiDriver by Probe() {
            var reads = 0
            var sleeps = 0
            override fun nowMillis() = -(reads++).toLong()
            override fun currentRoot(): UiNode? = null
            override fun sleep(ms: Long) { check(++sleeps <= 3) }
            override fun awaitNode(timeoutMs: Long, pollIntervalMs: Long, what: String,
                condition: (UiNode) -> UiNode?): UiNode? = super<UiDriver>.awaitNode(timeoutMs, pollIntervalMs, what, condition)
        }
        assertNull(p.awaitNode(300, 100, "synthetic") { it })
        assertEquals(3, p.sleeps)
    }
    @Test fun positiveWaitRejectsZeroPollBeforeReading() {
        val p = Probe()
        assertThrows(IllegalArgumentException::class.java) { p.awaitNode(300, 0, "synthetic") { null } }
        assertEquals(0, p.reads)
    }
    @Test fun throwingSleepRestoresFlagAndPropagatesSameException() {
        val expected = InterruptedException("synthetic sleep")
        val p = object : UiDriver by Probe() {
            override fun currentRoot(): UiNode? = null
            override fun sleep(ms: Long) { throw expected }
            override fun awaitNode(timeoutMs: Long, pollIntervalMs: Long, what: String,
                condition: (UiNode) -> UiNode?): UiNode? = super<UiDriver>.awaitNode(timeoutMs, pollIntervalMs, what, condition)
        }
        try {
            assertSame(expected, assertThrows(InterruptedException::class.java) { p.awaitNode(300, 100, "synthetic") { it } })
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
    @Test fun nonInterruptConditionExceptionIsNotConvertedToTimeout() {
        val p = Probe()
        val expected = IllegalStateException("synthetic fault")
        assertSame(expected, assertThrows(IllegalStateException::class.java) { p.awaitNode(300, 100, "synthetic") { throw expected } })
        assertEquals(0, p.sleeps)
    }
    @Test fun deadlineAdditionOverflowDoesNotTimeoutImmediately() {
        val p = Probe().apply { clock = Long.MAX_VALUE - 50; frozen = true }
        assertNull(p.awaitNode(300, 100, "synthetic") { null })
        assertEquals(3, p.sleeps)
    }
    @Test fun normalTimeoutAndImmediateHitRemainUnchanged() {
        val p = Probe()
        assertNull(p.awaitNode(300, 100, "synthetic") { null })
        assertEquals(3, p.sleeps)
        assertEquals(4, p.reads)
        assertSame(p.node, p.awaitNode(0, 100, "synthetic") { it })
    }
    @Test fun preInterruptedThreadDoesNotReadAndPreservesFlag() {
        val p = Probe()
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { p.awaitNode(300, 100, "synthetic") { it } }
            assertEquals(0, p.reads)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
    @Test fun conditionInterruptionCannotReturnMatchedNode() {
        val p = Probe()
        try {
            assertThrows(InterruptedException::class.java) { p.awaitNode(300, 100, "synthetic") { Thread.currentThread().interrupt(); it } }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
    @Test fun productionGroupSettingsStepCannotClickAfterInterruptedWait() {
        val p = Probe().apply { readyAfterSleep = true; interruptOnSleep = true }
        try {
            assertThrows(InterruptedException::class.java) {
                CommonSteps.openGroupSettings(WeworkScreenRules(), StepTimeouts(300, 100)).action(p)
            }
            assertEquals("cancelled wait must not lead to a settings click", 0, p.clicks)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
}
