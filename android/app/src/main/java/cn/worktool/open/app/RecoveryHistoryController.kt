package cn.worktool.open.app

import cn.worktool.open.core.protocol.android.AndroidRecoveryHistoryReader.Entry

/** Read-only presentation port. No credentials, paths, send or mutation API. */
internal interface RecoveryHistorySource {
    val partitionCount: Int
    fun isCurrent(): Boolean
    fun read(partition: Int, cursor: Any?): RecoveryHistoryPage
}
internal data class RecoveryHistoryPage(val partition: Int, val partitionCount: Int,
    val matchingCount: Int, val entries: List<Entry>, val next: Any?)

/** All calls and callback deliveries are serialized by this monitor. Workers only read. */
internal class RecoveryHistoryController(
    private val work: (() -> Unit) -> Unit,
    private val deliver: (() -> Unit) -> Unit,
    private val render: (State) -> Unit,
) {
    sealed class State {
        data class Unavailable(val reason: String, val retryAllowed: Boolean = false) : State()
        object Loading : State()
        data class Ready(val page: RecoveryHistoryPage) : State()
    }
    private var serial = 0L
    private var source: RecoveryHistorySource? = null
    private var page: RecoveryHistoryPage? = null
    private var visible = false
    private var selectedPartition = 0

    @Synchronized fun enter(enabled: Boolean = false, installedSource: RecoveryHistorySource? = null) {
        leave()
        visible = true
        source = if (enabled) installedSource else null
        if (source == null) {
            render(State.Unavailable("Disabled: no trusted installed recovery identity. Legacy history is not adopted."))
        } else refresh(0)
    }

    @Synchronized fun refresh(partition: Int = selectedPartition) = request(partition, null)
    @Synchronized fun next() {
        val previous = page ?: return
        val cursor = previous.next ?: return
        request(previous.partition, cursor)
    }
    @Synchronized fun partition(delta: Int) {
        val previous = page ?: return
        val index = previous.partition + delta
        if (index in 0 until previous.partitionCount) request(index, null)
    }
    @Synchronized fun leave() { serial++; visible = false; source = null; page = null; selectedPartition = 0 }
    @Synchronized fun invalidate() {
        val wasVisible = visible
        leave()
        if (wasVisible) render(State.Unavailable("Recovery identity changed or unavailable. Reopen after trusted installation."))
    }
    @Synchronized fun checkCurrent() {
        if (visible && source != null && !current(source!!)) invalidate()
    }
    private fun current(s: RecoveryHistorySource) = try { s.isCurrent() } catch (_: Exception) { false }

    private fun request(partition: Int, cursor: Any?) {
        val s = source ?: return
        if (!visible || !current(s) || partition !in 0 until s.partitionCount) { invalidate(); return }
        selectedPartition = partition
        val request = ++serial
        page = null // Double-click cannot reuse the old cursor while loading.
        render(State.Loading)
        work {
            val allowed = synchronized(this) { visible && serial == request && source === s }
            if (!allowed) return@work
            val result = runCatching {
                check(current(s))
                s.read(partition, cursor).also {
                    check(it.partition == partition && it.partitionCount == s.partitionCount)
                    check(it.matchingCount >= it.entries.size && it.entries.size <= 100)
                }
            }
            deliver {
                synchronized(this) {
                    if (!visible || serial != request || source !== s) return@synchronized
                    if (!current(s)) { invalidate(); return@synchronized }
                    result.fold(onSuccess = { page = it; render(State.Ready(it)) }, onFailure = {
                        page = null
                        render(State.Unavailable("Recovery read unavailable. No empty-history or non-execution inference.", retryAllowed = true))
                    })
                }
            }
        }
    }
}
