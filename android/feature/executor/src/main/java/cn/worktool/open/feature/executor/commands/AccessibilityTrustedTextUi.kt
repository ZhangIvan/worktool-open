/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.rules.SelectorEngine
import cn.worktool.open.feature.executor.runtime.UiDriver

/**
 * Calibrated chat-evidence profile for the v2 trusted-send adapter. Every selector must
 * be calibrated against the exact WeCom version with recorded evidence; [evidenceRef]
 * names that calibration artifact for audit.
 *
 * Grounding at the time of this lane (G5 2026-11-12, WeCom 5.0.13/84802): the chat
 * screen was NOT reached in the calibration round (CALIB-FINDINGS #6). Chat input `iu5`
 * and send `ith` are carried over from the old calibration pending live re-verification;
 * message-row, direction and failure-indicator selectors have NO current calibration
 * evidence at all. Therefore NO profile is registered by default (see
 * [CalibratedChatEvidenceRegistry]) and none may be guessed.
 *
 * Selector scoping contract (all resolved with [SelectorEngine]):
 *  - [chatTitle] must resolve to exactly ONE distinct node in the active window (its
 *    text is the observed target; ambiguity or absence is untrusted, never "best match");
 *  - [messageList] must resolve to exactly ONE distinct node (the ledger container);
 *  - [messageRow] resolves row nodes scoped to the list subtree (document order);
 *  - [rowTextNode] must resolve to exactly ONE distinct node inside each row subtree;
 *  - [outgoingMarker] matches nodes present ONLY inside outgoing message rows;
 *  - [failureIndicator] matches nodes present ONLY inside locally failed rows; it is
 *    REQUIRED to ever mint [SendRowStateV2.RENDERED] — without it LOCAL_SENT is
 *    unreachable by design;
 *  - [chatInput] / [sendButton] must each resolve to exactly ONE distinct node.
 */
data class CalibratedChatEvidenceProfile(
    val appVersion: String,
    val chatTitle: SelectorDef,
    val messageList: SelectorDef,
    val messageRow: SelectorDef,
    val rowTextNode: SelectorDef,
    val outgoingMarker: SelectorDef,
    val failureIndicator: SelectorDef?,
    val chatInput: SelectorDef,
    val sendButton: SelectorDef,
    val evidenceRef: String,
) {
    init { require(appVersion.isNotBlank()) { "profile must name the calibrated app version" } }
}

/**
 * Profile registry. EMPTY by default: registering a chat-evidence profile is a reviewed
 * act that requires per-version calibration evidence (see the profile KDoc). Nothing in
 * production code registers a profile; enablement of real sends additionally requires
 * explicit user adjudication. This mirrors the capture-profile registry discipline.
 */
object CalibratedChatEvidenceRegistry {
    @Volatile
    private var profiles: Map<String, CalibratedChatEvidenceProfile> = emptyMap()

    /** Reviewed registration only (calibration evidence must exist for the version). */
    fun register(reviewed: CalibratedChatEvidenceProfile) {
        profiles = profiles + (reviewed.appVersion to reviewed)
    }

    fun lookup(appVersion: String): CalibratedChatEvidenceProfile? = profiles[appVersion]

    fun registeredVersions(): Set<String> = profiles.keys.toSet()
}

/**
 * Android production TrustedTextUi adapter for the v2 contract: real accessibility tree
 * snapshots (via the production [UiDriver] seam, active root only) -> adapter-minted row
 * identity -> observation-ledger "watermark". Pure Kotlin over [UiNode]; no android.*
 * dependency, so the full matrix is JVM-testable against synthetic trees that use
 * SYNTHETIC selectors (a real profile can only come from the registry after calibration).
 *
 * Honesty rules baked into the adapter:
 *  - row IDs/sequences are minted locally per observation session and never claimed to
 *    be platform message IDs; scope identity is never derived from view text/bounds;
 *  - the window token is observed from (packageName, windowId) only; drift is reported
 *    as scope drift so the core refuses;
 *  - any ledger continuity violation (tracked row disappears, reorders, or changes
 *    text; row list shrinks; ambiguous anchors) permanently breaks the session: later
 *    snapshots return null and the core resolves UNKNOWN;
 *  - attribution can prove "strictly-new, outgoing, exact-content, single candidate,
 *    append-only" but NEVER creation-by-our-action — see adjudication clause E-1 in
 *    [TrustedTextSendV2] (concurrent identical send from another client of the same
 *    account is principledly indistinguishable and is attributed as ours);
 *  - [inputIfUnchanged]/[sendIfUnchanged] revalidate a fresh observation with
 *    [ledgerMatches] before acting; the residual check-to-action race is a documented
 *    platform limit (detected afterwards by the core gates -> UNKNOWN, never success).
 */
class AccessibilityTrustedTextUi(
    private val driver: UiDriver,
    private val profile: CalibratedChatEvidenceProfile,
    private val expectedScope: SendScope,
    private val stableObservations: Int = 2,
    private val pollIntervalMs: Long = 150L,
) : TrustedTextUiV2 {
    init {
        require(stableObservations >= 2) { "a rendered row needs at least two observations" }
        require(pollIntervalMs >= 0) { "poll interval must not be negative" }
        require(profile.appVersion == expectedScope.appVersion) {
            "profile calibrated for ${profile.appVersion} must not observe scope version ${expectedScope.appVersion}"
        }
        require(expectedScope.valid()) { "expected scope must be fully provisioned" }
    }

    private val engine = SelectorEngine()

    /** Tracked ledger row: immutable tree signature plus derived observation state. */
    private class Tracked(
        val rowId: String,
        val sequence: Long,
        val outgoing: Boolean,
        val text: String,
        var consecutiveObservations: Int,
        var state: SendRowStateV2 = SendRowStateV2.OBSERVED,
    )

    private var broken = false
    private var revision = 0L
    private var minted = 0L
    private var lastTreeSignature: String? = null
    private val ledger = mutableListOf<Tracked>()

    /** Immutable structural observation of the current active tree (no derived state). */
    private class ObservedRow(val outgoing: Boolean, val text: String, val failed: Boolean)

    private class Observation(
        val windowToken: String,
        val title: String,
        val draft: String,
        val rows: List<ObservedRow>,
        val treeSignature: String,
        val inputNode: cn.worktool.open.core.accessibility.tree.UiNode,
        val sendNode: cn.worktool.open.core.accessibility.tree.UiNode,
    )

    @Synchronized
    override fun snapshot(): SendSnapshotV2? {
        if (broken) return null
        val observed = observe() ?: return null
        if (!applyContinuity(observed)) return null
        return SendSnapshotV2(
            scope = expectedScope.copy(windowGeneration = observed.windowToken),
            exactTarget = observed.title,
            uniqueTarget = true,
            revision = revision,
            draft = observed.draft,
            rows = ledger.map { SendRowV2(it.rowId, it.sequence, it.outgoing, it.text, it.state) },
        )
    }

    @Synchronized
    override fun inputIfUnchanged(before: SendSnapshotV2, text: String): Boolean {
        val fresh = snapshot() ?: return false
        if (!fresh.ledgerMatches(before)) return false
        // Resolving again from the fresh active root keeps the action on a node obtained
        // after validation; the residual race to SET_TEXT is a documented platform limit.
        val root = driver.currentActiveRoot() ?: return false
        val inputNode = unique(root, profile.chatInput) ?: return false
        val accepted = driver.inputText(inputNode, text)
        if (accepted) bumpRevision() // the adapter's own action is an observable session event
        return accepted
    }

    @Synchronized
    override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
        val fresh = snapshot() ?: return false
        if (!fresh.ledgerMatches(before)) return false
        val root = driver.currentActiveRoot() ?: return false
        val sendNode = unique(root, profile.sendButton) ?: return false
        val accepted = driver.click(sendNode)
        if (accepted) bumpRevision() // v1 parity: the send action bumps the observation revision
        return accepted
    }

    override fun pause() = driver.sleep(pollIntervalMs)

    // ---- observation ----

    private fun observe(): Observation? {
        val root = driver.currentActiveRoot() ?: return null
        val windowToken = "${root.packageName ?: "unknown"}#${root.windowId ?: -1}"
        val titleNode = unique(root, profile.chatTitle) ?: return null
        val title = titleNode.text ?: return null
        val listNode = unique(root, profile.messageList) ?: return null
        val inputNode = unique(root, profile.chatInput) ?: return null
        val sendNode = unique(root, profile.sendButton) ?: return null
        val draft = inputNode.text ?: ""
        val rowNodes = engine.resolveAll(listNode, profile.messageRow).distinctBy { it.identityKey() }
        val rows = mutableListOf<ObservedRow>()
        for (rowNode in rowNodes) {
            val textNodes = engine.resolveAll(rowNode, profile.rowTextNode).distinctBy { it.identityKey() }
            if (textNodes.size != 1) return null // zero or ambiguous row text is untrusted
            val rowText = textNodes.single().text ?: return null
            val outgoing = engine.resolveAll(rowNode, profile.outgoingMarker).isNotEmpty()
            val failed = profile.failureIndicator?.let {
                engine.resolveAll(rowNode, it).isNotEmpty()
            } ?: false
            rows += ObservedRow(outgoing, rowText, failed)
        }
        val signature = buildString {
            append(windowToken).append('|').append(title).append('|').append(draft)
            append('|').append(rowNodes.size)
            rows.forEach { append('|').append(it.outgoing).append(':').append(it.failed).append(':').append(it.text) }
        }
        if (signature != lastTreeSignature) {
            lastTreeSignature = signature
            bumpRevision()
        }
        return Observation(windowToken, title, draft, rows.toList(), signature, inputNode, sendNode)
    }

    /** Prefix continuity: the ledger may only grow at the tail; any other change is a
     *  permanent break (returns false and marks the session broken). */
    private fun applyContinuity(observed: Observation): Boolean {
        if (observed.rows.size < ledger.size) return breakSession()
        for (i in ledger.indices) {
            val tracked = ledger[i]
            val current = observed.rows[i]
            if (tracked.outgoing != current.outgoing || tracked.text != current.text) return breakSession()
            if (current.failed) {
                if (tracked.state != SendRowStateV2.LOCAL_FAILED) tracked.state = SendRowStateV2.LOCAL_FAILED
            } else if (tracked.state != SendRowStateV2.LOCAL_FAILED) {
                tracked.consecutiveObservations += 1
                if (profile.failureIndicator != null && tracked.consecutiveObservations >= stableObservations) {
                    tracked.state = SendRowStateV2.RENDERED
                }
            }
        }
        for (i in ledger.size until observed.rows.size) {
            minted += 1
            ledger += Tracked(
                rowId = "obs-$minted",
                sequence = minted,
                outgoing = observed.rows[i].outgoing,
                text = observed.rows[i].text,
                consecutiveObservations = 1,
                state = if (observed.rows[i].failed) SendRowStateV2.LOCAL_FAILED else SendRowStateV2.OBSERVED,
            )
        }
        return true
    }

    private fun breakSession(): Boolean {
        broken = true
        return false
    }

    @Synchronized
    private fun bumpRevision() { revision += 1 }

    /** Exactly one distinct node or null (never the first "best" match). */
    private fun unique(root: cn.worktool.open.core.accessibility.tree.UiNode, def: SelectorDef) =
        engine.resolveAll(root, def).distinctBy { it.identityKey() }.singleOrNull()
}
