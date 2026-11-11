package cn.worktool.open.app

/** A promoted service can exist while its session is still preparing and has no transport. */
internal object SessionStopCleanup {
    fun run(transport: (() -> Unit)?, scheduling: () -> Unit, status: () -> Unit, foreground: () -> Unit) {
        transport?.let { runCatching(it) }
        runCatching(scheduling)
        runCatching(status)
        runCatching(foreground)
    }
}
