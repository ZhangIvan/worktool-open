package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentialStore
import cn.worktool.open.core.protocol.DeviceCredentials

/** App writers share this lock; all Keystore operations here run on background workers. */
internal object CredentialCommitAuthority {
    private val lock = Any()
    private val revision = java.util.concurrent.atomic.AtomicLong()
    fun revision(): Long = revision.get()
    fun snapshot(store: DeviceCredentialStore): Pair<DeviceCredentials?, Long> = synchronized(lock) {
        store.load() to revision.get()
    }
    /** Actual Android startup callers distinguish absent from unreadable persisted identity. */
    fun snapshot(store: cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore): Pair<DeviceCredentials?, Long> = synchronized(lock) {
        store.loadForRestore() to revision.get()
    }
    /** Acquire before SessionStartGate, never inside it: slow writers cannot make stop wait on Gate. */
    fun <T> withRevision(expected: Long, activate: () -> T): T = synchronized(lock) {
        check(revision.get() == expected) { "Stored startup identity changed" }
        activate()
    }
    fun <T> commit(action: () -> T): T = synchronized(lock) {
        try { action() } finally { revision.incrementAndGet() }
    }
    /** User-confirmed removal only for the exact identity and endpoint the UI loaded. Worker only. */
    fun clearOwnedEndpoint(store: DeviceCredentialStore, expected: DeviceCredentials, expectedRevision: Long,
        expectedEndpoint: String?, readEndpoint: () -> String?, writeEndpoint: () -> Unit): Long = synchronized(lock) {
        check(revision.get() == expectedRevision && sameCredentialIdentity(store.load(), expected) &&
            readEndpoint() == expectedEndpoint) { "Identity or endpoint changed; reload required" }
        try {
            store.clear()
            check(store.load() == null) { "Credential removal unconfirmed" }
            writeEndpoint()
        } finally { revision.incrementAndGet() }
        revision.get()
    }
    fun clearIfMatches(store: DeviceCredentialStore, expected: DeviceCredentials): Long? = synchronized(lock) {
        if (!sameCredentialIdentity(store.load(), expected)) return@synchronized null
        store.clear()
        check(store.load() == null) { "Credential revoke persistence unconfirmed" }
        revision.incrementAndGet()
    }
}

internal fun sameCredentialIdentity(left: DeviceCredentials?, right: DeviceCredentials?): Boolean =
    left != null && right != null &&
        left.deviceId == right.deviceId && left.deviceTokenHex == right.deviceTokenHex &&
        left.tokenVersion == right.tokenVersion && left.sessionId == right.sessionId &&
        left.wsPath == right.wsPath && left.serverX25519PublicKeyHex == right.serverX25519PublicKeyHex &&
        left.pairedSigningPublicKeyHex == right.pairedSigningPublicKeyHex

/** No credential body crosses the UI boundary. */
class CredentialRevocationNotice internal constructor(private val current: () -> Boolean) {
    fun isCurrent(): Boolean = current()
}
