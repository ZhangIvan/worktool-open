package cn.worktool.open.app

import cn.worktool.open.core.protocol.android.AndroidRecoveryHistoryReader.Entry
import org.junit.Assert.*
import org.junit.Test

class RecoveryHistoryControllerTest {
    private class Fixture : RecoveryHistorySource {
        override val partitionCount = 2
        var current = true
        var fail = false
        var reads = 0
        override fun isCurrent() = current
        override fun read(partition: Int, cursor: Any?): RecoveryHistoryPage {
            reads++
            if (fail) error("sensitive failure must not be shown")
            val offset = cursor as? Int ?: 0
            val end = minOf(offset + 25, 126)
            return RecoveryHistoryPage(partition, 2, 126,
                (offset until end).map { Entry("synthetic-$it", if (it == 125) "UNKNOWN" else "STARTED", null, false) },
                if (end < 126) end else null)
        }
    }
    private class Harness {
        val work = ArrayDeque<() -> Unit>()
        val delivery = ArrayDeque<() -> Unit>()
        val states = mutableListOf<RecoveryHistoryController.State>()
        val source = Fixture()
        val controller = RecoveryHistoryController({ work.add(it) }, { delivery.add(it) }, { states.add(it) })
        fun enter() = controller.enter(true, source)
        fun finish() { work.removeFirst()(); delivery.removeFirst()() }
        fun page() = (states.last() as RecoveryHistoryController.State.Ready).page
    }
    @Test fun defaultGateNeverReadsEvenWithSource() {
        val h = Harness(); h.controller.enter(installedSource = h.source)
        assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
        assertTrue(h.work.isEmpty()); assertEquals(0, h.source.reads)
    }
    @Test fun absentIdentityFailsClosed() {
        val h = Harness(); h.controller.enter(true)
        assertTrue(h.work.isEmpty()); assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
    }
    @Test fun olderUnknownBeyondOneHundredIsReachableWithoutMutation() {
        val h = Harness(); h.enter(); h.finish()
        assertEquals(126, h.page().matchingCount)
        repeat(5) { h.controller.next(); h.finish() }
        assertEquals("UNKNOWN", h.page().entries.single().storedState)
        assertNull(h.page().next)
        assertFalse(h.page().entries.single().resultReceiptAccepted)
    }
    @Test fun partitionsAreExplicitAndNavigationStartsAtFirstPage() {
        val h = Harness(); h.enter(); h.finish(); h.controller.partition(1); h.finish()
        assertEquals(1, h.page().partition); assertEquals(2, h.page().partitionCount)
        assertEquals("synthetic-0", h.page().entries.first().commandId)
    }
    @Test fun doubleNextDoesNotSkipPage() {
        val h = Harness(); h.enter(); h.finish(); h.controller.next(); h.controller.next()
        assertEquals(1, h.work.size); h.finish(); assertEquals("synthetic-25", h.page().entries.first().commandId)
    }
    @Test fun staleSuccessAfterRefreshIsIgnored() {
        val h = Harness(); h.enter(); h.work.removeFirst()(); h.controller.refresh()
        val before = h.states.size; h.delivery.removeFirst()(); assertEquals(before, h.states.size)
        h.finish(); assertEquals(25, h.page().entries.size)
    }
    @Test fun staleFailureAfterNewSourceIsIgnored() {
        val h = Harness(); h.source.fail = true; h.enter(); h.work.removeFirst()()
        h.source.fail = false; h.enter(); val before = h.states.size
        h.delivery.removeFirst()(); assertEquals(before, h.states.size); h.finish()
        assertTrue(h.states.last() is RecoveryHistoryController.State.Ready)
    }
    @Test fun leaveCancelsQueuedReadsAndDeliveries() {
        val h = Harness(); h.enter(); h.controller.leave(); h.work.removeFirst()()
        assertEquals(0, h.source.reads); assertTrue(h.delivery.isEmpty())
        h.enter(); h.work.removeFirst()(); h.controller.leave(); val before = h.states.size
        h.delivery.removeFirst()(); assertEquals(before, h.states.size)
    }
    @Test fun tokenOrServerOrPairOrGenerationChangeBeforeDeliveryFailsClosed() {
        val h = Harness(); h.enter(); h.work.removeFirst()(); h.source.current = false
        h.delivery.removeFirst()(); assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
        h.controller.next(); assertTrue(h.work.isEmpty())
    }
    @Test fun currentnessFailureClearsVisibleRows() {
        val h = Harness(); h.enter(); h.finish(); h.source.current = false; h.controller.checkCurrent()
        assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
    }
    @Test fun recreationDoesNotRetainEnablementOrRows() {
        val h = Harness(); h.enter(); h.finish(); h.controller.leave(); h.controller.enter()
        assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
    }
    @Test fun readFailureIsExplicitNotEmptyAndRedacted() {
        val h = Harness(); h.source.fail = true; h.enter(); h.finish()
        val state = h.states.last() as RecoveryHistoryController.State.Unavailable
        assertFalse(state.reason.contains("sensitive")); assertTrue(state.reason.contains("unavailable"))
    }
    @Test fun transientReadFailureCanRefreshInPlaceAndRetainsSelectedPartition() {
        val h = Harness(); h.enter(); h.finish(); h.controller.partition(1); h.finish()
        h.source.fail = true; h.controller.refresh(); h.finish()
        assertTrue(canRefreshRecovery(h.states.last()))
        assertTrue(h.work.isEmpty()) // No automatic retry.
        h.source.fail = false; h.controller.refresh(); h.finish()
        assertEquals(1, h.page().partition)
    }
    @Test fun explicitRetryRechecksIdentityAndCannotReadAfterRevocation() {
        val h = Harness(); h.source.fail = true; h.enter(); h.finish()
        h.source.current = false; h.controller.refresh()
        assertTrue(h.work.isEmpty())
        assertFalse(canRefreshRecovery(h.states.last()))
        assertTrue(h.states.last() is RecoveryHistoryController.State.Unavailable)
    }
}
