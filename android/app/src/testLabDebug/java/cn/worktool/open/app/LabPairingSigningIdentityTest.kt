package cn.worktool.open.app

import org.junit.Assert.*
import org.junit.Test

class LabPairingSigningIdentityTest {
    private val seed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    @Test fun absentLabUsesExistingProductIdentityForExplicitPair() {
        var lab: String? = null
        val key = prepareLabPairingSigningIdentity({ lab }, { lab = it }, { seed }, {
            check(it == seed) { "Conflicting product seed" }
        })
        assertEquals(seed, key.fallbackSeedHex)
        assertEquals(seed, lab)
    }
    @Test fun conflictingStoresRejectBeforeAnyWrite() {
        var writes = 0
        try {
            prepareLabPairingSigningIdentity({ "02".repeat(32) }, { writes++ }, { seed }, {
                writes++
                check(it == seed) { "Conflicting product seed" }
            })
            fail("Must reject distinct identities")
        } catch (_: IllegalStateException) { }
        assertEquals("Neither store may be touched on conflict", 0, writes)
    }
    private fun rejected(action: () -> Unit) {
        try { action(); fail("Must reject") } catch (e: IllegalStateException) {
            assertEquals("Signing identity preparation unavailable; pairing not sent", e.message)
            assertNull(e.cause)
        }
    }
    @Test fun corruptLabWithAbsentOrValidProductNeverWritesEitherStore() {
        for (product in listOf(null, seed)) {
            var writes = 0
            val lab = SigningSeedPersistence({ "zz" }, { writes++; true }, { it }, { it })
            rejected { prepareLabPairingSigningIdentity(lab::load, lab::save, { product }, { writes++ }) }
            assertEquals(0, writes)
        }
    }
    @Test fun missingLabWrappingKeyNeverCreatesReplacementIdentity() {
        var writes = 0
        val lab = SigningSeedPersistence({ seed }, { writes++; true }, { it }, { error("Missing wrapping key") })
        rejected { prepareLabPairingSigningIdentity(lab::load, lab::save, { null }, { writes++ }) }
        assertEquals(0, writes)
    }
    @Test fun unreadableProductNeverFallsBackToLab() {
        var writes = 0
        rejected { prepareLabPairingSigningIdentity({ seed }, { writes++ }, { error("Corrupt product") }, { writes++ }) }
        assertEquals(0, writes)
    }
    @Test fun absentProductUsesExistingLabIdentityForExplicitPair() {
        var product: String? = null
        val key = prepareLabPairingSigningIdentity({ seed }, { check(it == seed) }, { product }, { product = it })
        assertEquals(seed, key.fallbackSeedHex)
        assertEquals(seed, product)
    }
    @Test fun bothAbsentCreateOneDurableIdentityBeforePairRequestMaterial() {
        var lab: String? = null; var product: String? = null
        val key = prepareLabPairingSigningIdentity({ lab }, { lab = it }, { product }, { product = it })
        assertNotNull(key.fallbackSeedHex)
        assertEquals(key.fallbackSeedHex, lab)
        assertEquals(product, lab)
    }
    @Test fun unconfirmedProductCommitNeverWritesLabAndDoesNotPretendRollback() {
        var product: String? = null; var labWrites = 0; var productWrites = 0
        rejected { prepareLabPairingSigningIdentity({ null }, { labWrites++ }, { product }, {
            productWrites++; product = it; error("Synthetic commit unknown")
        }) }
        assertEquals(0, labWrites)
        assertEquals(1, productWrites)
        assertNotNull(product) // Unknown outcome may have changed state; no automatic rollback/retry.
    }
    @Test fun labFailureAfterProductCommitStopsBeforePairAndDoesNotEraseProduct() {
        var product: String? = null; var labWrites = 0
        rejected { prepareLabPairingSigningIdentity({ null }, { labWrites++; error("Lab save failed") },
            { product }, { product = it }) }
        assertEquals(1, labWrites)
        assertNotNull(product)
    }
    @Test fun labSuccessWithoutReadbackIsNotAccepted() {
        var product: String? = null
        rejected { prepareLabPairingSigningIdentity({ null }, { }, { product }, { product = it }) }
        assertNotNull(product)
    }
}
