package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class GuidePairingRouteTest {
    @Test fun absentAndLoadedIdentityKeepDistinctDestinations() {
        assertFalse(GuidePairingRoute.read({null},{false to 1L},{1L}).paired)
        val paired=GuidePairingRoute.read({"wss://example.test"},{true to 1L},{1L})
        assertTrue(paired.paired);assertTrue(paired.current("wss://example.test",1L))
        assertFalse(paired.current("wss://other.test",1L));assertFalse(paired.current("wss://example.test",2L))
    }
    @Test fun unreadableIdentityOrMissingEndpointCannotRouteToPairing() {
        assertTrue(runCatching {GuidePairingRoute.read({"wss://example.test"},{error("unreadable")},{1L})}.isFailure)
        assertTrue(runCatching {GuidePairingRoute.read({null},{true to 1L},{1L})}.isFailure)
        assertTrue(runCatching {GuidePairingRoute.read({"invalid"},{true to 1L},{1L})}.isFailure)
    }
    @Test fun concurrentIdentityOrEndpointChangeRejectsRead() {
        var endpoint="wss://example.test"
        assertTrue(runCatching {GuidePairingRoute.read({endpoint},{endpoint="wss://other.test";true to 1L},{1L})}.isFailure)
        assertTrue(runCatching {GuidePairingRoute.read({endpoint},{true to 1L},{2L})}.isFailure)
    }
}
