package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.InMemoryDeviceCredentialStore
import org.junit.Assert.*
import org.junit.Test

class CredentialRevocationOwnershipTest {
    private fun creds() = DeviceCredentials("synthetic", "01".repeat(32), 1,
        sessionId = "old", pairedSigningPublicKeyHex = "02".repeat(32))
    @Test fun delayedRevokeCannotClearCommittedNewPairingEvenSameTokenVersion() {
        val old = creds()
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, old)
        val new = old.copy(deviceTokenHex = "03".repeat(32), sessionId = "new")
        persistPairedCredentials(store, new)
        assertNull(CredentialCommitAuthority.clearIfMatches(store, old))
        assertEquals(new, store.load())
    }
    @Test fun delayedUiNoticeIsInvalidAfterPairingCommitBeforeRuntimeStart() {
        val old = creds()
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, old)
        val gate = SessionStartGate()
        val ticket = gate.request()!!
        gate.activate(ticket) {}
        val revoked = gate.retire(ticket) {}!!
        val revision = CredentialCommitAuthority.clearIfMatches(store, old)!!
        val notice = CredentialRevocationNotice { gate.valid(revoked) && CredentialCommitAuthority.revision() == revision }
        assertTrue(notice.isCurrent())
        persistPairedCredentials(store, old.copy(deviceTokenHex = "04".repeat(32)))
        assertFalse(notice.isCurrent())
        assertNotNull(store.load())
    }
    @Test fun originalIdentityClearsButRepeatedRevocationCannotClearAnythingElse() {
        val old = creds()
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, old)
        assertNotNull(CredentialCommitAuthority.clearIfMatches(store, old))
        assertNull(store.load())
        assertNull(CredentialCommitAuthority.clearIfMatches(store, old))
    }
}
