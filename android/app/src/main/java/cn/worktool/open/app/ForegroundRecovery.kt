package cn.worktool.open.app

/** Platform promotion failure must neither restore a session nor leave a sticky false-online service. */
internal object ForegroundRecovery {
    fun start(promote: () -> Unit, recover: () -> Boolean, stop: () -> Unit, failed: () -> Unit): Boolean {
        return try {
            promote()
            if (recover()) true else { stop(); false }
        } catch (_: Exception) {
            runCatching(failed)
            runCatching(stop)
            false
        }
    }
}
