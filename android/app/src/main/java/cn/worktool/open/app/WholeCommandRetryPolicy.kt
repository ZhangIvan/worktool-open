package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.GetDeviceResourceExecutor
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.ExtendedCommandTypes
import cn.worktool.open.feature.executor.runtime.ExecutionReport
import cn.worktool.open.feature.executor.runtime.ExecutionStatus

/** Whole-command retry safety is separate from risk/rate limiting. Unknown evidence denies retry. */
internal object WholeCommandRetryPolicy {
    fun permits(intent: CommandIntent, registry: ExecutorRegistry, report: ExecutionReport): Boolean {
        if (intent !is CommandIntent.GetDeviceResource ||
            intent.commandType != ExtendedCommandTypes.GET_DEVICE_RESOURCE ||
            registry.executorFor(intent.commandType) !is GetDeviceResourceExecutor ||
            report.commandType != intent.commandType || report.status != ExecutionStatus.FAILED ||
            report.errorCode == 0) return false
        val snapshot = GetDeviceResourceExecutor.SNAPSHOT_STEP_ID
        val publish = GetDeviceResourceExecutor.PUBLISH_STEP_ID
        val failed = report.executedSteps.singleOrNull() ?: return false
        return report.plannedStepIds == listOf(snapshot, publish) &&
            report.skippedStepIds == listOf(publish) && report.errorStepId == snapshot &&
            failed.id == snapshot && failed.index == 0 && !failed.succeeded &&
            failed.errorCode == report.errorCode && failed.errorReason == report.errorReason
    }
}
