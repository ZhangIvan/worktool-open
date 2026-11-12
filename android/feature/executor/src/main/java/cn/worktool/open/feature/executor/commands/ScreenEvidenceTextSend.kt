/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * Contract consumed by SendTextExecutor. The strict evidence core ([TrustedTextSend])
 * and reviewed screen-evidence adapters both implement it. An implementation may only
 * be injected by the reliable session after a durable claim. Local execution is not
 * recipient delivery. Historical UNKNOWN attempts never authorize a new execution.
 */
interface TextSendEvidence {
    fun execute(intent: CommandIntent.SendText): TextSendResult
}

/**
 * Minted only by the reliable session after a durable journal claim (the existing
 * reliable admission; the A2-SAFE security-configuration gate stays in front,
 * unchanged). One-shot: the claim is consumed at most once per admitted command.
 * [act] rechecks validity before each phase; it is a session/stop guard only and is
 * NOT atomic with the external app's UI or account changes. Null from [act] means
 * the action did NOT run (authority refused); callers must wrap nullable action
 * results (e.g. `awaitNode(...) != null`) so refusal stays unambiguous.
 */
interface ClaimedSendAuthority {
    /** True only once, for this exact intent, after the durable claim revalidates. */
    fun claim(intent: CommandIntent.SendText): Boolean

    /** Runs [action] only while the claimed authority is still valid; null otherwise. */
    fun <T : Any> act(action: () -> T): T?
}

/**
 * Experimental screen-action adapter, not provisioned by production SessionRuntime.
 * A durable claim alone is not trusted recipient or persistent user authorization.
 * Historical/inbound matching text is not evidence of a new outgoing message.
 * Without a reliable postcondition, actions remain UNKNOWN and must not be retried.
 */
class ScreenEvidenceTextSend(
    private val driver: UiDriver,
    private val authority: ClaimedSendAuthority,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TextSendEvidence {

    private var used = false

    @Synchronized
    override fun execute(intent: CommandIntent.SendText): TextSendResult {
        fun result(state: SendObservation, reason: String) = TextSendResult(state, reason)
        if (used) return result(
            SendObservation.NOT_ATTEMPTED,
            "one-shot capability already used; earlier outcome not assessed",
        )
        if (intent.atList.isNotEmpty() || intent.targetRoom.isBlank() || intent.content.isBlank())
            return result(SendObservation.NOT_ATTEMPTED, "unsupported target, content or mentions")
        if (!authority.claim(intent)) return result(
            SendObservation.NOT_ATTEMPTED,
            "no fresh durable execution authority; earlier attempt not assessed",
        )
        used = true
        var inputAttempted = false
        try {
            // -- Phase 1: locate the conversation (scroll + single-shot search fallback). --
            val opened = authority.act {
                CommonSteps.openConversation(
                    rules, intent.targetRoom,
                    stepId = "evidence-open-conversation",
                    timeouts = timeouts,
                ).action(driver)
            } ?: return result(
                SendObservation.UNKNOWN,
                "claimed authority no longer valid before navigation; outcome not assessable; no retry",
            )
            when (opened) {
                is StepOutcome.Failure -> return result(
                    SendObservation.NOT_ATTEMPTED,
                    "conversation not opened (code=${opened.errorCode}); no text input attempted; " +
                        "the screen may rest on an intermediate page",
                )
                is StepOutcome.Paused -> return result(
                    SendObservation.NOT_ATTEMPTED,
                    "paused before input; no text sent",
                )
                StepOutcome.Success -> Unit
            }

            // -- Phase 2: input the text (focus -> set text). --
            val input = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_INPUT) }
                ?: return result(
                    SendObservation.NOT_ATTEMPTED,
                    "chat input field missing; no text input attempted",
                )
            val focused = authority.act { driver.click(input) } ?: return result(
                SendObservation.NOT_ATTEMPTED,
                "claimed authority no longer valid before input; no text input attempted; no retry",
            )
            if (!focused) return result(
                SendObservation.NOT_ATTEMPTED,
                "focusing the chat input was rejected; no text input attempted",
            )
            val typed = authority.act {
                // The platform may mutate a draft before returning or throwing.
                inputAttempted = true
                driver.inputText(input, intent.content)
            } ?: return result(
                SendObservation.NOT_ATTEMPTED,
                "claimed authority no longer valid during input; input outcome uncertain; no retry",
            )
            if (!typed) return result(
                SendObservation.NOT_ATTEMPTED,
                "typing the text was rejected; send not attempted",
            )

            // -- Phase 3: press send. Anything after input is at best UNKNOWN, never a silent success. --
            val send = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_SEND) }
                ?: return result(
                    SendObservation.UNKNOWN,
                    "send button missing after input; draft preserved; send not clicked; no send claimed",
                )
            val clicked = authority.act { driver.click(send) } ?: return result(
                SendObservation.UNKNOWN,
                "claimed authority no longer valid before send; draft preserved; send outcome unknown; no retry",
            )
            if (!clicked) return result(
                SendObservation.UNKNOWN,
                "send click rejected; draft preserved; no send claimed; recipient delivery unknown",
            )

            // A matching visible text is not evidence of a new outgoing message.
            // No calibrated target/direction/new-message verifier is provisioned here.
            return result(SendObservation.UNKNOWN,
                "post-send screen verification failed: no calibrated new outgoing evidence; " +
                    "send outcome unknown; recipient delivery unknown; no retry")
        } catch (_: Throwable) {
            // Even an Error after a side effect cannot authorize another attempt.
            return result(
                if (inputAttempted) SendObservation.UNKNOWN else SendObservation.NOT_ATTEMPTED,
                "action or verification interrupted ${if (inputAttempted) "after input" else "before input"}; " +
                    "outcome not assessable; no retry",
            )
        }
    }
}
