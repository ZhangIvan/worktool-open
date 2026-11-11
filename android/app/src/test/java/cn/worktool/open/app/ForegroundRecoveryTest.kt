package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class ForegroundRecoveryTest {
    @Test fun explicitStopRejectsStickyRecoveryButPendingOrRunningAreRetained() {
        val gate=SessionStartGate()
        gate.cancel();gate.endStop()
        var stopped=0
        assertFalse(ForegroundRecovery.start({}, {gate.request(restore=true)!=null || gate.pending()}, {stopped++}, {error("not promotion failure")}))
        assertEquals(1,stopped)
        assertNotNull(gate.request()) // deliberate local retry, not service automatic restore
        assertTrue(ForegroundRecovery.start({}, {gate.request(restore=true)!=null || gate.pending()}, {error("pending must survive")}, {error("failure")}))
        assertTrue(ForegroundRecovery.start({}, {true}, {error("running must survive")}, {error("failure")}))
    }
    @Test fun platformPromotionFailureNeverStartsRecoveryAndStopsEvenIfReportingFails() {
        var stopped=0;var failed=0;var recovered=0
        assertFalse(ForegroundRecovery.start({throw SecurityException("synthetic")}, {recovered++;true}, {stopped++}, {failed++;error("report failure")}))
        assertEquals(0,recovered);assertEquals(1,stopped);assertEquals(1,failed)
    }
    @Test fun preparationExceptionDoesNotBecomeSticky() {
        var stopped=0;var failed=0
        assertFalse(ForegroundRecovery.start({}, {error("preparation")}, {stopped++}, {failed++}))
        assertEquals(1,stopped);assertEquals(1,failed)
    }
}
