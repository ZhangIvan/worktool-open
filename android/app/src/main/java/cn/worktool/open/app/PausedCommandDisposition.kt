package cn.worktool.open.app

import cn.worktool.open.feature.executor.runtime.ExecutionReport
import cn.worktool.open.feature.executor.runtime.ExecutionStatus

/** Actual non-reliable pause consumer. Never manufacture a terminal receipt or recovery token. */
internal fun consumePausedCommand(
    report: ExecutionReport,
    ledger: (started: Boolean, outcome: String) -> Unit,
    onDeferred: () -> Unit,
) {
    require(report.status == ExecutionStatus.PAUSED)
    val navigation = report.stopHomeProgress.takeIf { report.commandType == 201 }
    if (navigation != null) {
        // A local 201 attempt cannot be replayed merely by recovering business execution.
        // Empty outcome is the existing unresolved ledger representation, not a new wire status.
        ledger(navigation.pauseAcquired || navigation.pauseAcquisitionUnknown || navigation.backAttempts > 0, "")
    } else {
        ledger(false, "")
        onDeferred()
    }
}
