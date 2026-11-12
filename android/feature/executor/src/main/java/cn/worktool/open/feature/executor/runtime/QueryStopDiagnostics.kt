package cn.worktool.open.feature.executor.runtime

/**
 * Local observations, never evidence that all records were collected.
 * Each stop signal is modeled separately（契约 §三.D：空区域/无滚动进展/重复页/边界/超时分别建模）：
 * - [NOT_REACHED] 读取未发生（导航失败/暂停/异常在首个区域读取前）；
 * - [EMPTY_REGION] 区域读到空内容——可能仍在加载，不是空名单证明；
 * - [SCROLL_REJECTED] 滚动动作未被接纳（边界信号；非真实末页证明）；
 * - [NO_SCROLL_PROGRESS] 滚动被接纳但页面观察与上一页一致（无滚动进展）；
 * - [REPEATED_PAGE] 页面观察与非连续的先前页一致（重复页）；
 * - [PAGE_BUDGET_EXHAUSTED] 页数护栏用尽——失败路径，部分名单作废不外发。
 * 真实末页需要独立的页面级证据（未校准），以上任何信号都不构成完整性证明。
 */
enum class QueryStopReason { NOT_REACHED, EMPTY_REGION, SCROLL_REJECTED, NO_SCROLL_PROGRESS, REPEATED_PAGE, PAGE_BUDGET_EXHAUSTED }

/** Immutable, content-free attempt snapshot. No names, exceptions, or caller metadata. */
data class QueryStopDiagnostics(
    val reason: QueryStopReason,
    /** Completed scoped list reads, including empty/repeated views, not distinct pages. */
    val observedPages: Int,
)
