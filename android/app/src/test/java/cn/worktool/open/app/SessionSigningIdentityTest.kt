package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex
import org.junit.Assert.*
import org.junit.Test

class SessionSigningIdentityTest {
    private val seed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    private val publicHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    private fun credentials() = DeviceCredentials("synthetic-device", "01".repeat(32), 1,
        pairedSigningPublicKeyHex = publicHex)
    private fun rejected(action: () -> Unit) {
        try { action(); fail("Must reject") } catch (e: IllegalStateException) {
            assertFalse(e.message.orEmpty().contains(seed))
            assertNull(e.cause)
        }
    }
    @Test fun explicitPairPersistRestartAndRenewUsesRegisteredIdentity() {
        var persisted: String? = null
        val paired = preparePairingSigningIdentity({ persisted }, { persisted = it })
        val c = credentials().copy(pairedSigningPublicKeyHex = paired.publicHex)
        val signer = SessionSigningIdentity().capture(c, { persisted }, { c })
        val sig = signer(c.deviceId, 10, "synthetic-nonce")
        assertTrue(Ed25519Keys.verify(paired.publicRaw,
            "${c.deviceId}|10|synthetic-nonce".toByteArray(), Hex.decode(sig)))
    }
    @Test fun savedIdentityIsReusedAtPairAndRenew() {
        var persisted: String? = seed
        val paired = preparePairingSigningIdentity({ persisted }, { persisted = it })
        assertEquals(publicHex, paired.publicHex)
        val c = credentials()
        val signer = SessionSigningIdentity().capture(c, { persisted }, { c })
        assertTrue(Ed25519Keys.verify(paired.publicRaw, "${c.deviceId}|10|n".toByteArray(), Hex.decode(signer(c.deviceId, 10, "n"))))
    }
    @Test fun persistenceFailurePreventsPairRequestMaterial() {
        rejected { preparePairingSigningIdentity({ seed }, { error("secret") }) }
        rejected { preparePairingSigningIdentity({ null }, { }) }
        rejected { preparePairingSigningIdentity({ error("secret") }, { fail("must not save") }) }
    }
    @Test fun legacyBindingMissingDoesNotLoadOrGenerateSeed() {
        val c = credentials().copy(pairedSigningPublicKeyHex = null)
        val signer = SessionSigningIdentity().capture(c, { fail("Must not load legacy seed"); null }, { c })
        rejected { signer(c.deviceId, 1, "n") }
    }
    @Test fun missingCorruptAndStaleSeedsRejectRenewal() {
        val c = credentials()
        listOf<String?>(null, "bad", "02".repeat(32)).forEach { saved ->
            val signer = SessionSigningIdentity().capture(c, { saved }, { c })
            rejected { signer(c.deviceId, 1, "n") }
        }
        val signer = SessionSigningIdentity().capture(c, { error("decrypt failed") }, { c })
        rejected { signer(c.deviceId, 1, "n") }
    }
    @Test fun stopAndReplacementInvalidateOldCapabilities() {
        val c = credentials(); val owner = SessionSigningIdentity()
        val first = owner.capture(c, { seed }, { c })
        owner.invalidate(); rejected { first(c.deviceId, 1, "n") }
        val second = owner.capture(c, { seed }, { c })
        owner.capture(c.copy(tokenVersion = 2), { seed }, { c })
        rejected { second(c.deviceId, 1, "n") }
    }
    @Test fun changedCurrentCredentialsRejectOldCapability() {
        val c = credentials(); var current: DeviceCredentials? = c
        val signer = SessionSigningIdentity().capture(c, { seed }, { current })
        for (changed in listOf(null, c.copy(deviceTokenHex = "02".repeat(32)), c.copy(tokenVersion = 2),
            c.copy(deviceId = "other-device"), c.copy(sessionId = "new-session"), c.copy(wsPath = "/new-session"),
            c.copy(serverX25519PublicKeyHex = "04".repeat(32)), c.copy(pairedSigningPublicKeyHex = null))) {
            current = changed; rejected { signer(c.deviceId, 1, "n") }
        }
    }
    @Test fun wrongRequestedDeviceAndCredentialReadFailureReject() {
        val c = credentials()
        val signer = SessionSigningIdentity().capture(c, { seed }, { c })
        rejected { signer("other-device", 1, "n") }
        val unavailable = SessionSigningIdentity().capture(c, { seed }, { error("secret") })
        rejected { unavailable(c.deviceId, 1, "n") }
    }
    @Test fun credentialPersistenceFailureAndLostBindingStopInstallation() {
        val c = credentials()
        val failing = object : cn.worktool.open.core.protocol.DeviceCredentialStore {
            override fun save(credentials: DeviceCredentials) { error("synthetic-sensitive-error") }
            override fun load(): DeviceCredentials? = null
            override fun clear() { fail("Must not clear historical credentials") }
        }
        rejected { persistPairedCredentials(failing, c) }
        val lostBinding = object : cn.worktool.open.core.protocol.DeviceCredentialStore {
            override fun save(credentials: DeviceCredentials) { }
            override fun load() = c.copy(pairedSigningPublicKeyHex = null)
            override fun clear() { fail("Must not clear historical credentials") }
        }
        rejected { persistPairedCredentials(lostBinding, c) }
        val memory = cn.worktool.open.core.protocol.InMemoryDeviceCredentialStore()
        persistPairedCredentials(memory, c)
        assertEquals(c, memory.load())
    }

    @Test fun renewedCredentialsSurviveRestartAndKeepTheSameSigningIdentity() {
        val store = cn.worktool.open.core.protocol.InMemoryDeviceCredentialStore()
        val old = credentials()
        store.save(old)
        val identity = SessionSigningIdentity()
        val signer = identity.capture(old, { seed }, store::load)
        val commit = identity.rotationCommitter(store)
        val renewed = old.copy(tokenVersion = 4, deviceTokenHex = "02".repeat(32),
            sessionId = "renewed-session", wsPath = "/renewed-session")
        commit(old, renewed)
        assertEquals(renewed, store.load())
        assertTrue(signer(old.deviceId, 20, "after-renewal").isNotEmpty())
        val restarted = SessionSigningIdentity().capture(store.load()!!, { seed }, store::load)
        assertTrue(restarted(old.deviceId, 30, "after-restart").isNotEmpty())
        identity.invalidate()
        rejected { commit(renewed, renewed.copy(tokenVersion = 5)) }
        assertEquals(renewed, store.load())
    }

    @Test fun reliableRenewalCommitsOnlyTheCurrentResponseToTheCurrentIdentity() {
        val old = credentials()
        val next = old.copy(tokenVersion = old.tokenVersion + 1, deviceTokenHex = "28".repeat(32))
        val binding = cn.worktool.open.core.protocol.pair.RecoveryBindingGrant(
            "ab".repeat(32), old.deviceId, "cd".repeat(32), next.tokenVersion, old.tokenVersion,
        )
        for (stop in listOf("before-commit", "during-save", "replacement", "uncertain", "current")) {
            var stored: DeviceCredentials? = old
            var active = true
            var calls = 0
            val store = object : cn.worktool.open.core.protocol.DeviceCredentialStore {
                override fun load() = stored
                override fun save(credentials: DeviceCredentials) {
                    stored = credentials
                    if (stop == "during-save") active = false
                }
                override fun clear() { fail("No credential deletion") }
            }
            val signer = SessionSigningIdentity()
            signer.capture(old, { seed }, store::load)
            val commit = signer.recoveryRotationCommitter(store, current = { active }) { previous, renewed, grant, owns ->
                calls++
                assertEquals(old, previous)
                assertEquals(next, renewed)
                assertEquals(next, store.load())
                assertEquals(binding, grant)
                assertTrue(owns())
                stop == "current"
            }
            if (stop == "before-commit") active = false
            if (stop == "replacement") stored = old.copy(deviceTokenHex = "77".repeat(32))
            when (stop) {
                "before-commit", "replacement" -> {
                    rejected { commit(old, next, binding) }
                    assertTrue(store.load() != next)
                    assertEquals(0, calls)
                }
                else -> {
                    assertEquals(stop == "current", commit(old, next, binding))
                    assertEquals(next, store.load())
                    assertEquals(if (stop == "during-save") 0 else 1, calls)
                    rejected { commit(old, next, binding) }
                }
            }
        }
    }

    @Test fun lostCredentialWriteCannotAdvanceTheSigningBinding() {
        val old = credentials()
        val store = object : cn.worktool.open.core.protocol.DeviceCredentialStore {
            override fun load() = old
            override fun save(credentials: DeviceCredentials) {}
            override fun clear() {}
        }
        val identity = SessionSigningIdentity()
        identity.capture(old, { seed }, store::load)
        val commit = identity.rotationCommitter(store)
        rejected { commit(old, old.copy(tokenVersion = 4, deviceTokenHex = "02".repeat(32))) }
    }

    @Test fun diagnosticsExposeOnlyStageAndExceptionClass() {
        val messages = mutableListOf<String>()
        val c = credentials()
        val signer = SessionSigningIdentity().capture(c, { error("private-seed-body") }, { c }, messages::add)
        assertEquals(listOf("Signing identity unavailable stage=seed-storage error=IllegalStateException"), messages)
        rejected { signer(c.deviceId, 1, "n") }
        assertTrue(messages.none { it.contains("private-seed-body") || it.contains(seed) })
    }
}
