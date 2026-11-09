package cn.worktool.open.feature.executor.runtime

/** Local observations, never evidence that all records were collected. */
enum class QueryStopReason { NOT_REACHED, EMPTY_REGION, SCROLL_REJECTED, PAGE_BUDGET_EXHAUSTED }

/** Immutable, content-free attempt snapshot. No names, exceptions, or caller metadata. */
data class QueryStopDiagnostics(
    val reason: QueryStopReason,
    /** Completed scoped list reads, including empty/repeated views, not distinct pages. */
    val observedPages: Int,
)
