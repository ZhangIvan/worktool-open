package cn.worktool.open.app

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Bounded startup work; completion is dispatched, never waits on the UI caller. */
internal class BackgroundPreparation<T>(
    private val worker: Executor,
    private val dispatch: (() -> Unit) -> Unit,
) {
    private val lock = Any()
    private var busy = false
    private var closed = false

    fun start(load: () -> T, complete: (Result<T>) -> Unit): Boolean {
        synchronized(lock) {
            if (closed || busy) return false
            busy = true
        }
        fun finish(result: Result<T>) = dispatch {
            val deliver = synchronized(lock) { busy = false; !closed }
            if (deliver) complete(result)
        }
        try {
            worker.execute { finish(runCatching(load)) }
        } catch (error: RejectedExecutionException) {
            finish(Result.failure(error))
        }
        return true
    }

    fun close() = synchronized(lock) { closed = true }
}

/** One running preparation plus one pending Activity, not a thread per recreation. */
internal object ActivityPreparationWorker : Executor {
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        { task -> Thread(task, "wt-ui-prepare").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    override fun execute(command: Runnable) = worker.execute(command)
}
