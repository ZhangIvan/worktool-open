package cn.worktool.open.app

import cn.worktool.open.core.protocol.crypto.Ed25519Keys

/** Explicit fresh pairing only. Never called for startup, renewal, or legacy migration. */
internal fun prepareLabPairingSigningIdentity(
    loadLab: () -> String?, saveLab: (String) -> Unit,
    loadProduct: () -> String?, saveProduct: (String) -> Unit,
): Ed25519Keys.SigningKey {
    try {
        // Both stores must be readable before any key generation or persistence.
        val product = loadProduct()
        val lab = loadLab()
        check(product == null || lab == null || product == lab)
        val key = Ed25519Keys.resolve(persistedFallbackSeedHex = product ?: lab)
        val seed = key.fallbackSeedHex ?: error("Missing persistent identity")
        saveProduct(seed)
        check(loadProduct() == seed)
        saveLab(seed)
        check(loadLab() == seed)
        return key
    } catch (_: Exception) {
        // A failed commit may have changed memory/disk. No rollback or automatic retry.
        throw IllegalStateException("Signing identity preparation unavailable; pairing not sent")
    }
}
