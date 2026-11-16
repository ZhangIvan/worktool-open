package cn.worktool.open.feature.executor.runtime

/** Closed vocabulary only: never include platform strings, window IDs or exception details. */
enum class QueryWindowRejection {
    SERVICE_UNAVAILABLE, ACTIVE_ROOT_MISSING, ACTIVE_PACKAGE_MISMATCH, ACTIVE_WINDOW_ID_UNKNOWN,
    NO_FOREGROUND_WINDOW, MULTIPLE_FOREGROUND_WINDOWS, WINDOW_NOT_ACTIVE, WINDOW_NOT_FOCUSED,
    WINDOW_NOT_APPLICATION, WINDOW_ID_MISMATCH, WINDOW_ROOT_MISSING, WINDOW_ROOT_PACKAGE_MISMATCH,
    WINDOW_ROOT_ID_MISMATCH, ACTIVE_ROOT_READ_FAILED, WINDOWS_READ_FAILED, WINDOW_METADATA_READ_FAILED,
    WINDOW_ROOT_READ_FAILED, OBSERVATION_UNAVAILABLE, OBSERVATION_READ_FAILED,
    EXECUTION_CLOSED, EXECUTION_INVALID, STAGE_WINDOW_CHANGED, NODE_WINDOW_CHANGED, NODE_CHANGED,
    NODE_MISSING, NODE_READ_FAILED, NODE_DEPTH_EXCEEDED, NODE_FOREIGN, NODE_NOT_ACTIONABLE,
    ACTION_UNSUPPORTED, ACTION_FAILED, NAVIGATION_INTERRUPTED, NAVIGATION_WAIT_FAILED,
    WINDOW_CONTEXT_CHANGED, WINDOW_OBSERVATION_BUDGET,
}

/** A single adapter observation. Nullable package matches mean missing metadata, never a fallback. */
data class QueryWindowFacts(
    val activePackageMatches: Boolean, val activeWindowId: Int,
    val candidateCount: Int, val active: Boolean, val focused: Boolean,
    val application: Boolean, val windowId: Int,
    val rootPresent: Boolean, val rootPackageMatches: Boolean, val rootWindowId: Int?,
)

object QueryWindowPolicy {
    fun rejection(f: QueryWindowFacts): QueryWindowRejection? = when {
        !f.activePackageMatches -> QueryWindowRejection.ACTIVE_PACKAGE_MISMATCH
        f.activeWindowId < 0 -> QueryWindowRejection.ACTIVE_WINDOW_ID_UNKNOWN
        f.candidateCount == 0 -> QueryWindowRejection.NO_FOREGROUND_WINDOW
        f.candidateCount != 1 -> QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS
        !f.active -> QueryWindowRejection.WINDOW_NOT_ACTIVE
        !f.focused -> QueryWindowRejection.WINDOW_NOT_FOCUSED
        !f.application -> QueryWindowRejection.WINDOW_NOT_APPLICATION
        f.windowId != f.activeWindowId -> QueryWindowRejection.WINDOW_ID_MISMATCH
        !f.rootPresent -> QueryWindowRejection.WINDOW_ROOT_MISSING
        !f.rootPackageMatches -> QueryWindowRejection.WINDOW_ROOT_PACKAGE_MISMATCH
        f.rootWindowId != f.activeWindowId -> QueryWindowRejection.WINDOW_ROOT_ID_MISMATCH
        else -> null
    }
}
