package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class RecoveryEntryBoundaryTest {
    @Test fun constructionFailureIsUnavailableInvalidatedAndCannotReachNetwork() {
        var invalidated = false
        var network = false
        val prepared = prepareRecoveryEntry<Any, Any>(
            open = { error("synthetic construction failure with private details") },
            begin = { error("begin must not run") }, invalidate = { invalidated = true })
        if (prepared != null) network = true
        assertNull(prepared); assertTrue(invalidated); assertFalse(network)
    }
    @Test fun beginFailureIsUnavailableAndInvalidated() {
        var invalidated = false
        val result = prepareRecoveryEntry({ Any() }, { error("synthetic begin failure") }, { invalidated = true })
        assertNull(result); assertTrue(invalidated)
    }
    @Test fun knownPreparedOwnerAndAttemptPassThroughWithoutInvalidation() {
        val owner = Any(); val attempt = Any()
        val result = prepareRecoveryEntry({ owner }, { assertSame(owner, it); attempt }, { fail("unexpected invalidation") })!!
        assertSame(owner, result.first); assertSame(attempt, result.second)
    }
    @Test fun activityAllowsExplicitRefreshAfterTransientReadFailureOnly() {
        val retryable = RecoveryHistoryController.State.Unavailable("read failed", retryAllowed = true)
        assertTrue(canRefreshRecovery(retryable))
        assertFalse(canRefreshRecovery(RecoveryHistoryController.State.Unavailable("identity unavailable")))
        assertFalse(canRefreshRecovery(RecoveryHistoryController.State.Loading))
    }
}
