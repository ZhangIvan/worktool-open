package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.ExecutionReport
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import kotlinx.serialization.json.JsonObject

/** Explicit terminal consumer. Dimensions come from the same normalized attempt intent.
 * The session owns command identity and selects its fresh local report. The weak
 * identity check does not authenticate attempts when the same intent object is reused.
 * No global snapshot lookup or paused receipt exists.
 * Diagnostic errors discard detail only. Local completion never proves recipient delivery.
 */
fun ExecutionReport.terminalDetailsFor(intent: CommandIntent): JsonObject? = try {
    if (status == ExecutionStatus.PAUSED || commandType != intent.commandType) null
    else {
        val expected = TerminalDetailsCandidate.plan(intent)
        val snapshot = batchCellSnapshot
        if (expected == null || snapshot == null || !snapshot.matches(expected)) null
        else snapshot.toCandidateDetails()
    }
} catch (_: Throwable) { null }
