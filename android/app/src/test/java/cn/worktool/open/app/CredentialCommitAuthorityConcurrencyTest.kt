package cn.worktool.open.app
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.InMemoryDeviceCredentialStore
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CredentialCommitAuthorityConcurrencyTest {
    private fun credentials() = DeviceCredentials("synthetic", "01".repeat(32), 1,
        sessionId="old", pairedSigningPublicKeyHex="02".repeat(32))
    @Test fun committedReplacementRejectsOldRevisionBeforeActivation() {
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, credentials())
        val revision = CredentialCommitAuthority.snapshot(store).second
        persistPairedCredentials(store, credentials().copy(sessionId="new"))
        var activated = false
        try { CredentialCommitAuthority.withRevision(revision) { activated=true }; fail() }
        catch (_: IllegalStateException) { }
        assertFalse(activated)
    }
    @Test fun credentialCommitCannotInterleaveBetweenRevisionCheckAndLoopPublication() {
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, credentials())
        val revision = CredentialCommitAuthority.snapshot(store).second
        val inside = CountDownLatch(1); val release = CountDownLatch(1)
        val attempted = CountDownLatch(1); val committed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val activation = Thread {
            try { CredentialCommitAuthority.withRevision(revision) {
                inside.countDown(); check(release.await(2, TimeUnit.SECONDS))
                assertEquals("old", store.load()!!.sessionId)
            } } catch (t: Throwable) { failure.set(t) }
        }
        val writer = Thread {
            attempted.countDown()
            try { persistPairedCredentials(store, credentials().copy(sessionId="new")); committed.countDown() }
            catch (t: Throwable) { failure.set(t) }
        }
        activation.start()
        try {
            assertTrue(inside.await(1, TimeUnit.SECONDS))
            writer.start(); assertTrue(attempted.await(1, TimeUnit.SECONDS))
            assertFalse(committed.await(100, TimeUnit.MILLISECONDS))
        } finally { release.countDown() }
        activation.join(2000); writer.join(2000)
        assertFalse(activation.isAlive); assertFalse(writer.isAlive)
        assertNull(failure.get())
        assertEquals("new", store.load()!!.sessionId)
    }
    @Test fun endpointCommitSharesCredentialRevisionBoundary() {
        val store = InMemoryDeviceCredentialStore()
        var endpoint = "https://old.invalid"
        persistPairedCredentials(store, credentials()) { endpoint="https://new.invalid" }
        val snapshot = CredentialCommitAuthority.snapshot(store)
        CredentialCommitAuthority.withRevision(snapshot.second) {
            assertEquals("https://new.invalid", endpoint)
            assertEquals(credentials(), snapshot.first)
        }
    }
    @Test fun userRemovalRejectsChangedIdentityAndEndpoint() {
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, credentials())
        val revision = CredentialCommitAuthority.snapshot(store).second
        var endpoint: String? = "old"
        persistPairedCredentials(store, credentials().copy(sessionId="new"))
        try {
            CredentialCommitAuthority.clearOwnedEndpoint(store, credentials(), revision, "old", { endpoint }, { endpoint=null })
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals("new", store.load()!!.sessionId)
        assertEquals("old", endpoint)
        val current = CredentialCommitAuthority.snapshot(store)
        endpoint="changed"
        try {
            CredentialCommitAuthority.clearOwnedEndpoint(store, current.first!!, current.second, "old", { endpoint }, { endpoint=null })
            fail()
        } catch (_: IllegalStateException) { }
        assertNotNull(store.load())
        assertEquals("changed", endpoint)
    }
    @Test fun userRemovalConfirmsBothCredentialAbsenceAndEndpoint() {
        val store = InMemoryDeviceCredentialStore()
        persistPairedCredentials(store, credentials())
        val snapshot = CredentialCommitAuthority.snapshot(store)
        var endpoint: String? = "old"
        val committed = CredentialCommitAuthority.clearOwnedEndpoint(store, snapshot.first!!, snapshot.second,
            "old", { endpoint }, { endpoint="new" })
        assertNull(store.load())
        assertEquals("new", endpoint)
        assertEquals(committed, CredentialCommitAuthority.revision())
    }
}
