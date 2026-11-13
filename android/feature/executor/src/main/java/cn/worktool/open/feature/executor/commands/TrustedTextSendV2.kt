/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.intent.CommandIntent

/**
 * v2 trusted-send evidence contract (P1-SEND-ADAPTER lane, 2026-11-12).
 *
 * v1 [TrustedTextUi] requires (a) an action-correlated stable row ID returned by the send
 * mutation and (b) a COMPLETE monotonic creation watermark. The platform implementability
 * review of WeCom 5.0.13 + Android accessibility concluded both are NOT implementable:
 * `performAction` returns only a boolean (no correlation token binding a click to the row
 * it creates), and only the currently rendered tree is observable (rows created while the
 * chat is unmounted are uncountable; observation order is not creation order). Any v1
 * adapter would have to fake those semantics, which is forbidden.
 *
 * v2 replaces them with an APPEND-ONLY OBSERVATION LEDGER plus attribution gates while
 * preserving the v1 safety semantics EXCEPT the single adjudicated deviation E-1 below:
 *  - never LOCAL_SENT without a strictly-new outgoing row with the exact content observed
 *    AFTER the send action, inside the validated scope (old rows, inbound rows, rows
 *    outside the ledger or with regressed evidence never confirm);
 *  - ambiguity, ledger breakage, revision/sequence regression, scope drift, or any
 *    exception after the durable claim resolves UNKNOWN (never success, never retryable);
 *  - one durable claim per attempt; LOCAL_SENT is local evidence only, never recipient
 *    delivery; UNKNOWN never authorizes an automatic resend.
 *
 * Versioned change list vs v1 (each with the platform reason, see the lane delivery doc):
 *  1. `sendIfUnchanged` no longer returns a predicted row ID (impossible to correlate);
 *     attribution is performed strictly by post-action observation (see clause E-1).
 *  2. The "complete creation watermark" is replaced by the session ledger: row sequences
 *     are adapter-minted observation ordinals, and the core enforces that the ledger only
 *     ever grows at the tail with a stable identity prefix (tracked rows cannot disappear,
 *     reorder, or change text; state may only advance).
 *  3. Gate equality compares ledger identity (rowId/sequence/outgoing/text/order) with
 *     monotone state advance instead of raw row equality, because row state is derived
 *     observation metadata (stability counting), not a platform mutation.
 *  4. LOCAL_SENT additionally requires the draft to be cleared and the row to be
 *     [SendRowStateV2.RENDERED], which is only minted when a calibrated failure-indicator
 *     selector is registered and does not match the row (absence of failure must itself
 *     be calibrated evidence).
 *
 * ADJUDICATION CLAUSE E-1 (explicit user adjudication; W6 MAJOR reclassification of what
 * must NOT live as a residual-risk footnote): v1's dispatchedId defense ("uncorrelated
 * new same text is not own send") is not reproducible on this platform — there is no
 * action-correlation token. When exactly one strictly-new outgoing row with the exact
 * content appears after our send action, v2 attributes it to our send — INCLUDING the
 * case where that row was actually created by another client of the same account
 * concurrently sending the identical text. That single-candidate case is principledly
 * indistinguishable: direction, content, ledger position and the draft-clear observation
 * are identical in both worlds (two concurrent rows are detected as ambiguity -> UNKNOWN;
 * only the single-row case is not separable). Adopting this contract means accepting
 * LOCAL_SENT in that case — an adjudicated semantic deviation that follows from v1
 * requirement 1 being platform-impossible, not an implementation defect. Anchored by
 * TrustedTextSendV2Test `E-1 concurrent identical outgoing from same account is
 * attributed as LOCAL_SENT`; changing that behavior requires touching that test and
 * re-opening user adjudication. Except for E-1, v2 does not lower the v1 safety
 * semantics.
 *
 * E-1 ADJUDICATION STATUS (DEC-1, 2026-11-14): ADOPTED-BY-USER — the user adopted the
 * v2 contract including E-1 as the trusted-send semantics. Adoption is a semantics
 * decision only: the production assembly switch referenced under PROVISIONING below
 * stays default false (no production code path sets it true), and any enablement flip
 * remains chained on the DEC-2 live calibration evidence batch.
 *
 * PROVISIONING (W1 2026-11-13 update): SessionRuntime now owns a CODED assembly surface
 * for this contract (app TrustedSendV2Assembly: explicit user-adjudication switch +
 * calibrated chat-evidence profile registry + the block-1a target identity evidence
 * chain). The switch defaults OFF and no production code path turns it on, so 203 stays
 * blocked until the user adjudicates the residual platform risks documented above; the
 * assembly is no longer an empty adapter placeholder. LOCAL_SENT remains local evidence
 * only; UNKNOWN never authorizes an automatic resend.
 */

/** Row state as OBSERVED from the accessibility tree (never platform send-receipt truth). */
enum class SendRowStateV2 {
    /** Seen in at least one snapshot. */
    OBSERVED,

    /**
     * Seen with a stable identity across at least `stableObservations` consecutive
     * snapshots AND a registered calibrated failure indicator does not match the row.
     * Without a registered failure indicator this state is never minted, so LOCAL_SENT
     * stays unreachable (honest UNKNOWN at the deadline).
     */
    RENDERED,

    /** A calibrated local failure indicator matches the row subtree. */
    LOCAL_FAILED,
}

/** One ledger row. [rowId]/[sequence] are adapter-minted observation ordinals for THIS
 *  observation session only — never platform message IDs and never derived identity. */
data class SendRowV2(
    val rowId: String,
    val sequence: Long,
    val outgoing: Boolean,
    val text: String,
    val state: SendRowStateV2,
)

/** Observation snapshot of the open chat. [revision] strictly increases on every
 *  observable session event: tree mutation OR an adapter-performed action. */
data class SendSnapshotV2(
    val scope: SendScope,
    val exactTarget: String,
    val uniqueTarget: Boolean,
    val revision: Long,
    val draft: String,
    val rows: List<SendRowV2>,
)

internal fun sendRowStateRank(state: SendRowStateV2): Int = when (state) {
    SendRowStateV2.OBSERVED -> 0
    SendRowStateV2.RENDERED -> 1
    SendRowStateV2.LOCAL_FAILED -> 2
}

/** Ledger identity equality: same rows, same order, same immutable fields; state may
 *  only advance. This is the v2 gate-equality the core and the adapter both use. */
internal fun SendSnapshotV2.ledgerMatches(other: SendSnapshotV2): Boolean =
    scope == other.scope && exactTarget == other.exactTarget && uniqueTarget == other.uniqueTarget &&
        revision == other.revision && draft == other.draft &&
        rows.size == other.rows.size && rows.zip(other.rows).all { (a, b) ->
            a.rowId == b.rowId && a.sequence == b.sequence && a.outgoing == b.outgoing &&
                a.text == b.text && sendRowStateRank(a.state) >= sendRowStateRank(b.state)
        }

/**
 * The v2 append-only rule replacing v1's complete-watermark monotonicity: the ledger may
 * only grow at the tail; the prefix must keep ledger identity; state never regresses.
 */
internal fun appendOnlyLedger(previous: List<SendRowV2>, current: List<SendRowV2>): Boolean {
    if (current.size < previous.size) return false
    for (i in previous.indices) {
        val a = previous[i]
        val b = current[i]
        if (a.rowId != b.rowId || a.sequence != b.sequence || a.outgoing != b.outgoing || a.text != b.text) return false
        if (sendRowStateRank(b.state) < sendRowStateRank(a.state)) return false
    }
    return true
}

/**
 * v2 adapter contract for accessibility-only platforms. Null from [snapshot] means "no
 * trustworthy observation right now" (window/anchors missing or ambiguous, or the
 * observation session is permanently broken after a ledger continuity violation).
 * [inputIfUnchanged]/[sendIfUnchanged] must revalidate a fresh observation against
 * [before] with [ledgerMatches] before acting; the platform offers no cross-process
 * atomicity, so a raced mutation between validation and action is possible — it is
 * caught by the post-action gates and resolves UNKNOWN, never success.
 */
interface TrustedTextUiV2 {
    fun snapshot(): SendSnapshotV2?
    fun inputIfUnchanged(before: SendSnapshotV2, text: String): Boolean
    fun sendIfUnchanged(before: SendSnapshotV2): Boolean
    fun pause()
}

/**
 * Reusable v2 executor core. Same composition discipline as v1 [TrustedTextSend]:
 * explicit composition only, missing evidence never grants access, one durable claim
 * per attempt, no automatic resend.
 */
class TrustedTextSendV2(
    private val ui: TrustedTextUiV2,
    private val attempt: DurableSendAttempt,
    private val expectedScope: SendScope,
    private val maxPolls: Int = 20,
) : TextSendEvidence {
    init { require(maxPolls in 1..100) }

    override fun execute(intent: CommandIntent.SendText): TextSendResult {
        fun result(state: SendObservation, reason: String, fault: SendFaultKind) =
            TextSendResult(state, reason, fault)

        /** Adapter-side classification of a null/invalid snapshot; never weakens [state]. */
        fun snapshotFault(default: SendFaultKind): SendFaultKind {
            val diagnostics = ui as? TrustedTextUiV2Diagnostics ?: return default
            return diagnostics.lastObservationFailure()?.takeIf { it.kind != SendFaultKind.LOCAL_SENT_EVIDENCE }
                ?.kind ?: default
        }

        fun valid(s: SendSnapshotV2) = expectedScope.valid() && s.scope == expectedScope &&
            s.exactTarget == intent.targetRoom && s.uniqueTarget && s.revision >= 0 &&
            s.rows.all { it.rowId.isNotBlank() && it.sequence > 0 } &&
            s.rows.map { it.rowId }.distinct().size == s.rows.size &&
            s.rows.zipWithNext().all { (a, b) -> a.sequence < b.sequence }
        if (intent.atList.isNotEmpty() || intent.targetRoom.isBlank() || intent.content.isBlank())
            return result(SendObservation.NOT_ATTEMPTED, "unsupported target, content or mentions",
                SendFaultKind.NOT_ATTEMPTED_UNSUPPORTED)
        var consumed = false
        try {
            val before = ui.snapshot()?.let { it.copy(rows = it.rows.toList()) }
            if (before == null || !valid(before) || before.draft.isNotEmpty())
                return result(SendObservation.NOT_ATTEMPTED,
                    if (before == null) "untrusted scope (no trustworthy observation) or existing draft"
                    else "untrusted scope or existing draft",
                    if (before == null) snapshotFault(SendFaultKind.NOT_ATTEMPTED_UNTRUSTED_SCOPE)
                    else SendFaultKind.NOT_ATTEMPTED_UNTRUSTED_SCOPE)
            if (!attempt.claim(intent, expectedScope))
                return result(SendObservation.NOT_ATTEMPTED, "no fresh durable execution authority; earlier attempt not assessed",
                    SendFaultKind.NOT_ATTEMPTED_NO_AUTHORITY)
            consumed = true
            val inputGate = ui.snapshot()?.let { it.copy(rows = it.rows.toList()) }
            if (inputGate == null || inputGate.revision != before.revision ||
                !inputGate.ledgerMatches(before) || !ui.inputIfUnchanged(before, intent.content))
                return result(SendObservation.UNKNOWN,
                    if (inputGate == null) "input gate unavailable (observation broken or authority lost); input outcome uncertain"
                    else "input gate changed or input outcome uncertain",
                    if (inputGate == null) snapshotFault(SendFaultKind.AUTHORITY_LOST)
                    else SendFaultKind.WINDOW_DRIFT)
            val sendGate = ui.snapshot()?.let { it.copy(rows = it.rows.toList()) }
            if (sendGate == null || !valid(sendGate) || sendGate.revision <= before.revision ||
                sendGate.draft != intent.content || !sendGate.ledgerRowsMatch(before))
                return result(SendObservation.UNKNOWN,
                    if (sendGate == null) "send gate unavailable (observation broken or authority lost); draft preserved"
                    else "send gate changed; draft preserved",
                    if (sendGate == null) snapshotFault(SendFaultKind.WINDOW_DRIFT)
                    else SendFaultKind.WINDOW_DRIFT)
            if (!ui.sendIfUnchanged(sendGate))
                return result(SendObservation.UNKNOWN, "send action outcome uncertain",
                    SendFaultKind.ACTION_UNCERTAIN)
            val oldIds = before.rows.map { it.rowId }.toSet()
            var lastRevision = sendGate.revision
            var lastRows = sendGate.rows
            repeat(maxPolls) {
                val after = ui.snapshot()?.let { it.copy(rows = it.rows.toList()) }
                if (after == null || !valid(after) || after.revision <= sendGate.revision ||
                    after.revision < lastRevision || !appendOnlyLedger(lastRows, after.rows))
                    return result(SendObservation.UNKNOWN,
                        if (after == null) "post-send observation unavailable (window drift, foreign window, broken ledger or authority lost)"
                        else "stale, missing, changed scope or broken append-only observation",
                        if (after == null) snapshotFault(SendFaultKind.OBSERVATION_UNAVAILABLE)
                        else if (!valid(after)) SendFaultKind.WINDOW_DRIFT
                        else SendFaultKind.TREE_BROKEN)
                lastRevision = after.revision
                lastRows = after.rows
                val candidates = after.rows.filter {
                    it.rowId !in oldIds && it.outgoing && it.text == intent.content
                }
                if (candidates.size > 1) return result(SendObservation.UNKNOWN, "ambiguous new outgoing messages",
                    SendFaultKind.AMBIGUOUS_EVIDENCE)
                candidates.singleOrNull()?.let { row ->
                    when (row.state) {
                        SendRowStateV2.RENDERED -> return if (after.draft.isEmpty()) result(
                            SendObservation.LOCAL_SENT,
                            "local send confirmed by stable strictly-new outgoing row; recipient delivery unknown",
                            SendFaultKind.LOCAL_SENT_EVIDENCE,
                        ) else result(
                            SendObservation.UNKNOWN,
                            "new outgoing row rendered but draft not cleared; outcome ambiguous; no retry",
                            SendFaultKind.DRAFT_NOT_CLEARED,
                        )
                        SendRowStateV2.LOCAL_FAILED -> return result(
                            SendObservation.LOCAL_FAILED,
                            "calibrated local failure indicator matched; no automatic resend",
                            SendFaultKind.LOCAL_FAILURE_INDICATOR,
                        )
                        SendRowStateV2.OBSERVED -> Unit // not yet stable; keep polling
                    }
                }
                ui.pause()
            }
            return result(SendObservation.UNKNOWN, "no strictly new outgoing confirmation before deadline",
                SendFaultKind.POSTVERIFY_TIMEOUT)
        } catch (_: Throwable) {
            return result(if (consumed) SendObservation.UNKNOWN else SendObservation.NOT_ATTEMPTED,
                "evidence or persistence unavailable; no retry",
                if (consumed) SendFaultKind.EVIDENCE_UNAVAILABLE else SendFaultKind.NOT_ATTEMPTED_UNTRUSTED_SCOPE)
        }
    }

    /** Ledger-identity comparison ignoring state advance (see contract note 3). */
    private fun SendSnapshotV2.ledgerRowsMatch(other: SendSnapshotV2): Boolean =
        rows.size == other.rows.size && rows.zip(other.rows).all { (a, b) ->
            a.rowId == b.rowId && a.sequence == b.sequence && a.outgoing == b.outgoing &&
                a.text == b.text && sendRowStateRank(a.state) >= sendRowStateRank(b.state)
        }
}
