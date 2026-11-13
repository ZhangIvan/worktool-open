/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

/**
 * W1 block 1d — structured post-send fault classification for the trusted-send chain
 * (V2 contract §五.5: 侧效后异常、跨进程竞态、未知状态明确 UNKNOWN). The v2 core maps every
 * NOT_ATTEMPTED / UNKNOWN / LOCAL_FAILED exit to a machine-readable kind that travels into
 * the receipt reason (`send_fault=<KIND>`) and the durable-UNKNOWN diagnostics. This
 * EXTENDS the v2 contract; no exit is reclassified to a weaker one.
 *
 * Closed vocabulary only — kinds never carry platform strings, window ids or text.
 */
enum class SendFaultKind {
    // ---- pre-claim refusals (zero actions taken; receipt keeps NOT_ATTEMPTED semantics) ----
    /** Unsupported target/content/mentions shape. */
    NOT_ATTEMPTED_UNSUPPORTED,

    /** Untrusted scope, existing draft, or failed identity-evidence binding before the claim. */
    NOT_ATTEMPTED_UNTRUSTED_SCOPE,

    /** No fresh durable execution authority (claim refused / earlier attempt not assessed). */
    NOT_ATTEMPTED_NO_AUTHORITY,

    // ---- post-claim uncertainty (durable UNKNOWN; never success, never auto-retry) ----
    /** The input gate or send gate observed a scope/window change before the action. */
    WINDOW_DRIFT,

    /** A foreign active/focused window intruded between the send action and post-verification. */
    FOREIGN_WINDOW,

    /** The append-only observation ledger broke (tracked row changed/disappeared/reordered). */
    TREE_BROKEN,

    /** No strictly-new outgoing confirmation before the poll deadline. */
    POSTVERIFY_TIMEOUT,

    /** Durable authority, session validity or the accessibility permission was lost mid-flight. */
    AUTHORITY_LOST,

    /** More than one strictly-new outgoing candidate matched the content. */
    AMBIGUOUS_EVIDENCE,

    /** A new outgoing row rendered but the draft did not clear. */
    DRAFT_NOT_CLEARED,

    /** The input or send action itself returned an uncertain outcome. */
    ACTION_UNCERTAIN,

    /** No trustworthy observation is available right now (unclassifiable null snapshot). */
    OBSERVATION_UNAVAILABLE,

    /** Evidence or persistence threw after the durable claim. */
    EVIDENCE_UNAVAILABLE,

    /** A calibrated local failure indicator matched the row subtree (LOCAL_FAILED). */
    LOCAL_FAILURE_INDICATOR,

    /** Explicit local success evidence (LOCAL_SENT); recipient delivery remains unknown. */
    LOCAL_SENT_EVIDENCE,

    /** Unclassified uncertainty; classification may be added without weakening semantics. */
    UNCERTAIN,
}

/** One adapter-side observation failure, exposed for core-side classification. */
data class SendObservationFailure(val kind: SendFaultKind, val reason: String)

/**
 * W1 block 1b — explicit cross-process race sentinel for the trusted-send lane.
 *
 * [QueryWindowGuard] already rechecks window ownership around actions for the six read
 * queries. This seam makes the SEND lane's "action -> post-verification" window explicit:
 * an adapter armed with a watch records the foreign-intrusion counter at action time and
 * verifies it at every post-verification snapshot. Any foreign active/focused application
 * window observed in that interval — including one that appeared AND disappeared between
 * two tree polls — permanently breaks the observation session (the core resolves UNKNOWN,
 * never success). A watch that cannot observe must report null; the adapter treats null as
 * intrusion (fail-closed), never as "no intrusion".
 */
interface SendWindowWatch {

    /** Closed-vocabulary foreground window facts; package may be null when unobservable. */
    data class ForegroundWindowFacts(
        val packageName: String?,
        val windowId: Int?,
        val active: Boolean,
        val focused: Boolean,
    )

    /**
     * Monotonic count of foreign-window intrusions observed since process start (each
     * counted once). "Foreign" = a window-state change to a package other than the
     * trusted target, or a non-target application window currently active/focused.
     * Null when the watch cannot observe right now.
     */
    fun foreignIntrusionCount(): Long?

    /** Current active/focused application windows; null when unobservable; empty when none. */
    fun foregroundWindows(): List<ForegroundWindowFacts>?
}

/**
 * Optional diagnostics adapters may implement alongside [TrustedTextUiV2]: the last reason
 * a [TrustedTextUiV2.snapshot] returned null. The v2 core consults it to classify null
 * snapshots into [SendFaultKind]s; adapters that do not implement it classify as
 * [SendFaultKind.OBSERVATION_UNAVAILABLE] (unchanged core semantics, richer receipts).
 */
interface TrustedTextUiV2Diagnostics {
    fun lastObservationFailure(): SendObservationFailure?
}
