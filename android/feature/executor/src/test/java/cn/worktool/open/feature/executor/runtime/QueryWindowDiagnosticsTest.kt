package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.fakeNode
import org.junit.Assert.*
import org.junit.Test

class QueryWindowDiagnosticsTest {
    private val good = QueryWindowFacts(true, 1, 1, true, true, true, 1, true, true, 1)
    @Test fun inventoryDoesNotTurnExtraApplicationsIntoTrustedOwners() {
        val entries=listOf(WindowInventoryEntry(true,true,true,true), WindowInventoryEntry(true,false,false,false))
        val inventory=QueryWindowInventory.summarize(2,entries,ActiveWindowOwner.TARGET, triggerApplications=0)
        assertTrue(inventory.diagnostic().contains("application=2"))
        assertTrue(inventory.diagnostic().contains("phase=POST_REJECTION;triggerApplications=0"))
        assertTrue(inventory.diagnostic().contains("foreground=1"))
        assertTrue(inventory.diagnostic().contains("otherOwners=UNKNOWN"))
        assertTrue(QueryWindowInventory.summarize(33,List(32){entries[0]},ActiveWindowOwner.UNKNOWN).diagnostic().contains("complete=false"))
        assertTrue(QueryWindowInventory.summarize(2,emptyList(),ActiveWindowOwner.UNKNOWN).diagnostic().contains("sampled=0;complete=false"))
    }
    @Test fun rejectionInventorySurvivesProductionFailureAndDoesNotRetry() {
        val inventory=QueryWindowInventory.summarize(0,emptyList(),ActiveWindowOwner.MISSING)
        var reads=0
        val guard=QueryWindowGuard(FakeUiDriver(), {reads++;throw QueryWindowRejected(QueryWindowRejection.NO_FOREGROUND_WINDOW,inventory)}, {error("no action")})
        assertFalse(guard.ensureTargetForeground())
        assertTrue(guard.lastTargetForegroundFailure!!.contains(inventory.diagnostic()))
        assertFalse(guard.ensureTargetForeground());assertEquals(1,reads)
        assertEquals(QueryWindowRejection.NO_FOREGROUND_WINDOW,guard.firstRejection)
    }
    @Test fun everyPolicyRejectionIsFixedAndValidSnapshotPasses() {
        assertNull(QueryWindowPolicy.rejection(good))
        val cases = listOf(
            good.copy(activePackageMatches=false) to QueryWindowRejection.ACTIVE_PACKAGE_MISMATCH,
            good.copy(activeWindowId=-1) to QueryWindowRejection.ACTIVE_WINDOW_ID_UNKNOWN,
            good.copy(candidateCount=0) to QueryWindowRejection.NO_FOREGROUND_WINDOW,
            good.copy(candidateCount=2) to QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS,
            good.copy(active=false) to QueryWindowRejection.WINDOW_NOT_ACTIVE,
            good.copy(focused=false) to QueryWindowRejection.WINDOW_NOT_FOCUSED,
            good.copy(application=false) to QueryWindowRejection.WINDOW_NOT_APPLICATION,
            good.copy(windowId=2) to QueryWindowRejection.WINDOW_ID_MISMATCH,
            good.copy(rootPresent=false) to QueryWindowRejection.WINDOW_ROOT_MISSING,
            good.copy(rootPackageMatches=false) to QueryWindowRejection.WINDOW_ROOT_PACKAGE_MISMATCH,
            good.copy(rootWindowId=2) to QueryWindowRejection.WINDOW_ROOT_ID_MISMATCH,
        )
        cases.forEach { (facts,reason) -> assertEquals(reason, QueryWindowPolicy.rejection(facts)) }
    }
    @Test fun firstRefusalLatchesAndExecutionScopesAreIsolated() {
        var observations=0
        val guard=QueryWindowGuard(FakeUiDriver(), { observations++;throw QueryWindowRejected(QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS) }, { error("must not back") })
        assertFalse(guard.ensureTargetForeground())
        assertEquals("Query active window or node is no longer trusted [query_window_v1:MULTIPLE_FOREGROUND_WINDOWS]",guard.lastTargetForegroundFailure)
        guard.close()
        runCatching { guard.currentRoot() }
        assertEquals(1,observations)
        assertEquals(QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS,guard.firstRejection)
        val next=QueryWindowGuard(FakeUiDriver(), { QueryWindowObservation(fakeNode(),1) },{false})
        assertTrue(next.ensureTargetForeground());assertNull(next.firstRejection)
    }
    @Test fun adapterReasonsAndReadExceptionsNeverExposeExceptionText() {
        for(reason in listOf(QueryWindowRejection.SERVICE_UNAVAILABLE,QueryWindowRejection.ACTIVE_ROOT_MISSING,
            QueryWindowRejection.ACTIVE_ROOT_READ_FAILED,QueryWindowRejection.WINDOWS_READ_FAILED,
            QueryWindowRejection.WINDOW_METADATA_READ_FAILED,QueryWindowRejection.WINDOW_ROOT_READ_FAILED)) {
            val guard=QueryWindowGuard(FakeUiDriver(),{throw QueryWindowRejected(reason)},{false})
            assertFalse(guard.ensureTargetForeground());assertEquals("Query active window or node is no longer trusted [query_window_v1:${reason.name}]",guard.rejectionDiagnostic)
        }
        val guard=QueryWindowGuard(FakeUiDriver(),{error("PRIVATE_EXCEPTION_PACKAGE_TOKEN")},{false})
        assertFalse(guard.ensureTargetForeground())
        assertEquals("Query active window or node is no longer trusted [query_window_v1:OBSERVATION_READ_FAILED]",guard.rejectionDiagnostic)
    }
    @Test fun changedStageAndInvalidExecutionAreDistinctAndDoNotAct() {
        var window=1;var actions=0
        val guard=QueryWindowGuard(FakeUiDriver(),{QueryWindowObservation(fakeNode(),window)},{actions++;true})
        guard.verifyWindow();window=2
        runCatching {guard.goBack()}
        assertEquals(QueryWindowRejection.STAGE_WINDOW_CHANGED,guard.firstRejection);assertEquals(0,actions)
        var observations=0
        val invalid=QueryWindowGuard(FakeUiDriver(),{observations++;null},{false})
        invalid.bindExecutionValidity {false}
        assertFalse(invalid.ensureTargetForeground());assertEquals(0,observations)
        assertEquals(QueryWindowRejection.EXECUTION_INVALID,invalid.firstRejection)
    }
}
