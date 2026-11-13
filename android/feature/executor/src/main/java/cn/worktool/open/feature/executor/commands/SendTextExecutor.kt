/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules

/**
 * Default 203 remains blocked before effects. A per-command trusted send ([TextSendEvidence]:
 * the strict [TrustedTextSend] core or a reviewed screen-evidence adapter) may only be
 * injected by the reliable session after a durable claim. Shipped registries stay
 * adapter-less (blocked); SessionRuntime provisions the reviewed screen-evidence
 * adapter only for that durable-claim reliable path. Local execution is not recipient
 * delivery. Historical UNKNOWN attempts never authorize a new execution.
 */
@Suppress("UNUSED_PARAMETER")
class SendTextExecutor(
    rules: WeworkScreenRules = WeworkScreenRules(),
    timeouts: StepTimeouts = StepTimeouts(),
    private val trustedSend: TextSendEvidence? = null,
    private val observed: (TextSendResult) -> Unit = {},
) : TypedCommandExecutor<CommandIntent.SendText>() {
    override val commandType: Int get() = MessageTypes.SEND_MESSAGE

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.SendText): ExecutionPlan = ExecutionPlan(
        commandType = commandType,
        riskLevel = riskLevel(intent),
        target = intent.targetRoom,
        paramsSummary = "content.length=${intent.content.length}, at=${intent.atList.size}, send=${if (trustedSend == null) "NOT_ATTEMPTED" else "LOCAL_EVIDENCE_REQUIRED"}",
        steps = listOf(PlanStep(
            id = if (trustedSend == null) BLOCKED_STEP_ID else "verified-single-target-send",
            description = if (trustedSend == null) BLOCKED_REASON else "Claim-bound local send; recipient delivery unknown",
        ) { _ ->
            val sender = trustedSend
            if (sender == null) StepOutcome.Failure(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, BLOCKED_REASON)
            else {
                val result = sender.execute(intent)
                observed(result)
                if (result.observation == SendObservation.LOCAL_SENT) StepOutcome.Success
                else StepOutcome.Failure(
                    ExecutorErrorCodes.VERIFY_FAILED,
                    // W1 block 1d: machine-readable fault class travels into the receipt
                    // reason; legacy senders without a class keep their historical reason.
                    result.fault?.let { kind -> "send_fault=$kind: ${result.reason}" } ?: result.reason,
                )
            }
        }),
    )

    companion object {
        const val BLOCKED_STEP_ID = "require-trusted-send-evidence"
        const val BLOCKED_REASON = "SEND_NOT_ATTEMPTED: this execution is blocked before navigation, input or send; " +
            "trusted send evidence adapter is not implemented. Earlier attempts are not assessed; no delivery is claimed."
    }
}
