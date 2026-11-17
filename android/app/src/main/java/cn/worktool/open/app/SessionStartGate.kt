package cn.worktool.open.app

/** Only memory operations and activation belong under this lock, never preparation/storage. */
internal class SessionStartGate {
    private val lock = Any()
    private var generation = 0L
    private var pending = false
    private var pendingOwner: Any? = null
    private var stopDepth = 0
    private var restoreAllowed = true
    private var revoked = false
    private var completionObserver: (() -> Unit)? = null
    /** Latest service request observes the same preparation, including UI-owned preparation. */
    fun observePendingCompletion(observer: () -> Unit): Boolean = synchronized(lock) {
        if (!pending) false else { completionObserver = observer; true }
    }
    fun ifIdle(available: () -> Boolean, action: () -> Unit) = synchronized(lock) {
        if (!pending && available()) action()
    }
    fun request(restore: Boolean = false, owner: Any? = null, replacePending: Boolean = false,
        after: Long? = null, available: () -> Boolean = { true }): Long? = synchronized(lock) {
        if (after != null && after != generation) return@synchronized null
        if ((pending && !replacePending) || stopDepth > 0 || (restore && !restoreAllowed)) return@synchronized null
        if (revoked && (restore || !replacePending)) return@synchronized null
        if (!available()) return@synchronized null
        if (replacePending && !restore) revoked = false
        pending = true
        pendingOwner = owner
        if (!restore) restoreAllowed = true
        ++generation
    }
    fun valid(ticket: Long): Boolean = synchronized(lock) { ticket == generation && stopDepth == 0 }
    fun observe(ticket: Long, action: () -> Unit) = synchronized(lock) {
        if (ticket == generation && stopDepth == 0) action()
    }
    fun pending(): Boolean = synchronized(lock) { pending }
    fun current(ticket: Long): Boolean = synchronized(lock) { pending && ticket == generation }
    fun activate(ticket: Long, action: () -> Unit): Boolean = synchronized(lock) {
        if (!pending || ticket != generation) return@synchronized false
        try { action(); true } finally { pending = false }
    }
    fun finish(ticket: Long) {
        val notify = synchronized(lock) {
            if (ticket != generation) null else {
                pending = false
                completionObserver.also { completionObserver = null }
            }
        }
        notify?.invoke()
    }
    fun cancelPending(owner: Any? = null) {
        val notify = synchronized(lock) {
            if (!pending || pendingOwner !== owner) null else {
                generation++; pending = false
                completionObserver.also { completionObserver = null }
            }
        }
        notify?.invoke()
    }
    fun retire(ticket: Long, detach: () -> Unit): Long? = synchronized(lock) {
        if (ticket != generation || stopDepth > 0) return@synchronized null
        generation++; pending = false; restoreAllowed = false; revoked = true; completionObserver = null
        detach()
        generation
    }
    /** Do not let an expired callback displace a newer task in the bounded startup queue. */
    fun enqueueRenewal(expected: Long, submit: (() -> Unit) -> Unit, work: () -> Unit) =
        observe(expected) { submit(work) }

    /** The runtime calls this on its startup worker, with no transport lock held. */
    fun finishRenewal(
        expected: Long,
        replacementReady: Boolean,
        retireCurrent: (Long) -> Long?,
        available: () -> Boolean,
        held: (Long) -> Unit,
        start: (Long) -> Unit,
    ) {
        val stopped = retireCurrent(expected) ?: return
        if (!replacementReady) {
            observe(stopped) { held(stopped) }
            return
        }
        val replacement = request(after = stopped, available = available) ?: return
        observe(replacement) { start(replacement) }
    }

    fun endStop() = synchronized(lock) { if (stopDepth > 0) stopDepth-- }
    fun cancel(suppressRestore: Boolean = true, expected: Long? = null, detach: () -> Unit = {}): Long? = synchronized(lock) {
        if (expected != null && (expected != generation || stopDepth != 0)) return@synchronized null
        generation++; pending = false; stopDepth++; completionObserver = null
        if (suppressRestore) restoreAllowed = false
        detach()
        generation
    }
}
