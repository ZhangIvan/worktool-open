package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class SigningSeedPersistenceTest {
    private val seed = "01".repeat(32) // Synthetic, not a device identity.
    private fun rejected(action: () -> Unit) {
        try { action(); fail("Must reject") } catch (e: IllegalStateException) {
            assertEquals("Signing identity storage unavailable", e.message)
            assertNull(e.cause)
        }
    }
    @Test fun missingIsTheOnlyNullState() {
        val s = SigningSeedPersistence({ null }, { true }, { it }, { error("Must not decrypt") })
        assertNull(s.load())
    }
    @Test fun durableSaveReadRoundTrip() {
        var blob: String? = null
        val s = SigningSeedPersistence({ blob }, { blob = it; true }, { it }, { it })
        s.save(seed); assertEquals(seed, s.load())
    }
    @Test fun failedWriteRejected() {
        val s = SigningSeedPersistence({ null }, { false }, { it }, { it })
        rejected { s.save(seed) }
    }
    @Test fun successWithoutDurableReadbackRejected() {
        val s = SigningSeedPersistence({ null }, { true }, { it }, { it })
        rejected { s.save(seed) }
    }
    @Test fun missingWrappingKeyOrDecryptFailureRejected() {
        val s = SigningSeedPersistence({ seed }, { true }, { it }, { error("synthetic-sensitive-error") })
        rejected { s.load() }
    }
    @Test fun malformedCiphertextRejected() {
        listOf("zz", "a", "").forEach { blob ->
            rejected { SigningSeedPersistence({ blob }, { true }, { it }, { it }).load() }
        }
    }
    @Test fun wrongPlaintextLengthRejected() {
        rejected { SigningSeedPersistence({ "01" }, { true }, { it }, { it }).load() }
    }
    @Test fun encryptionFailureRejected() {
        rejected { SigningSeedPersistence({ null }, { true }, { error("synthetic-sensitive-error") }, { it }).save(seed) }
    }
    @Test fun conflictingStoreCannotOverwriteExistingIdentity() {
        var blob: String? = seed
        var writes = 0
        val s = SigningSeedPersistence({ blob }, { writes++; blob = it; true }, { it }, { it })
        rejected { s.save("02".repeat(32)) }
        assertEquals(0, writes)
        assertEquals(seed, s.load())
        s.save(seed)
        assertEquals(seed, s.load())
    }
    @Test fun damagedExistingIdentityCannotBeReplacedByNewSeed() {
        var writes = 0
        val s = SigningSeedPersistence({ "zz" }, { writes++; true }, { it }, { it })
        rejected { s.save(seed) }
        assertEquals(0, writes)
    }
}
