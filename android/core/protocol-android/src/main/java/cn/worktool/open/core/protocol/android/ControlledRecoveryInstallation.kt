package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.crypto.X25519
import cn.worktool.open.core.protocol.pair.*
import java.util.UUID

internal enum class IndependentPhase { NEW, PENDING, READY, RETIRED }
internal data class IndependentRecoveryState(val id: String, val revision: Long, val origin: String,
    val seed: String, val publicKey: String, val phase: IndependentPhase,
    val operation: String? = null, val record: RecoveryInstallationRecord? = null) {
    val keyReference get() = "worktool.recovery.v2.$id"
    val deviceId get() = "recovery-$id"
    override fun toString() = "IndependentRecoveryState(redacted)"
    fun signingKey(): Ed25519Keys.SigningKey {
        require(seed.matches(Regex("[0-9a-f]{64}")))
        return Ed25519Keys.resolve(persistedFallbackSeedHex = seed).also {
            check(it.publicHex == publicKey && it.signCapable)
        }
    }
    fun validate() {
        require(id.matches(Regex("[0-9a-f]{32}")) && revision > 0)
        require(RecoveryPairingClient(origin).canonicalOrigin == origin) // Exact canonical HTTPS, no request.
        signingKey()
        require((phase == IndependentPhase.PENDING) == (operation != null))
        operation?.let { require(it.matches(Regex("[0-9a-f]{32}"))) }
        record?.let {
            RecoveryRecordCodec.validate(it)
            require(it.keyReference == keyReference && it.owner.origin == origin && it.credentials.deviceId == deviceId)
            require(it.credentials.pairedSigningPublicKeyHex == publicKey)
        }
        if (phase == IndependentPhase.READY) require(record != null)
        if (phase == IndependentPhase.NEW) require(record == null)
    }
}

/** All writes are durable CAS transactions; create exclusively reserves the ONE independent domain.
 * No reset/delete/import operation. Missing or partial existing storage throws, never returns null. */
internal interface IndependentRecoveryStore {
    fun read(): IndependentRecoveryState?
    fun create(origin: String): IndependentRecoveryState
    fun compareAndSet(expected: IndependentRecoveryState, next: IndependentRecoveryState): Boolean
    fun prepare(state: IndependentRecoveryState, owner: RecoveryOwner): PreparedRecoveryPartition
}

/** Only the fixed HTTPS production adapter or module-internal synthetic tests implement this port. */
internal interface IndependentRecoveryTransport {
    fun pair(origin: String, request: PairRequest): RecoveryInstallationGrant?
    fun renew(previous: RecoveryRenewalPredecessor, signingKey: Ed25519Keys.SigningKey): RecoveryInstallationGrant?
}
internal class HttpsIndependentRecoveryTransport : IndependentRecoveryTransport {
    private fun grant(g: AuthenticatedRecoveryGrant): RecoveryInstallationGrant? = g.assertion?.let {
        RecoveryInstallationGrant(g.origin, g.credentials, it.realm, it.deviceId, it.pairingIncarnation,
            it.tokenVersion, it.previousTokenVersion)
    }
    override fun pair(origin: String, request: PairRequest) = grant(RecoveryPairingClient(origin).pair(request))
    override fun renew(previous: RecoveryRenewalPredecessor, signingKey: Ed25519Keys.SigningKey) =
        grant(RecoveryPairingClient(previous.origin).renew(previous, signingKey))
}

/** Controlled worker-only submission entry. Never starts a session or imports an old key.
 * The gate is false by default. Constructing it is side-effect free. Every request is explicit.
 * Cancellation fences LOCAL commit only; a transmitted request cannot be recalled.
 */
class ControlledRecoveryInstallation internal constructor(private val store: IndependentRecoveryStore,
    private val transport: IndependentRecoveryTransport, private val enabled: Boolean = false,
    private val ephemeralPublic: () -> String = { Hex.encode(X25519.publicRaw(X25519.generateKeyPair().public)) }) {
    enum class Result { READY, DISABLED, BUSY, UNAVAILABLE, HELD, CANCELLED, RETIRED }
    /** One explicit UI action, permanently cancelled on leaving its originating screen. */
    class Submission {
        private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        fun cancel() { cancelled.set(true) }
        internal fun claim() = !cancelled.get() && used.compareAndSet(false, true)
        internal fun isCurrent() = !cancelled.get()
    }
    class Capability internal constructor(val coordinator: RecoveryInstallationCoordinator,
        val installation: RecoveryInstallationCoordinator.Installed)
    private val lock = Any()
    private var running = false
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var held = false
    @Volatile private var capability: Capability? = null

    /** Origin and one-time pairing code are entered explicitly; device/key identity is generated here. */
    fun submitPair(origin: String, pairingCode: String, deviceName: String? = null, submission: Submission = Submission()): Result =
        submit(false, origin, pairingCode, deviceName, submission)
    /** No caller supplied credentials, origin or signing key can enter renewal. */
    fun submitRenew(submission: Submission = Submission()): Result = submit(true, null, null, null, submission)

    private fun submit(renew: Boolean, origin: String?, code: String?, name: String?, submission: Submission): Result {
        synchronized(lock) {
            if (!enabled) return Result.DISABLED
            if (running) return Result.BUSY
            if (held) return Result.HELD
            if (!submission.claim()) return Result.CANCELLED
            running = true; cancelled.set(false)
        }
        var reserved = false
        try {
            val existing = store.read()?.also { it.validate() }
            if (existing?.phase == IndependentPhase.RETIRED) return Result.RETIRED
            if (existing?.phase == IndependentPhase.PENDING || existing?.phase == IndependentPhase.NEW) return Result.HELD
            val state = if (renew) {
                val previous = existing ?: return Result.UNAVAILABLE
                // A complete authenticated READY record permits a NEW explicit renewal after restart.
                // This never replays an old operation or publishes a loaded history capability.
                previous
            } else {
                if (existing != null) return Result.HELD // Re-pair is deliberately unsupported.
                RecoveryPairingClient(requireNotNull(origin))
                // Validate input before persistent key provisioning.
                val probe = PairRequest(requireNotNull(code), "recovery-" + "0".repeat(32), name,
                    "a".repeat(64), "b".repeat(64))
                require(PairSchemas.validateRequest(probe).isEmpty())
                synchronized(lock) { if (cancelled.get() || !submission.isCurrent()) return Result.CANCELLED }
                store.create(RecoveryPairingClient(origin).canonicalOrigin).also { it.validate(); check(store.read() == it) }
            }
            val signing = state.signingKey()
            val request = if (!renew) PairRequest(requireNotNull(code), state.deviceId, name,
                signing.publicHex, ephemeralPublic()).also { require(PairSchemas.validateRequest(it).isEmpty()) } else null
            val pending = state.copy(revision = Math.addExact(state.revision, 1), phase = IndependentPhase.PENDING,
                operation = UUID.randomUUID().toString().replace("-", ""))
            synchronized(lock) {
                if (cancelled.get() || !submission.isCurrent()) { held = true; return Result.CANCELLED }
                capability?.coordinator?.invalidate(); capability = null
                // Cross-process CAS, NOT this monitor, is the network submission reservation.
                if (!store.compareAndSet(state, pending)) { held = true; return Result.HELD }
                reserved = true
                check(store.read() == pending) // Must prove durable reservation before any network.
            }
            val port = object : RecoveryInstallationPort {
                override fun keyReference() = pending.keyReference
                override fun load(): RecoveryInstallationRecord? {
                    val now = store.read() ?: error("Independent installation missing")
                    now.validate()
                    check(now.id == pending.id && now.publicKey == pending.publicKey)
                    check(now.phase == IndependentPhase.READY || (now.phase == IndependentPhase.PENDING && now.operation == pending.operation))
                    return now.record
                }
                override fun prepare(owner: RecoveryOwner) = store.prepare(pending, owner)
                override fun commit(expectedGeneration: Long, record: RecoveryInstallationRecord): RecoveryCommit {
                    // Preparation may take time. Cancellation before the actual CAS must remain PENDING.
                    // Once compareAndSet has begun, cancellation cannot promise rollback.
                    if (cancelled.get() || !submission.isCurrent()) return RecoveryCommit.CONFLICT
                    if ((pending.record?.generation ?: 0) != expectedGeneration) return RecoveryCommit.CONFLICT
                    val next = pending.copy(revision = Math.addExact(pending.revision, 1), phase = IndependentPhase.READY,
                        operation = null, record = record)
                    next.validate()
                    return if (store.compareAndSet(pending, next)) RecoveryCommit.COMMITTED else RecoveryCommit.CONFLICT
                }
            }
            val coordinator = RecoveryInstallationCoordinator(port)
            val attempt = if (renew) coordinator.beginRenewal() else coordinator.beginPairing()
            synchronized(lock) { if (cancelled.get() || !submission.isCurrent()) { held = true; return Result.CANCELLED } }
            val grant = if (renew) transport.renew(requireNotNull(attempt.renewalPredecessor), signing)
                else transport.pair(state.origin, requireNotNull(request))
            synchronized(lock) {
                if (cancelled.get() || !submission.isCurrent()) { held = true; coordinator.invalidate(); return Result.CANCELLED }
                val result = coordinator.installVerified(attempt, grant)
                if (cancelled.get() || !submission.isCurrent()) {
                    coordinator.invalidate(); held = true; return Result.CANCELLED
                }
                if (result !is RecoveryInstallationCoordinator.Outcome.Ready) { held = true; return Result.HELD }
                val current = requireNotNull(store.read()).also { it.validate() }
                check(current.phase == IndependentPhase.READY && current.record == result.installation.record)
                if (cancelled.get() || !submission.isCurrent()) { coordinator.invalidate(); held = true; return Result.CANCELLED }
                capability = Capability(coordinator, result.installation)
                return Result.READY
            }
        } catch (_: Exception) {
            synchronized(lock) { held = true; capability?.coordinator?.invalidate(); capability = null }
            return if (reserved) Result.HELD else Result.UNAVAILABLE
        } finally { synchronized(lock) { running = false } }
    }

    /** Worker only: this accessor performs strict disk/key validation, never creates or activates. */
    fun currentCredentials(): cn.worktool.open.core.protocol.DeviceCredentials? {
        synchronized(lock) {
            if (!enabled || held || cancelled.get() || running) return null
            return try {
                val state = store.read() ?: return null
                state.validate()
                state.record?.credentials?.takeIf { state.phase == IndependentPhase.READY }
            } catch (_: Exception) {
                held = true; capability?.installation?.revoked = true; capability = null
                null
            }
        }
    }
    /** Worker only. No SQLite/Keystore currentness check belongs on the UI thread. */
    fun currentCapability(): Capability? = synchronized(lock) {
        capability?.takeIf { !cancelled.get() && !held && it.coordinator.isCurrent(it.installation) }
    }
    /** Non-blocking UI delivery fence. Disk currentness must already have been checked by the worker.
     * This is local revocation only, not cross-process real-time notification. */
    fun isLocallyCurrent(snapshot: Capability): Boolean = enabled && !held && !cancelled.get() &&
        capability === snapshot && !snapshot.installation.revoked
    fun cancel() { cancelled.set(true); capability?.installation?.revoked = true }
    /** Permanent logical retirement only. No key/file deletion or historical retention policy. */
    fun retire(submission: Submission = Submission()): Result = synchronized(lock) {
        if (!enabled) return Result.DISABLED
        if (!submission.claim()) return Result.CANCELLED
        if (running) return Result.BUSY // Pending/unknown facts are never erased by retirement.
        val state = try { store.read() } catch (_: Exception) { return Result.HELD } ?: return Result.UNAVAILABLE
        if (state.phase == IndependentPhase.PENDING) return Result.HELD
        if (state.phase == IndependentPhase.RETIRED) return Result.RETIRED
        if (!submission.isCurrent()) return Result.CANCELLED
        cancel(); held = true
        try {
            val retired = state.copy(revision = Math.addExact(state.revision, 1), phase = IndependentPhase.RETIRED)
            if (store.compareAndSet(state, retired) && store.read() == retired) Result.RETIRED else Result.HELD
        } catch (_: Exception) { Result.HELD }
    }
}
