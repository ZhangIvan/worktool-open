package cn.worktool.open.app

/** No storage or Android work in construction. A snapshot is usable only for its write revision. */
internal class SecurityConfigurationGate(
    private val load: () -> SecurityGatesSnapshot,
    private val revision: () -> Long?,
) {
    @Volatile private var loaded: Pair<Long, SecurityGatesSnapshot>? = null
    @Volatile var failure: Boolean = false
        private set
    fun snapshot(): SecurityGatesSnapshot? = loaded?.takeIf { it.first == revision() }?.second
    fun version(): Long? = loaded?.first?.takeIf { it == revision() }
    fun refresh(): Boolean {
        val before = revision() ?: return false
        return try {
            val value = load()
            require(value.expiredTtlHours > 0 && value.retryCount in 0..5)
            if (revision() != before) return false
            loaded = before to value
            failure = false
            true
        } catch (_: Exception) {
            loaded = null
            failure = true
            false
        }
    }
}

/** Serial bounded writes, no disk I/O under the state monitor or on the UI caller. */
internal class SecurityConfigurationWriteQueue(
    private val execute: (Runnable) -> Unit,
    private val afterWrite: () -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var pending = 0
    private var failed = false
    fun revision(): Long? = synchronized(lock) { generation.takeIf { pending == 0 && !failed } }
    fun diagnostic(): String? = synchronized(lock) {
        when { pending > 0 -> "安全配置正在保存，业务执行暂停"; failed -> "安全配置保存失败，业务执行关闭；请重新保存设置"; else -> null }
    }
    fun submit(write: () -> Boolean) {
        synchronized(lock) { if (pending == 0) failed = false; generation++; pending++ }
        try {
            execute(Runnable {
                val ok = runCatching(write).getOrDefault(false)
                synchronized(lock) { generation++; pending--; failed = failed || !ok }
                afterWrite()
            })
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(lock) { generation++; pending--; failed = true }
        }
    }
}

internal object SecurityConfigurationWrites {
    private val worker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
        java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue<Runnable>(16),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "wt-security-settings").apply { isDaemon = true } })
    private val queue = SecurityConfigurationWriteQueue(worker::execute) {
        SessionRuntimeHolder.peek()?.reloadSecurityConfiguration()
    }
    fun revision(): Long? = queue.revision()
    fun diagnostic(): String? = queue.diagnostic()
    fun submit(write: () -> Boolean) = queue.submit(write)
}
