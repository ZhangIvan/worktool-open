package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.pair.*
import org.junit.Assert.*
import org.junit.Test

/** In-memory storage and transport ONLY. No Android Keystore, database or network is opened. */
class ControlledRecoveryInstallationTest {
    private class Store : IndependentRecoveryStore {
        var state: IndependentRecoveryState? = null
        var creates = 0
        var prepared = 0
        var readFailure = false
        var casFailure = false
        var throwAfterCommit = false
        var badPendingReadback = false
        var missingKey = false
        var prepareFailure = false
        var prepareHook: (() -> Unit)? = null
        override fun read(): IndependentRecoveryState? {
            check(!readFailure && !missingKey)
            if (badPendingReadback && state?.phase == IndependentPhase.PENDING) error("synthetic readback fault")
            return state
        }
        override fun create(origin: String): IndependentRecoveryState {
            check(state == null); creates++
            val key = Ed25519Keys.resolve(persistedFallbackSeedHex = "12".repeat(32))
            return IndependentRecoveryState("1".repeat(32), 1, origin, requireNotNull(key.fallbackSeedHex),
                key.publicHex, IndependentPhase.NEW).also { state = it }
        }
        override fun compareAndSet(expected: IndependentRecoveryState, next: IndependentRecoveryState): Boolean {
            next.validate()
            if (casFailure || state != expected) return false
            state = next
            if (throwAfterCommit && next.phase == IndependentPhase.READY) error("synthetic uncertain committed write")
            return true
        }
        override fun prepare(state: IndependentRecoveryState, owner: RecoveryOwner): PreparedRecoveryPartition {
            check(!prepareFailure && this.state == state)
            prepared++
            prepareHook?.invoke()
            return PreparedRecoveryPartition(prepared.toString(16).padStart(32, '0'), owner)
        }
    }
    private class Transport : IndependentRecoveryTransport {
        var requests = 0
        var before: (() -> Unit)? = null
        var fail = false
        var missingBinding = false
        var wrongPublic = false
        var wrongOrigin = false
        var wrongPair = false
        var ordinary201 = false
        var lastRequest: PairRequest? = null
        private fun grant(origin: String, device: String, publicKey: String, version: Int): RecoveryInstallationGrant? {
            requests++; before?.invoke(); check(!fail && !ordinary201)
            if (missingBinding) return null
            return RecoveryInstallationGrant(if (wrongOrigin) "https://other.invalid" else origin,
                DeviceCredentials(device, "b".repeat(64), version, pairedSigningPublicKeyHex = if (wrongPublic) "a".repeat(64) else publicKey),
                "c".repeat(64), device, if (wrongPair) "e".repeat(64) else "d".repeat(64), version, version - 1)
        }
        override fun pair(origin: String, request: PairRequest): RecoveryInstallationGrant? {
            lastRequest = request
            return grant(origin, request.deviceId, request.ed25519PublicKeyHex, 1)
        }
        override fun renew(previous: RecoveryRenewalPredecessor, signingKey: Ed25519Keys.SigningKey): RecoveryInstallationGrant? {
            check(previous.credentials.pairedSigningPublicKeyHex == signingKey.publicHex)
            val challenge = "synthetic-renew-proof".toByteArray()
            check(Ed25519Keys.verify(Hex.decode(signingKey.publicHex), challenge, Ed25519Keys.sign(signingKey, challenge)))
            return grant(previous.origin, previous.credentials.deviceId, signingKey.publicHex, previous.credentials.tokenVersion + 1)
        }
    }
    private fun engine(s: Store, t: Transport, enabled: Boolean = true) =
        ControlledRecoveryInstallation(s, t, enabled) { "f".repeat(64) }
    private fun pair(e: ControlledRecoveryInstallation) = e.submitPair("https://synthetic.invalid", "123456")
    private val ready = ControlledRecoveryInstallation.Result.READY
    private val held = ControlledRecoveryInstallation.Result.HELD

    @Test fun disabledDoesNotReadCreateOrRequest() {
        val s = Store(); s.readFailure = true; val t = Transport(); val e = engine(s,t,false)
        assertEquals(ControlledRecoveryInstallation.Result.DISABLED, pair(e))
        assertEquals(ControlledRecoveryInstallation.Result.DISABLED, e.submitRenew())
        assertNull(e.currentCredentials()); assertNull(e.currentCapability())
        assertEquals(0,s.creates); assertEquals(0,t.requests)
    }
    @Test fun newInstallPersistsReservationBeforeNetworkAndPublishesAfterReadback() {
        val s = Store(); val t = Transport(); val e = engine(s,t)
        t.before = { assertEquals(IndependentPhase.PENDING,s.state!!.phase); assertNull(e.currentCapability()) }
        assertEquals(ready,pair(e)); assertEquals(1,s.creates); assertEquals(1,s.prepared)
        assertEquals(IndependentPhase.READY,s.state!!.phase)
        assertEquals(s.state!!.deviceId,t.lastRequest!!.deviceId)
        assertEquals(s.state!!.publicKey,t.lastRequest!!.ed25519PublicKeyHex)
        assertEquals(s.state!!.keyReference,s.state!!.record!!.keyReference)
        assertEquals(1,e.currentCapability()!!.installation.partitionCount)
        assertEquals(s.state!!.record!!.credentials,e.currentCredentials())
    }
    @Test fun explicitRenewUsesOwnSeedAndRetainsExactOldPartition() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e))
        val old=s.state!!; val first=e.currentCapability()!!
        assertEquals(ready,e.submitRenew()); assertEquals(1,s.creates)
        assertEquals(old.seed,s.state!!.seed); assertEquals(old.keyReference,s.state!!.keyReference)
        assertEquals(old.record!!.partitions.single(),s.state!!.record!!.partitions.first())
        assertEquals(2,e.currentCapability()!!.installation.partitionCount)
        assertFalse(first.coordinator.isCurrent(first.installation))
    }
    @Test fun normalRestartDoesNotPublishButExplicitRenewCanAuthenticateReadyRecord() {
        val s=Store(); val t=Transport(); assertEquals(ready,pair(engine(s,t)))
        val restart=engine(s,t); assertNull(restart.currentCapability()); assertNotNull(restart.currentCredentials())
        assertEquals(1,t.requests); assertEquals(ready,restart.submitRenew()); assertEquals(2,t.requests)
    }
    @Test fun rePairAndOriginChangeNeverReplaceIndependentDomain() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e))
        assertEquals(held,e.submitPair("https://other.invalid","123456"))
        assertEquals(1,t.requests); assertEquals(1,s.creates)
    }
    @Test fun invalidInputDoesNotCreateKeysOrNetwork() {
        for (origin in listOf("http://synthetic.invalid","https://synthetic.invalid/path")) {
            val s=Store(); val t=Transport(); val e=engine(s,t)
            assertEquals(ControlledRecoveryInstallation.Result.UNAVAILABLE,e.submitPair(origin,"123456"))
            assertEquals(0,s.creates); assertEquals(0,t.requests)
        }
    }
    @Test fun invalidPairCodeDoesNotCreate() {
        val s=Store(); val t=Transport(); val e=engine(s,t)
        assertEquals(ControlledRecoveryInstallation.Result.UNAVAILABLE,e.submitPair("https://synthetic.invalid",""))
        assertEquals(0,s.creates); assertEquals(0,t.requests)
    }
    @Test fun pendingReadbackFailureSendsNothingAndRestartHolds() {
        val s=Store(); s.badPendingReadback=true; val t=Transport(); val e=engine(s,t)
        assertEquals(held,pair(e)); assertEquals(0,t.requests)
        s.badPendingReadback=false
        assertEquals(held,pair(engine(s,t))); assertEquals(held,engine(s,t).submitRenew())
    }
    @Test fun reservationConflictCannotSend() {
        val s=Store(); s.casFailure=true; val t=Transport(); val e=engine(s,t)
        assertEquals(held,pair(e)); assertEquals(0,t.requests); assertEquals(IndependentPhase.NEW,s.state!!.phase)
    }
    @Test fun simultaneousAttemptIsBusyAndCannotSendSecondRequest() {
        val s=Store(); val t=Transport(); val e=engine(s,t)
        t.before={ assertEquals(ControlledRecoveryInstallation.Result.BUSY,pair(e)) }
        assertEquals(ready,pair(e)); assertEquals(1,t.requests)
    }
    @Test fun secondProcessSeesDurablePendingAndCannotSend() {
        val s=Store(); val t=Transport(); val e=engine(s,t)
        t.before={ assertEquals(held,pair(engine(s,Transport()))) }
        assertEquals(ready,pair(e)); assertEquals(1,t.requests)
    }
    @Test fun cancellationAfterSendPreventsLocalInstallationButDoesNotRecallRequest() {
        val s=Store(); val t=Transport(); val e=engine(s,t); t.before={ e.cancel() }
        assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,pair(e))
        assertEquals(1,t.requests); assertEquals(0,s.prepared); assertNull(e.currentCapability())
        assertEquals(IndependentPhase.PENDING,s.state!!.phase); assertEquals(held,e.submitRenew())
    }
    @Test fun unknownNetworkAndOrdinary201BothHoldWithoutRetry() {
        for (ordinary in listOf(false,true)) {
            val s=Store(); val t=Transport(); t.fail=!ordinary; t.ordinary201=ordinary; val e=engine(s,t)
            assertEquals(held,pair(e)); assertEquals(held,pair(e)); assertEquals(1,t.requests)
            assertEquals(IndependentPhase.PENDING,s.state!!.phase); assertNull(e.currentCapability())
        }
    }
    @Test fun committedButUnknownCannotPublishOrRetrySameInstance() {
        val s=Store(); s.throwAfterCommit=true; val t=Transport(); val e=engine(s,t)
        assertEquals(held,pair(e)); assertNull(e.currentCapability()); assertEquals(held,e.submitRenew())
        assertEquals(IndependentPhase.READY,s.state!!.phase); assertEquals(1,t.requests)
    }
    @Test fun invalidAuthenticatedGrantCannotInstall() {
        for (kind in 0..2) {
            val s=Store(); val t=Transport(); t.missingBinding=kind==0; t.wrongPublic=kind==1; t.wrongOrigin=kind==2
            val e=engine(s,t); assertEquals(held,pair(e)); assertNull(e.currentCapability())
            assertEquals(IndependentPhase.PENDING,s.state!!.phase)
        }
    }
    @Test fun wrongRenewalIncarnationDoesNotInheritOrPublish() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e)); t.wrongPair=true
        assertEquals(held,e.submitRenew()); assertEquals(1,s.prepared); assertNull(e.currentCapability())
    }
    @Test fun missingKeyOrCorruptStoreNeverBootstraps() {
        for (missing in listOf(false,true)) {
            val s=Store(); val t=Transport(); assertEquals(ready,pair(engine(s,t)))
            s.missingKey=missing; s.readFailure=!missing
            assertEquals(ControlledRecoveryInstallation.Result.UNAVAILABLE,engine(s,t).submitRenew())
            assertEquals(1,s.creates); assertEquals(1,t.requests)
        }
    }
    @Test fun orphanPreparedFailureIsHeldWithoutAnotherPartition() {
        val s=Store(); s.prepareFailure=true; val t=Transport(); val e=engine(s,t)
        assertEquals(held,pair(e)); assertEquals(held,pair(e)); assertEquals(1,t.requests)
    }
    @Test fun retireKeepsKeysAndPartitionsButBlocksFutureReadsAndSubmissions() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e)); val before=s.state!!
        assertEquals(ControlledRecoveryInstallation.Result.RETIRED,e.retire())
        assertEquals(before.record,s.state!!.record); assertEquals(before.seed,s.state!!.seed)
        assertNull(e.currentCredentials()); assertNull(e.currentCapability())
        assertEquals(ControlledRecoveryInstallation.Result.RETIRED,engine(s,t).submitRenew())
    }
    @Test fun pendingCannotBeRetiredToEraseUnknownOutcome() {
        val s=Store(); val t=Transport(); t.fail=true; val e=engine(s,t); assertEquals(held,pair(e))
        assertEquals(held,e.retire()); assertEquals(IndependentPhase.PENDING,s.state!!.phase)
    }
    @Test fun codecAuthenticatesSeedReferenceAndPublicBinding() {
        val s=Store(); val t=Transport(); assertEquals(ready,pair(engine(s,t))); val state=s.state!!
        assertEquals(state,IndependentRecoveryCodec.decode(IndependentRecoveryCodec.encode(state)))
        val variants=listOf(state.copy(seed="34".repeat(32)),state.copy(publicKey="a".repeat(64)),
            state.copy(record=state.record!!.copy(keyReference="credential-key-v1")),
            state.copy(record=state.record!!.copy(credentials=state.record!!.credentials.copy(pairedSigningPublicKeyHex=null))))
        variants.forEach { bad -> try { bad.validate(); fail("invalid binding accepted") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }
        assertFalse(state.toString().contains(state.seed)); assertFalse(state.toString().contains(state.record!!.credentials.deviceTokenHex))
    }
    @Test fun cancelledSubmissionCannotBeRevivedWhenQueuedWorkerStarts() {
        val s=Store(); val t=Transport(); val e=engine(s,t)
        val ticket=ControlledRecoveryInstallation.Submission(); ticket.cancel(); e.cancel()
        assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,
            e.submitPair("https://synthetic.invalid","123456",submission=ticket))
        assertEquals(0,s.creates); assertEquals(0,t.requests)
    }
    @Test fun explicitSubmissionCannotBeConsumedTwice() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e))
        val ticket=ControlledRecoveryInstallation.Submission()
        assertEquals(ready,e.submitRenew(ticket))
        assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,e.submitRenew(ticket))
        assertEquals(2,t.requests)
    }
    @Test fun cancelledQueuedRenewOrRetireDoesNotMutateReadyRecord() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e)); val before=s.state
        val ticket=ControlledRecoveryInstallation.Submission(); ticket.cancel()
        assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,e.submitRenew(ticket))
        assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,e.retire(ticket))
        assertEquals(before,s.state); assertEquals(1,t.requests)
    }
    @Test fun heldCancelledAndCorruptAccessorNeverPublishesCredentials() {
        val s=Store(); val t=Transport(); val e=engine(s,t); s.throwAfterCommit=true
        assertEquals(held,pair(e)); assertNull(e.currentCredentials())
        s.throwAfterCommit=false
        val restarted=engine(s,t); assertNotNull(restarted.currentCredentials()); restarted.cancel()
        assertNull(restarted.currentCredentials())
        val broken=engine(s,t); s.readFailure=true; assertNull(broken.currentCredentials())
        s.readFailure=false; assertNull(broken.currentCredentials())
    }
    @Test fun queuedReadCapabilityCannotDeliverAfterLocalRenewCancelOrRetire() {
        for (operation in 0..2) {
            val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e))
            val queued=e.currentCapability()!! // Worker read completed; UI callback not yet delivered.
            assertTrue(e.isLocallyCurrent(queued))
            when(operation) { 0 -> assertEquals(ready,e.submitRenew()); 1 -> e.cancel(); 2 -> e.retire() }
            assertFalse(e.isLocallyCurrent(queued))
        }
    }
    @Test fun observedOtherProcessRetirementRevokesQueuedCapability() {
        val s=Store(); val t=Transport(); val e=engine(s,t); assertEquals(ready,pair(e)); val queued=e.currentCapability()!!
        assertEquals(ControlledRecoveryInstallation.Result.RETIRED,engine(s,Transport()).retire())
        // Real disk observation occurs on a worker; UI then uses only the local revocation fence.
        assertNull(e.currentCapability()); assertFalse(e.isLocallyCurrent(queued))
    }

    @Test fun cancellationDuringPreparationCannotStartCredentialCommit() {
        for (useTicket in listOf(false,true)) {
            val s=Store(); val t=Transport(); val e=engine(s,t)
            val ticket=ControlledRecoveryInstallation.Submission()
            s.prepareHook={ if(useTicket) ticket.cancel() else e.cancel() }
            assertEquals(ControlledRecoveryInstallation.Result.CANCELLED,
                e.submitPair("https://synthetic.invalid","123456",submission=ticket))
            assertEquals(1,t.requests); assertEquals(1,s.prepared)
            assertEquals(IndependentPhase.PENDING,s.state!!.phase)
            assertNull(s.state!!.record); assertNull(e.currentCapability()); assertNull(e.currentCredentials())
        }
    }

}
