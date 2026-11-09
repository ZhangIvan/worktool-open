package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex

/** A runtime lease, not a migration or recovery-history capability. */
internal class SessionSigningIdentity {
    private var generation = 0L

    @Synchronized fun invalidate() { generation++ }

    @Synchronized fun capture(
        credentials: DeviceCredentials,
        loadSeed: () -> String?,
        currentCredentials: () -> DeviceCredentials?,
    ): (String, Long, String) -> String {
        val ownGeneration = ++generation
        // Failure disables renewal only. The existing token can still communicate.
        val key = try {
            val expected = credentials.pairedSigningPublicKeyHex ?: error("Missing binding")
            val seed = loadSeed() ?: error("Missing seed")
            Ed25519Keys.resolve(persistedFallbackSeedHex = seed).also {
                check(it.publicHex == expected && it.signCapable)
            }
        } catch (_: Exception) { null }
        return { deviceId, ts, nonce ->
            synchronized(this) {
                check(generation == ownGeneration && deviceId == credentials.deviceId && key != null) {
                    "Signing identity unavailable; explicit pairing required"
                }
                val current = try { currentCredentials() } catch (_: Exception) { null }
                check(current != null && current.deviceId == credentials.deviceId &&
                    current.deviceTokenHex == credentials.deviceTokenHex &&
                    current.tokenVersion == credentials.tokenVersion &&
                    current.sessionId == credentials.sessionId && current.wsPath == credentials.wsPath &&
                    current.serverX25519PublicKeyHex == credentials.serverX25519PublicKeyHex &&
                    current.pairedSigningPublicKeyHex == credentials.pairedSigningPublicKeyHex) {
                    "Signing credential binding changed"
                }
                Hex.encode(Ed25519Keys.sign(key, "$deviceId|$ts|$nonce".toByteArray(Charsets.UTF_8)))
            }
        }
    }
}

/** Called before sending a fresh explicit pairing request. Persistence failure stops pairing. */
internal fun preparePairingSigningIdentity(loadSeed: () -> String?, saveSeed: (String) -> Unit): Ed25519Keys.SigningKey {
    try {
        val key = Ed25519Keys.resolve(persistedFallbackSeedHex = loadSeed())
        val seed = key.fallbackSeedHex ?: error("Missing persistent identity")
        saveSeed(seed)
        check(loadSeed() == seed)
        return key
    } catch (_: Exception) {
        throw IllegalStateException("Signing identity persistence unavailable")
    }
}

internal fun persistPairedCredentials(store: cn.worktool.open.core.protocol.DeviceCredentialStore, credentials: DeviceCredentials) {
    try {
        check(credentials.pairedSigningPublicKeyHex != null)
        store.save(credentials)
        val saved = store.load()
        check(saved != null && saved.deviceId == credentials.deviceId &&
            saved.deviceTokenHex == credentials.deviceTokenHex && saved.tokenVersion == credentials.tokenVersion &&
            saved.pairedSigningPublicKeyHex == credentials.pairedSigningPublicKeyHex)
    } catch (_: Exception) {
        throw IllegalStateException("Paired credential commit unconfirmed; session not started")
    }
}
