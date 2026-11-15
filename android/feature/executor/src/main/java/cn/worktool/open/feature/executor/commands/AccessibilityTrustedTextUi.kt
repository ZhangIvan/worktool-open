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
 *    when [outgoingGeometry] is set, a marker match additionally requires the marker
 *    node's geometry to satisfy the rule (2026-11-15 W8 A1: WeCom 5.0.13 direction is
 *    geometry-only in the tree — the avatar node rides the row's trailing edge for
 *    outgoing rows; MatchSpec alone cannot express that, so the adapter post-filters);
 *  - [failureIndicator] matches nodes present ONLY inside locally failed rows; it is
 *    REQUIRED to ever mint [SendRowStateV2.RENDERED] — without it LOCAL_SENT is
 *    unreachable by design. A transient match never mints LOCAL_FAILED directly:
 *    the failed state requires [stableObservations] consecutive failed observations
 *    (2026-11-15 W8 A2, mirroring the RENDERED side; W7 evidence: the status slot
 *    blips on the success path too, so one-shot permanence would misjudge sends);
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
    /** Optional geometry post-filter for the outgoing direction (W8 A1). Null = marker
     *  presence alone decides (legacy semantics, kept for profiles without evidence). */
    val outgoingGeometry: OutgoingGeometryRule? = null,
) {
    init { require(appVersion.isNotBlank()) { "profile must name the calibrated app version" } }
}

/**
 * Geometry post-filter applied to [CalibratedChatEvidenceProfile.outgoingMarker] matches
 * inside a row subtree (W8 A1). WeCom 5.0.13 evidence (w7 dumps): outgoing rows carry the
 * avatar marker on the row's trailing half; a marker hit on the wrong side (or with empty
 * bounds anywhere) simply does not count — the adapter never *guesses* direction.
 */
data class OutgoingGeometryRule(
    /** Require the marker node's center to sit in the row's right half (trailing edge). */
    val markerCenterInRightHalf: Boolean = true,
)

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
 *    platform limit (detected afterwards by the core gates -> UNKNOWN, never success);
 *  - W1 block 1b: when a [SendWindowWatch] is provided, the adapter arms an explicit
 *    foreign-window sentinel for the whole observation session. Every snapshot and both
 *    actions verify (a) the watch is still observable and (b) the foreign-intrusion
 *    counter has not advanced; any foreign active/focused window between the send
 *    action and post-verification — including one that came and went between two tree
 *    polls — permanently breaks the session (the core resolves UNKNOWN, never success).
 *    Without a watch the behavior is unchanged (the platform-limit race stays covered
 *    by the core's post-action gates).
 */
class AccessibilityTrustedTextUi(
    private val driver: UiDriver,
    private val profile: CalibratedChatEvidenceProfile,
    private val expectedScope: SendScope,
    private val stableObservations: Int = 2,
    private val pollIntervalMs: Long = 150L,
    private val windowWatch: SendWindowWatch? = null,
) : TrustedTextUiV2, TrustedTextUiV2Diagnostics {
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
        var consecutiveFailedObservations: Int = 0,
        var state: SendRowStateV2 = SendRowStateV2.OBSERVED,
    )

    private var broken = false
    private var revision = 0L
    private var minted = 0L
    private var lastTreeSignature: String? = null
    private val ledger = mutableListOf<Tracked>()

    /** W1 block 1b: foreign-window sentinel state; null while no watch is armed. */
    private var armedIntrusionBaseline: Long? = null
    private var lastFailure: SendObservationFailure? = null

    /** Arms the foreign-window sentinel (idempotent; called at first observation). */
    private fun armWatch() {
        val watch = windowWatch ?: return
        if (armedIntrusionBaseline != null) return
        val count = watch.foreignIntrusionCount()
        if (count == null) { // unobservable watch arms fail-closed: session cannot start
            breakSession(
                SendObservationFailure(
                    SendFaultKind.FOREIGN_WINDOW,
                    "window watch unobservable; foreign-window boundary cannot be verified",
                ),
            )
            return
        }
        armedIntrusionBaseline = count
        verifyNoForeignWindow()
    }

    /**
     * Explicit foreign-window verification between actions and post-verification
     * snapshots: counter advance OR foreign active/focused window OR unobservable watch
     * breaks the session permanently.
     */
    private fun verifyNoForeignWindow() {
        val watch = windowWatch ?: return
        val baseline = armedIntrusionBaseline ?: return
        val count = watch.foreignIntrusionCount()
        if (count == null || count > baseline) {
            breakSession(
                SendObservationFailure(
                    SendFaultKind.FOREIGN_WINDOW,
                    if (count == null) "window watch became unobservable between action and post-verification"
                    else "foreign active/focused window observed between action and post-verification",
                ),
            )
            return
        }
        val windows = watch.foregroundWindows()
        if (windows == null) {
            breakSession(
                SendObservationFailure(
                    SendFaultKind.FOREIGN_WINDOW,
                    "foreground window inventory unobservable between action and post-verification",
                ),
            )
            return
        }
        val targetPackage = expectedScope.windowGeneration.substringBefore('#')
        val foreignActive = windows.filter { it.active || it.focused }
            .filterNot { it.packageName == null || it.packageName == targetPackage }
        if (foreignActive.isNotEmpty()) {
            breakSession(
                SendObservationFailure(
                    SendFaultKind.FOREIGN_WINDOW,
                    "non-target application window is active/focused during trusted-send verification",
                ),
            )
        }
    }

    override fun lastObservationFailure(): SendObservationFailure? = lastFailure

    private fun breakSession(failure: SendObservationFailure): Boolean {
        broken = true
        if (lastFailure == null) lastFailure = failure
        return false
    }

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
        armWatch()
        if (broken) return null // arming failed fail-closed
        val observed = observe() ?: return null
        if (!applyContinuity(observed)) return null
        verifyNoForeignWindow()
        if (broken) return null // foreign window intruded between action and this verification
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
        val root = driver.currentActiveRoot() ?: return failObservation(
            SendObservationFailure(SendFaultKind.WINDOW_DRIFT, "active root unavailable before input"),
        )
        val inputNode = unique(root, profile.chatInput) ?: return failObservation(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "chat input anchor missing or ambiguous before input"),
        )
        val accepted = driver.inputText(inputNode, text)
        if (accepted) {
            bumpRevision() // the adapter's own action is an observable session event
            // Post-action sentinel: a foreign window here breaks the session; the action
            // result stays honest (accepted), and the NEXT snapshot reports null so the
            // core resolves UNKNOWN with the FOREIGN_WINDOW class, never success.
            verifyNoForeignWindow()
        }
        return accepted
    }

    @Synchronized
    override fun sendIfUnchanged(before: SendSnapshotV2): Boolean {
        val fresh = snapshot() ?: return false
        if (!fresh.ledgerMatches(before)) return false
        val root = driver.currentActiveRoot() ?: return failObservation(
            SendObservationFailure(SendFaultKind.WINDOW_DRIFT, "active root unavailable before send"),
        )
        val sendNode = unique(root, profile.sendButton) ?: return failObservation(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "send anchor missing or ambiguous before send"),
        )
        val accepted = driver.click(sendNode)
        if (accepted) {
            bumpRevision() // v1 parity: the send action bumps the observation revision
            // Post-action sentinel: same honesty contract as inputIfUnchanged — the action
            // result reflects the action; a broken session surfaces at the next snapshot.
            verifyNoForeignWindow()
        }
        return accepted
    }

    override fun pause() = driver.sleep(pollIntervalMs)

    // ---- observation ----

    /** Record the failure and report false without breaking the whole session. */
    private fun failObservation(failure: SendObservationFailure): Boolean {
        if (lastFailure == null) lastFailure = failure
        return false
    }

    private fun observe(): Observation? {
        val root = driver.currentActiveRoot() ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.WINDOW_DRIFT, "active root unavailable"),
        )
        val windowToken = "${root.packageName ?: "unknown"}#${root.windowId ?: -1}"
        if (windowToken.substringBefore('#') != expectedScope.windowGeneration.substringBefore('#')) {
            return failObservationNullable(
                SendObservationFailure(SendFaultKind.WINDOW_DRIFT, "active window package drift"),
            )
        }
        val titleNode = unique(root, profile.chatTitle) ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "chat title anchor missing or ambiguous"),
        )
        val title = titleNode.text ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "chat title anchor carries no text"),
        )
        val listNode = unique(root, profile.messageList) ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "message list anchor missing or ambiguous"),
        )
        val inputNode = unique(root, profile.chatInput) ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "chat input anchor missing or ambiguous"),
        )
        val sendNode = unique(root, profile.sendButton) ?: return failObservationNullable(
            SendObservationFailure(SendFaultKind.OBSERVATION_UNAVAILABLE, "send anchor missing or ambiguous"),
        )
        val draft = inputNode.text ?: ""
        val rowNodes = engine.resolveAll(listNode, profile.messageRow).distinctBy { it.identityKey() }
        val rows = mutableListOf<ObservedRow>()
        for (rowNode in rowNodes) {
            val textNodes = engine.resolveAll(rowNode, profile.rowTextNode).distinctBy { it.identityKey() }
            if (textNodes.size != 1) return failObservationNullable( // zero or ambiguous row text is untrusted
                SendObservationFailure(SendFaultKind.TREE_BROKEN, "row text anchor missing or ambiguous"),
            )
            val rowText = textNodes.single().text ?: return failObservationNullable(
                SendObservationFailure(SendFaultKind.TREE_BROKEN, "row text anchor carries no text"),
            )
            val outgoing = isOutgoingRow(rowNode)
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

    private fun failObservationNullable(failure: SendObservationFailure): Observation? {
        failObservation(failure)
        return null
    }

    /** Outgoing direction: marker presence, plus the profile's geometry rule when set (W8 A1).
     *  Empty row/marker bounds or a marker on the wrong side of the row simply does not
     *  count — direction is never guessed from presence alone when geometry is required. */
    private fun isOutgoingRow(rowNode: cn.worktool.open.core.accessibility.tree.UiNode): Boolean {
        val rule = profile.outgoingGeometry ?: return engine.resolveAll(rowNode, profile.outgoingMarker).isNotEmpty()
        val rowBounds = rowNode.bounds
        if (rowBounds.isEmpty) return false
        return engine.resolveAll(rowNode, profile.outgoingMarker).any { marker ->
            val b = marker.bounds
            !b.isEmpty && (if (rule.markerCenterInRightHalf) b.centerX > rowBounds.centerX else b.centerX < rowBounds.centerX)
        }
    }

    /** Prefix continuity: the ledger may only grow at the tail; any other change is a
     *  permanent break (returns false and marks the session broken). */
    private fun applyContinuity(observed: Observation): Boolean {
        if (observed.rows.size < ledger.size) return breakSession(
            SendObservationFailure(SendFaultKind.TREE_BROKEN, "ledger shrank (tracked rows disappeared)"),
        )
        for (i in ledger.indices) {
            val tracked = ledger[i]
            val current = observed.rows[i]
            if (tracked.outgoing != current.outgoing || tracked.text != current.text) return breakSession(
                SendObservationFailure(SendFaultKind.TREE_BROKEN, "tracked row changed or reordered"),
            )
            // W8 A2 stability gate: LOCAL_FAILED needs stableObservations consecutive failed
            // observations (W7 trajectory evidence: the status slot blips on the success
            // path too — t+0.3s absent, t+2s present on a delivered row; a one-shot mint
            // would permanently misjudge healthy sends). Once LOCAL_FAILED, permanence is
            // unchanged; a transient blip resets both streaks symmetrically.
            if (current.failed) {
                tracked.consecutiveFailedObservations += 1
                tracked.consecutiveObservations = 0
                if (tracked.state != SendRowStateV2.LOCAL_FAILED &&
                    tracked.consecutiveFailedObservations >= stableObservations
                ) {
                    tracked.state = SendRowStateV2.LOCAL_FAILED
                }
            } else if (tracked.state != SendRowStateV2.LOCAL_FAILED) {
                tracked.consecutiveFailedObservations = 0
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
                consecutiveObservations = if (observed.rows[i].failed) 0 else 1,
                // W8 A2: the first observation never mints LOCAL_FAILED directly; the
                // stability gate in applyContinuity decides on the next snapshots.
                consecutiveFailedObservations = if (observed.rows[i].failed) 1 else 0,
                state = SendRowStateV2.OBSERVED,
            )
        }
        return true
    }

    @Synchronized
    private fun bumpRevision() { revision += 1 }

    /** Exactly one distinct node or null (never the first "best" match). */
    private fun unique(root: cn.worktool.open.core.accessibility.tree.UiNode, def: SelectorDef) =
        engine.resolveAll(root, def).distinctBy { it.identityKey() }.singleOrNull()
}
