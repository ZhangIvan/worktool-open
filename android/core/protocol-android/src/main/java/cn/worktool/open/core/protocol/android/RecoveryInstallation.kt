package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.pair.AuthenticatedRecoveryGrant
import cn.worktool.open.core.protocol.pair.RecoveryRenewalPredecessor

internal data class RecoveryOwner(val origin: String, val realm: String, val deviceId: String,
    val pairing: String, val tokenVersion: Int) {
    fun samePair(other: RecoveryOwner) = origin == other.origin && realm == other.realm &&
        deviceId == other.deviceId && pairing == other.pairing
}

/** Only the application-controlled preparer constructs a usable partition. */
internal data class PreparedRecoveryPartition(val id: String, val owner: RecoveryOwner) {
    init { require(id.matches(Regex("[0-9a-f]{32}"))) }
    val fileName get() = "worktool_bound_reliable_v1_$id.db"
}

internal data class RecoveryInstallationRecord(val generation: Long, val credentials: DeviceCredentials,
    val owner: RecoveryOwner, val partitions: List<PreparedRecoveryPartition>,
    val keyReference: String = "credential-key-v1")

internal enum class RecoveryCommit { COMMITTED, CONFLICT, UNKNOWN }
internal data class RecoveryInstallationGrant(val origin: String, val credentials: DeviceCredentials,
    val realm: String, val deviceId: String, val pairing: String, val tokenVersion: Int, val predecessor: Int)

/** Adapter boundary, never exposed as caller-supplied paths/owner strings. */
internal interface RecoveryInstallationPort {
    fun load(): RecoveryInstallationRecord?
    fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition
    fun commit(expectedGeneration: Long, record: RecoveryInstallationRecord): RecoveryCommit
    fun keyReference(): String = "credential-key-v1"
    fun close() {}
}

/**
 * Candidate state machine, not wired into sessions. This factory does not exist
 * on the legacy store. Persisted records are candidates until a new authenticated
 * grant is reconciled and successfully installed by this coordinator.
 */
class RecoveryInstallationCoordinator internal constructor(private val port: RecoveryInstallationPort) : AutoCloseable {
    class Attempt internal constructor(internal val authority: Any, internal val serial: Long, internal val prior: RecoveryInstallationRecord?,
        internal val renewal: Boolean) {
        val renewalPredecessor: RecoveryRenewalPredecessor?
            get() = prior?.takeIf { renewal }?.let { record -> object : RecoveryRenewalPredecessor {
                override val origin = record.owner.origin
                override val credentials = record.credentials
                override val realm = record.owner.realm
                override val pairingIncarnation = record.owner.pairing
            } }
    }
    class Installed internal constructor(internal val record: RecoveryInstallationRecord) {
        @Volatile internal var revoked = false
        internal var currentness: (() -> Boolean)? = null
        internal fun checkCurrent() = !revoked && currentness?.invoke() == true
        val generation get() = record.generation
        val credentials get() = record.credentials
        val origin get() = record.owner.origin
        val partitionCount get() = record.partitions.size
    }
    sealed class Outcome {
        class Ready(val installation: Installed) : Outcome()
        object Stale : Outcome()
        object Unavailable : Outcome()
        object CommitUnknown : Outcome()
    }

    private var serial = 0L
    private val authority = Any()
    private var poisoned = false
    private var active: Installed? = null

    /** Obtain BEFORE starting network pairing or renewal; revokes old callbacks. */
    @Synchronized fun beginPairing(): Attempt = begin(false)
    @Synchronized fun beginRenewal(): Attempt = begin(true)
    private fun begin(renewal: Boolean): Attempt {
        check(!poisoned) { "Installation held after uncertain storage outcome" }
        active?.revoked = true; active = null
        check(serial < Long.MAX_VALUE)
        val nextSerial = ++serial
        val prior = port.load()
        if (renewal) check(prior != null) { "No installed predecessor" }
        return Attempt(authority, nextSerial, prior, renewal)
    }

    /** No mutable active credentials are published before known commit success. */
    @Synchronized fun install(attempt: Attempt, grant: AuthenticatedRecoveryGrant): Outcome {
        val assertion = grant.assertion
        return installVerified(attempt, assertion?.let { RecoveryInstallationGrant(grant.origin, grant.credentials,
            it.realm, it.deviceId, it.pairingIncarnation, it.tokenVersion, it.previousTokenVersion) })
    }

    @Synchronized internal fun installVerified(attempt: Attempt, grant: RecoveryInstallationGrant?): Outcome {
        if (poisoned || attempt.authority !== authority || attempt.serial != serial) return Outcome.Stale
        active?.revoked = true; active = null
        if (serial == Long.MAX_VALUE) return Outcome.Unavailable
        serial++ // Consume once, including refusals/failures; never blind-retry a grant.
        grant ?: return Outcome.Unavailable
        val owner = RecoveryOwner(grant.origin, grant.realm, grant.deviceId, grant.pairing, grant.tokenVersion)
        val prior = attempt.prior
        if (grant.credentials.deviceId != owner.deviceId || grant.credentials.tokenVersion != owner.tokenVersion) return Outcome.Unavailable
        if (attempt.renewal) {
            if (prior == null || !owner.samePair(prior.owner) || prior.owner.tokenVersion == Int.MAX_VALUE ||
                owner.tokenVersion != prior.owner.tokenVersion + 1 || grant.predecessor != prior.owner.tokenVersion) return Outcome.Unavailable
        } else if (owner.tokenVersion != 1 || grant.predecessor != 0) return Outcome.Unavailable
        val expected = prior?.generation ?: 0L
        if (expected == Long.MAX_VALUE) return Outcome.Unavailable
        val retained = if (attempt.renewal) prior!!.partitions else emptyList()
        if (retained.size >= 4096) return Outcome.Unavailable // Explicit hold, never silently truncate history.
        val prepared = try { port.prepare(owner) } catch (_: Exception) { return Outcome.Unavailable }
        if (prepared.owner != owner || retained.any { it.id == prepared.id }) return Outcome.Unavailable
        val next = RecoveryInstallationRecord(expected + 1, grant.credentials, owner, retained.toList() + prepared, port.keyReference())
        val result = try { port.commit(expected, next) } catch (_: Exception) { RecoveryCommit.UNKNOWN }
        return when (result) {
            RecoveryCommit.CONFLICT -> Outcome.Stale
            RecoveryCommit.UNKNOWN -> { poisoned = true; Outcome.CommitUnknown }
            RecoveryCommit.COMMITTED -> {
                // A second coordinator may have committed a later generation.
                val current = try { port.load() } catch (_: Exception) { poisoned = true; return Outcome.CommitUnknown }
                if (current != next) return Outcome.Stale
                val published = Installed(next)
                published.currentness = { isCurrent(published) }
                active = published
                Outcome.Ready(published)
            }
        }
    }

    /** Fence every async success/error and every new reader page, not just render. */
    @Synchronized fun isCurrent(snapshot: Installed): Boolean {
        if (poisoned || active !== snapshot || snapshot.revoked) return false
        return try {
            val persisted = port.load() ?: error("Installed record disappeared")
            if (persisted != snapshot.record) {
                snapshot.revoked = true
                active = null
                false
            } else true
        } catch (_: Exception) {
            snapshot.revoked = true
            active = null
            poisoned = true
            false
        }
    }

    @Synchronized fun invalidate() { active?.revoked = true; active = null; if (serial < Long.MAX_VALUE) serial++ else poisoned = true }
    @Synchronized override fun close() { invalidate(); poisoned = true; port.close() }
}
