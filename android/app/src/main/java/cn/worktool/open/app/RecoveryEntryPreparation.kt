package cn.worktool.open.app

/** Preparation boundary shared by the real runtime and isolated fault tests. */
internal fun <O, A> prepareRecoveryEntry(open: () -> O, begin: (O) -> A, invalidate: () -> Unit): Pair<O, A>? {
    return try {
        val owner = open()
        owner to begin(owner)
    } catch (_: Exception) { invalidate(); null }
}

/** Activity uses this exact mapping; retry is explicit, never automatic. */
internal fun canRefreshRecovery(state: RecoveryHistoryController.State): Boolean =
    state is RecoveryHistoryController.State.Ready ||
        (state is RecoveryHistoryController.State.Unavailable && state.retryAllowed)
