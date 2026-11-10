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
    fun request(restore: Boolean = false, owner: Any? = null, replacePending: Boolean = false, available: () -> Boolean = { true }): Long? = synchronized(lock) {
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
    fun finish(ticket: Long) = synchronized(lock) { if (ticket == generation) pending = false }
    fun cancelPending(owner: Any? = null) = synchronized(lock) { if (pending && pendingOwner === owner) { generation++; pending = false } }
    fun retire(ticket: Long, detach: () -> Unit): Long? = synchronized(lock) {
        if (ticket != generation || stopDepth > 0) return@synchronized null
        generation++; pending = false; restoreAllowed = false; revoked = true
        detach()
        generation
    }
    fun endStop() = synchronized(lock) { if (stopDepth > 0) stopDepth-- }
    fun cancel(suppressRestore: Boolean = true, detach: () -> Unit = {}) = synchronized(lock) {
        generation++; pending = false; stopDepth++
        if (suppressRestore) restoreAllowed = false
        detach()
    }
}
