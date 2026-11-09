package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.protocol.android.AndroidRecoveryInstallation
import cn.worktool.open.core.protocol.android.RecoveryInstallationCoordinator
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.pair.PairRequest
import cn.worktool.open.core.protocol.pair.RecoveryPairingClient

/** Separate from the executing SessionRuntime: never publishes to legacy credentials or starts WS.
 * Caller must already have approval for the pairing/renewal and existing signing capability.
 * No key generation, credential fallback, old-history import or automatic retry exists here.
 */
internal class RecoveryReadOnlyRuntime(private val context: Context, private val enabled: Boolean = false) {
    private var coordinator: RecoveryInstallationCoordinator? = null
    private var installed: RecoveryInstallationCoordinator.Installed? = null
    private var pending = false
    private var serial = 0L
    enum class Result { READY, DISABLED, UNAVAILABLE, STALE, COMMIT_UNKNOWN }

    /** Invoke on a worker only. beginPairing checks existing key/storage BEFORE contacting server. */
    fun pair(origin: String, approvedRequest: PairRequest): Result = run(false, origin) { _, client ->
        client.pair(approvedRequest)
    }
    fun renew(origin: String, approvedSigningKey: Ed25519Keys.SigningKey): Result = run(true, origin) { attempt, client ->
        val predecessor = attempt.renewalPredecessor ?: error("No trusted predecessor")
        require(predecessor.origin == origin)
        client.renew(predecessor, approvedSigningKey)
    }
    private fun run(renewal: Boolean, origin: String,
        request: (RecoveryInstallationCoordinator.Attempt, RecoveryPairingClient) -> cn.worktool.open.core.protocol.pair.AuthenticatedRecoveryGrant): Result {
        val owner: RecoveryInstallationCoordinator
        val attempt: RecoveryInstallationCoordinator.Attempt
        val ticket: Long
        synchronized(this) {
            if (!enabled) return Result.DISABLED
            installed = null
            ticket = ++serial
            val prepared = prepareRecoveryEntry(
                open = { coordinator ?: AndroidRecoveryInstallation.openCandidate(context).also { coordinator = it } },
                begin = { if (renewal) it.beginRenewal() else it.beginPairing() },
                invalidate = { invalidate() },
            ) ?: return Result.UNAVAILABLE
            owner = prepared.first
            attempt = prepared.second
            pending = true
        }
        val grant = try { request(attempt, RecoveryPairingClient(origin)) } catch (_: Exception) {
            synchronized(this) {
                if (serial != ticket) return Result.STALE
                pending = false; owner.invalidate(); return Result.UNAVAILABLE
            }
        }
        synchronized(this) {
            if (serial != ticket || !pending) return Result.STALE
            pending = false
            return when (val result = owner.install(attempt, grant)) {
                is RecoveryInstallationCoordinator.Outcome.Ready -> {
                    installed = result.installation
                    Result.READY
                }
                RecoveryInstallationCoordinator.Outcome.CommitUnknown -> Result.COMMIT_UNKNOWN
                RecoveryInstallationCoordinator.Outcome.Stale -> Result.STALE
                RecoveryInstallationCoordinator.Outcome.Unavailable -> Result.UNAVAILABLE
            }
        }
    }
    @Synchronized fun source(): RecoveryHistorySource? {
        val owner = coordinator ?: return null
        val snapshot = installed ?: return null
        if (!owner.isCurrent(snapshot)) { installed = null; return null }
        return InstalledRecoveryHistorySource(context, owner, snapshot)
    }
    @Synchronized fun cancelPending() { if (pending) invalidate() }
    @Synchronized fun invalidate() { serial++; pending = false; installed = null; coordinator?.invalidate() }
}

/** Production gate stays false until platform acceptance AND approved key provisioning exist. */
internal object RecoveryReadOnlyRuntimeHolder {
    private var instance: RecoveryReadOnlyRuntime? = null
    @Synchronized fun get(context: Context): RecoveryReadOnlyRuntime = instance
        ?: RecoveryReadOnlyRuntime(context.applicationContext).also { instance = it }
    @Synchronized fun invalidate() { instance?.invalidate() }
}
