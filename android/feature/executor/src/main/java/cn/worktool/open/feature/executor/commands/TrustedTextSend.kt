package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.intent.CommandIntent

/** No Android implementation is approved. Never derive these identifiers from view text/bounds. */
data class SendScope(val device: String, val account: String, val appVersion: String,
    val windowGeneration: String, val targetId: String) {
    fun valid() = listOf(device, account, appVersion, windowGeneration, targetId).all { it.isNotBlank() }
}
enum class LocalSendState { PENDING, SENT, FAILED }
data class SendRow(val stableId: String, val sequence: Long, val outgoing: Boolean,
    val text: String, val state: LocalSendState)
data class SendSnapshot(val scope: SendScope, val exactTarget: String, val uniqueTarget: Boolean,
    val revision: Long, val draft: String, val historyWatermark: Long, val rows: List<SendRow>)

/**
 * The adapter must provide a complete monotonic creation watermark, not a visible-row maximum.
 * sendIfUnchanged returns an action-correlated stable row ID, not an inferred same-text ID.
 * Each mutation must atomically revalidate the entire supplied snapshot and fail without mutation
 * when stale. Android accessibility's generic click/input methods do NOT meet this contract.
 *
 * ADJUDICATION STATUS (DEC-1, 2026-11-14): the platform-implementability review concluded this
 * v1 contract is NOT implementable on WeCom 5.0.13 + Android accessibility (performAction yields
 * no action-correlation token; only the rendered tree is observable). The user ADOPTED the v2
 * contract [TrustedTextSendV2] — including its single adjudicated deviation E-1 (concurrent
 * identical outgoing from the same account attributed LOCAL_SENT) — as the only
 * platform-implementable trusted-send semantics. This v1 interface stays as the reference
 * safety semantics and for lab-side local-rule tests only; nothing here authorizes production
 * enablement: the app assembly switch (TrustedSendV2EnableSwitch) remains default false and
 * any flip stays chained on the DEC-2 live calibration evidence batch.
 */
interface TrustedTextUi {
    fun snapshot(): SendSnapshot?
    fun inputIfUnchanged(before: SendSnapshot, text: String): Boolean
    fun sendIfUnchanged(before: SendSnapshot): String?
    fun pause()
}

interface DurableSendAttempt {
    /** True only after durable CAS for this exact intent and scope; a prior STARTED is not authority. */
    fun claim(request: CommandIntent.SendText, scope: SendScope): Boolean
}
enum class SendObservation { NOT_ATTEMPTED, UNKNOWN, LOCAL_SENT, LOCAL_FAILED }

/**
 * Post-send fault classification (W1 block 1d). Null on legacy v1 results; the v2 core
 * fills a [SendFaultKind] for every exit so receipts and durable-UNKNOWN diagnostics carry
 * a machine-readable class (window drift / foreign window / tree broken / timeout /
 * authority lost / ambiguity / ...). The kind never weakens [observation].
 */
data class TextSendResult(
    val observation: SendObservation,
    val reason: String,
    val fault: SendFaultKind? = null,
)

/** Reusable production executor core. Explicit composition only; missing evidence never grants access. */
class TrustedTextSend(private val ui: TrustedTextUi, private val attempt: DurableSendAttempt,
    private val expectedScope: SendScope, private val maxPolls: Int = 20) : TextSendEvidence {
    init { require(maxPolls in 1..100) }
    override fun execute(intent: CommandIntent.SendText): TextSendResult {
        fun result(state: SendObservation, reason: String) = TextSendResult(state, reason)
        fun valid(s: SendSnapshot) = expectedScope.valid() && s.scope == expectedScope &&
            s.exactTarget == intent.targetRoom && s.uniqueTarget && s.revision >= 0 &&
            s.historyWatermark >= 0 && s.rows.all { it.stableId.isNotBlank() && it.sequence in 0..s.historyWatermark } &&
            s.rows.map { it.stableId }.distinct().size == s.rows.size
        if (intent.atList.isNotEmpty() || intent.targetRoom.isBlank() || intent.content.isBlank())
            return result(SendObservation.NOT_ATTEMPTED, "unsupported target, content or mentions")
        fun snapshot() = ui.snapshot()?.let { it.copy(rows = it.rows.toList()) }
        var consumed = false
        try {
            val before = snapshot()
            if (before == null || !valid(before) || before.draft.isNotEmpty())
                return result(SendObservation.NOT_ATTEMPTED, "untrusted scope or existing draft")
            if (!attempt.claim(intent, expectedScope))
                return result(SendObservation.NOT_ATTEMPTED, "no fresh durable execution authority; earlier attempt not assessed")
            consumed = true
            val inputGate = snapshot()
            if (inputGate != before || !ui.inputIfUnchanged(before, intent.content))
                return result(SendObservation.UNKNOWN, "input gate changed or input outcome uncertain")
            val sendGate = snapshot()
            if (sendGate == null || !valid(sendGate) || sendGate.revision <= before.revision ||
                sendGate.draft != intent.content || sendGate.historyWatermark != before.historyWatermark ||
                sendGate.rows != before.rows)
                return result(SendObservation.UNKNOWN, "send gate changed; draft preserved")
            val dispatchedId = ui.sendIfUnchanged(sendGate)
            if (dispatchedId.isNullOrBlank() || dispatchedId in before.rows.map { it.stableId })
                return result(SendObservation.UNKNOWN, "send action outcome uncertain")
            val oldIds = before.rows.map { it.stableId }.toSet()
            var lastRevision = sendGate.revision
            var lastWatermark = sendGate.historyWatermark
            repeat(maxPolls) {
                val after = snapshot()
                if (after == null || !valid(after) || after.revision <= sendGate.revision || after.revision < lastRevision || after.historyWatermark < lastWatermark)
                    return result(SendObservation.UNKNOWN, "stale, missing or changed scope")
                lastRevision = after.revision
                lastWatermark = after.historyWatermark
                val fresh = after.rows.filter { it.stableId !in oldIds &&
                    it.stableId == dispatchedId && it.sequence > before.historyWatermark && it.outgoing && it.text == intent.content }
                if (fresh.size > 1) return result(SendObservation.UNKNOWN, "ambiguous new messages")
                fresh.singleOrNull()?.let { row ->
                    when (row.state) {
                        LocalSendState.SENT -> return result(SendObservation.LOCAL_SENT, "local send confirmed; recipient delivery unknown")
                        LocalSendState.FAILED -> return result(SendObservation.LOCAL_FAILED, "explicit local failure; no automatic resend")
                        LocalSendState.PENDING -> Unit
                    }
                }
                ui.pause()
            }
            return result(SendObservation.UNKNOWN, "no strictly new outgoing confirmation before deadline")
        } catch (_: Throwable) {
            return result(if (consumed) SendObservation.UNKNOWN else SendObservation.NOT_ATTEMPTED,
                "evidence or persistence unavailable; no retry")
        }
    }
}
