package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.DeviceCredentialStore
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex

/** A runtime lease, not a migration or recovery-history capability. */
internal class SessionSigningIdentity {
    private var generation = 0L
    private var boundCredentials: DeviceCredentials? = null

    @Synchronized fun boundIdentity(): DeviceCredentials? = boundCredentials

    @Synchronized fun invalidate() { generation++ }

    @Synchronized fun capture(
        credentials: DeviceCredentials,
        loadSeed: () -> String?,
        currentCredentials: () -> DeviceCredentials?,
        onDiagnostic: (String) -> Unit = {},
    ): (String, Long, String) -> String {
        val ownGeneration = ++generation
        boundCredentials = credentials
        // Failure disables renewal only. The existing token can still communicate.
        var stage = "binding"
        val key = try {
            val expected = credentials.pairedSigningPublicKeyHex ?: error("Missing binding")
            stage = "seed-storage"
            val seed = loadSeed() ?: error("Missing seed")
            stage = "key-resolution"
            Ed25519Keys.resolve(persistedFallbackSeedHex = seed).also {
                stage = "public-binding"
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(it.publicRaw)
                    .joinToString("") { byte -> "%02x".format(byte) }
                onDiagnostic("Signing identity public fingerprint=$digest matched=" + (it.publicHex == expected))
                check(it.publicHex == expected && it.signCapable)
            }
        } catch (error: Exception) {
            onDiagnostic("Signing identity unavailable stage=$stage error=" + error.javaClass.simpleName)
            null
        }
        return { deviceId, ts, nonce ->
            synchronized(this) {
                check(generation == ownGeneration) { "Signing identity lease expired" }
                check(deviceId == credentials.deviceId && key != null) {
                    "Signing identity unavailable; explicit pairing required"
                }
                val current = try { currentCredentials() } catch (_: Exception) { null }
                check(current != null && sameCredentialIdentity(current, boundCredentials)) {
                    "Signing credential binding changed"
                }
                Hex.encode(Ed25519Keys.sign(key, "$deviceId|$ts|$nonce".toByteArray(Charsets.UTF_8)))
            }
        }
    }
    fun rotationCommitter(store: DeviceCredentialStore): (DeviceCredentials, DeviceCredentials) -> Unit {
        val commit = recoveryRotationCommitter(store, current = { true }) { _, _, _, _ -> false }
        return { previous, renewed ->
            commit(previous, renewed, null)
        }
    }

    /** Captures the calling loop's signing generation before it starts receiving responses. */
    @Synchronized
    fun recoveryRotationCommitter(
        store: DeviceCredentialStore,
        current: () -> Boolean,
        install: (DeviceCredentials, DeviceCredentials, RecoveryBindingGrant, () -> Boolean) -> Boolean,
    ): (DeviceCredentials, DeviceCredentials, RecoveryBindingGrant?) -> Boolean {
        val ownGeneration = generation
        return { previous, renewed, grant ->
            synchronized(this) {
                fun ownsLoop() = generation == ownGeneration && current()
                check(ownsLoop() && sameCredentialIdentity(previous, boundCredentials))
                CredentialCommitAuthority.commit {
                    check(ownsLoop() && sameCredentialIdentity(store.load(), previous))
                    check(renewed.deviceId == previous.deviceId &&
                        renewed.pairedSigningPublicKeyHex == previous.pairedSigningPublicKeyHex &&
                        renewed.tokenVersion > previous.tokenVersion)
                    store.save(renewed)
                    check(sameCredentialIdentity(store.load(), renewed))
                    boundCredentials = renewed
                    if (grant == null || !ownsLoop()) false
                    else install(previous, renewed, grant, ::ownsLoop) && ownsLoop()
                }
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

internal fun persistPairedCredentials(store: cn.worktool.open.core.protocol.DeviceCredentialStore, credentials: DeviceCredentials, commitEndpoint: () -> Unit = {}) {
    CredentialCommitAuthority.commit {
    try {
        check(credentials.pairedSigningPublicKeyHex != null)
        store.save(credentials)
        val saved = store.load()
        check(saved != null && saved.deviceId == credentials.deviceId &&
            saved.deviceTokenHex == credentials.deviceTokenHex && saved.tokenVersion == credentials.tokenVersion &&
            saved.pairedSigningPublicKeyHex == credentials.pairedSigningPublicKeyHex)
        commitEndpoint()
    } catch (_: Exception) {
        throw IllegalStateException("Paired credential commit unconfirmed; session not started")
    }
}
}
