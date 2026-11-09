package cn.worktool.open.core.protocol.crypto

import org.junit.Assert.*
import org.junit.Test

/** Public RFC 8032 input only; reproduces production pair -> persisted seed -> renew resolution. */
class Ed25519SigningIdentityContinuityTest {
    private val seed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    private val publicHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    private val proof = "synthetic-device|1700000000000|synthetic-nonce".toByteArray()

    private fun assertPairRenew(jcaAtPair: Boolean, jcaAtRenew: Boolean) {
        val paired = Ed25519Keys.resolveInternal(jcaAtPair, null, seed)
        val renewed = Ed25519Keys.resolveInternal(jcaAtRenew, null, seed)
        val signature = Ed25519Keys.sign(renewed, proof)
        assertTrue("Renew must verify against the public key registered at pairing",
            Ed25519.verify(paired.publicRaw, proof, signature))
        assertEquals("A supplied identity must not be replaced", publicHex, paired.publicHex)
    }

    @Test fun jcaPairToRenewKeepsIdentity() = assertPairRenew(true, true)
    @Test fun fallbackPairToRenewControl() = assertPairRenew(false, false)
    @Test fun providerUpgradeKeepsIdentity() = assertPairRenew(false, true)
    @Test fun providerDowngradeKeepsIdentity() = assertPairRenew(true, false)

    @Test fun freshJcaIdentityHasPersistableMaterial() {
        val paired = Ed25519Keys.resolveInternal(true, null, null)
        assertNotNull("A newly provisioned identity must survive process death", paired.fallbackSeedHex)
        val renewed = Ed25519Keys.resolveInternal(true, null, paired.fallbackSeedHex)
        assertTrue(Ed25519.verify(paired.publicRaw, proof, Ed25519Keys.sign(renewed, proof)))
    }

    @Test fun invalidSavedSeedCannotBeIgnoredByJca() {
        try {
            Ed25519Keys.resolveInternal(true, null, "invalid-synthetic-seed")
            fail("Malformed persisted identity must fail closed")
        } catch (_: IllegalArgumentException) {
        }
    }
}
