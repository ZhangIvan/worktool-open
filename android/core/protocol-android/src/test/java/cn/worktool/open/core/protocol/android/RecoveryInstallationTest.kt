package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/** Real coordinator, synthetic storage fault adapter. NOT Android SQLite tests. */
class RecoveryInstallationTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Port : RecoveryInstallationPort {
        var stored: RecoveryInstallationRecord? = null
        var prepared = 0
        var failPrepare = false
        var result = RecoveryCommit.COMMITTED
        var commitBeforeUnknown = false
        var corruptOnLoad = false
        override fun load(): RecoveryInstallationRecord? {
            if (corruptOnLoad) RecoveryCorruptionHandler.onCorruption(null)
            return stored
        }
        override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
            prepared++
            if (failPrepare) error("synthetic preparation failure")
            return PreparedRecoveryPartition(prepared.toString(16).padStart(32, '0'), owner)
        }
        override fun commit(expectedGeneration: Long, record: RecoveryInstallationRecord): RecoveryCommit {
            if ((stored?.generation ?: 0L) != expectedGeneration) return RecoveryCommit.CONFLICT
            if (result == RecoveryCommit.COMMITTED || commitBeforeUnknown) stored = record
            return result
        }
    }
    private fun grant(version: Int = 1, origin: String = "https://synthetic.invalid", realm: String = "a".repeat(64),
        pairing: String = "b".repeat(64), device: String = "synthetic-device") = RecoveryInstallationGrant(origin,
        DeviceCredentials(device, "c".repeat(64), version), realm, device, pairing, version, version - 1)
    private fun ready(outcome: RecoveryInstallationCoordinator.Outcome) =
        (outcome as RecoveryInstallationCoordinator.Outcome.Ready).installation

    @Test fun preparationIsInvisibleUntilCommittedAndOneShot() {
        val p = Port(); val c = RecoveryInstallationCoordinator(p); val attempt = c.beginPairing()
        assertNull(p.stored)
        val installed = ready(c.installVerified(attempt, grant()))
        assertEquals(1, installed.partitionCount); assertTrue(c.isCurrent(installed))
        assertSame(RecoveryInstallationCoordinator.Outcome.Stale, c.installVerified(attempt, grant()))
        assertEquals(1, p.prepared)
    }
    @Test fun renewalRetainsOnlyContiguousSamePairPartitions() {
        val p = Port(); val c = RecoveryInstallationCoordinator(p)
        val first = ready(c.installVerified(c.beginPairing(), grant()))
        val next = ready(c.installVerified(c.beginRenewal(), grant(2)))
        assertFalse(c.isCurrent(first)); assertTrue(c.isCurrent(next)); assertEquals(2, next.partitionCount)
    }
    @Test fun rePairDropsHistoryWithoutDeletingOrAdoptingFiles() {
        val p = Port(); val c = RecoveryInstallationCoordinator(p)
        ready(c.installVerified(c.beginPairing(), grant()))
        val oldId = p.stored!!.partitions.single().id
        val next = ready(c.installVerified(c.beginPairing(), grant(pairing = "e".repeat(64))))
        assertEquals(1, next.partitionCount); assertNotEquals(oldId, p.stored!!.partitions.single().id)
        assertEquals(2, p.prepared)
    }
    @Test fun wrongOriginRealmDevicePairOrTokenNeverPrepares() {
        for (bad in listOf(grant(2, origin="https://other.invalid"), grant(2, realm="e".repeat(64)),
            grant(2, device="wrong-device"), grant(2, pairing="e".repeat(64)), grant(3), grant(1))) {
            val p=Port();val c=RecoveryInstallationCoordinator(p)
            ready(c.installVerified(c.beginPairing(),grant()))
            assertSame(RecoveryInstallationCoordinator.Outcome.Unavailable,c.installVerified(c.beginRenewal(),bad))
            assertEquals(1,p.prepared);assertEquals(1,p.stored!!.credentials.tokenVersion)
        }
    }
    @Test fun missingExtensionRevokesActiveAndDoesNotPrepare() {
        val p=Port();val c=RecoveryInstallationCoordinator(p)
        val first=ready(c.installVerified(c.beginPairing(),grant()))
        assertSame(RecoveryInstallationCoordinator.Outcome.Unavailable,c.installVerified(c.beginRenewal(),null))
        assertFalse(c.isCurrent(first));assertEquals(1,p.prepared)
    }
    @Test fun failedPreparationCannotPublishCredentials() {
        val p=Port();val c=RecoveryInstallationCoordinator(p);p.failPrepare=true
        assertSame(RecoveryInstallationCoordinator.Outcome.Unavailable,c.installVerified(c.beginPairing(),grant()))
        assertNull(p.stored)
    }
    @Test fun unknownCommitNeverPublishesOrBlindlyRetriesEvenWhenDurable() {
        for (committed in listOf(false,true)) {
            val p=Port();val c=RecoveryInstallationCoordinator(p);p.result=RecoveryCommit.UNKNOWN;p.commitBeforeUnknown=committed
            val attempt=c.beginPairing()
            assertSame(RecoveryInstallationCoordinator.Outcome.CommitUnknown,c.installVerified(attempt,grant()))
            assertSame(RecoveryInstallationCoordinator.Outcome.Stale,c.installVerified(attempt,grant()))
            try { c.beginPairing(); fail("unknown outcome not held") } catch (_: IllegalStateException) {}
            assertEquals(committed,p.stored!=null);assertEquals(1,p.prepared)
        }
    }
    @Test fun twoInstallersUseGenerationCASAndOldCallbackCannotPublish() {
        val p=Port();val a=RecoveryInstallationCoordinator(p);val b=RecoveryInstallationCoordinator(p)
        val first=a.beginPairing();val second=b.beginPairing()
        val winner=ready(b.installVerified(second,grant(pairing="e".repeat(64))))
        assertSame(RecoveryInstallationCoordinator.Outcome.Stale,a.installVerified(first,grant()))
        assertTrue(b.isCurrent(winner));assertEquals("e".repeat(64),p.stored!!.owner.pairing)
    }
    @Test fun newerAttemptAndInvalidationFenceOldAsyncResults() {
        val p=Port();val c=RecoveryInstallationCoordinator(p);val old=c.beginPairing();val latest=c.beginPairing()
        assertSame(RecoveryInstallationCoordinator.Outcome.Stale,c.installVerified(old,grant()))
        c.invalidate()
        assertSame(RecoveryInstallationCoordinator.Outcome.Stale,c.installVerified(latest,grant()))
        assertEquals(0,p.prepared)
    }
    @Test fun ticketFromOtherCoordinatorCannotPublishAtSameGeneration() {
        val p=Port();val a=RecoveryInstallationCoordinator(p);val b=RecoveryInstallationCoordinator(p)
        val ticket=a.beginPairing();b.beginPairing()
        assertSame(RecoveryInstallationCoordinator.Outcome.Stale,b.installVerified(ticket,grant()))
        assertEquals(0,p.prepared)
    }
    @Test fun restartRecordRoundTripPreservesExactPartitionAndGeneration() {
        val p=Port();val c=RecoveryInstallationCoordinator(p)
        ready(c.installVerified(c.beginPairing(),grant()));ready(c.installVerified(c.beginRenewal(),grant(2)))
        val encoded=RecoveryRecordCodec.encode(p.stored!!)
        val restored=RecoveryRecordCodec.decode(encoded)
        assertEquals(p.stored,restored)
        val newPort=Port().apply { stored=restored;prepared=2 };val restarted=RecoveryInstallationCoordinator(newPort)
        val next=ready(restarted.installVerified(restarted.beginRenewal(),grant(3)))
        assertEquals(3,next.partitionCount);assertEquals(3L,next.generation)
    }
    @Test fun productionCorruptionCallbackFailsClosedWithoutDefaultHandler() {
        // Actual handler callback; not real Android corrupt-page dispatch.
        try { RecoveryCorruptionHandler.onCorruption(null); fail("corruption accepted") }
        catch (_: RecoveryCorruptionFailure) { }
    }
    @Test fun corruptionDuringCurrentnessRevokesAndHoldsCoordinator() {
        val p=Port();val c=RecoveryInstallationCoordinator(p)
        val installed=ready(c.installVerified(c.beginPairing(),grant()))
        p.corruptOnLoad=true
        assertFalse(c.isCurrent(installed))
        assertTrue(installed.revoked)
        p.corruptOnLoad=false
        assertFalse(c.isCurrent(installed)) // Readability returning cannot revive the old lease.
        try { c.beginPairing(); fail("storage corruption was not held") } catch (_: IllegalStateException) { }
    }
    @Test fun missingInstalledRecordRevokesInsteadOfResettingToFirstPair() {
        val p=Port();val c=RecoveryInstallationCoordinator(p)
        val installed=ready(c.installVerified(c.beginPairing(),grant()))
        p.stored=null
        assertFalse(c.isCurrent(installed));assertTrue(installed.revoked)
        try { c.beginPairing(); fail("missing installed state became empty") } catch (_: IllegalStateException) { }
    }
    @Test fun replacementGenerationRevokesReaderLeaseFromPriorCoordinator() {
        val p=Port();val first=RecoveryInstallationCoordinator(p)
        val old=ready(first.installVerified(first.beginPairing(),grant()))
        val second=RecoveryInstallationCoordinator(p)
        val current=ready(second.installVerified(second.beginPairing(),grant(pairing="e".repeat(64))))
        assertFalse(first.isCurrent(old));assertTrue(old.revoked)
        assertTrue(second.isCurrent(current));assertFalse(current.revoked)
    }
    @Test fun productionCleanupAttemptsAllResourcesForEveryFailureCombination() {
        for (mask in 0..7) {
            val released=mutableListOf<String>()
            fun action(name:String,bit:Int):()->Unit = { released+=name; if(mask and bit != 0) error("synthetic close failure") }
            var failed=false
            try { closeRecoveryResources(action("db",1),action("lease",2),action("file",4)) }
            catch (_: IllegalStateException) { failed=true }
            assertEquals(listOf("db","lease","file"),released)
            assertEquals(mask!=0,failed)
        }
        val released=mutableListOf<String>()
        try { closeRecoveryResources(lease={released+="lease";error("synthetic")},file={released+="file"}) }
        catch (_: IllegalStateException) { }
        assertEquals(listOf("lease","file"),released)
    }
    @Test fun partialManifestPresenceIsNeverAnEmptyGeneration() {
        val dir=temporary.newFolder("presence")
        val db=File(dir,"synthetic.db");val marker=File(dir,"synthetic.db.present")
        assertTrue(recoveryManifestIsNew(db,marker))
        marker.writeBytes(byteArrayOf(1,2,3))
        try { recoveryManifestIsNew(db,marker);fail("marker-only installation adopted") } catch (_: IllegalStateException) { }
        assertArrayEquals(byteArrayOf(1,2,3),marker.readBytes());assertFalse(db.exists())
        val other=File(dir,"other.db");other.writeBytes(byteArrayOf(4,5,6));val absent=File(dir,"other.present")
        try { recoveryManifestIsNew(other,absent);fail("unmarked database adopted") } catch (_: IllegalStateException) { }
        assertFalse(absent.exists());assertArrayEquals(byteArrayOf(4,5,6),other.readBytes())
    }
    @Test fun missingReadOnlyCandidateIsNotCreatedByProductionPreopenGuard() {
        val file=File(temporary.newFolder("missing"),"synthetic.db")
        try { validateRecoveryRollbackFile(file);fail("missing file accepted") } catch (_: IllegalStateException) { }
        assertFalse(file.exists())
    }
    private fun header(mode:Int):ByteArray = ByteArray(100).also {
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(it)
        it[18]=mode.toByte();it[19]=mode.toByte()
    }
    @Test fun productionPreopenGuardRejectsWalAndSidecarsWithoutWriting() {
        val dir=temporary.newFolder("rollback-guard")
        val wal=File(dir,"wal.db");val original=header(2);wal.writeBytes(original)
        try { validateRecoveryRollbackFile(wal);fail("WAL accepted") } catch (_: IllegalStateException) { }
        assertArrayEquals(original,wal.readBytes())
        for (suffix in listOf("-wal","-shm","-journal")) {
            val db=File(dir,"fixture${suffix}.db");val bytes=header(1);db.writeBytes(bytes)
            val sidecar=File(db.path+suffix);val sidecarBytes=byteArrayOf(7,8,9);sidecar.writeBytes(sidecarBytes)
            try { validateRecoveryRollbackFile(db);fail("sidecar accepted") } catch (_: IllegalStateException) { }
            assertArrayEquals(bytes,db.readBytes());assertArrayEquals(sidecarBytes,sidecar.readBytes())
        }
    }
    @Test fun shallowHeaderGuardDoesNotClaimSchemaOrCorruptionValidation() {
        val file=File(temporary.newFolder("shallow"),"synthetic.db")
        val bytes=header(1);file.writeBytes(bytes)
        // Deliberately not a real SQLite schema: only the pre-open check runs.
        // Actual corrupt-page dispatch must be validated on Android later.
        validateRecoveryRollbackFile(file)
        assertArrayEquals(bytes,file.readBytes())
    }
}
