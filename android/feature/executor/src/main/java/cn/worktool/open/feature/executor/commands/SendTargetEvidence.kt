/*
 * Copyright 2026 WorkTool-Open contributors; Apache-2.0 (see LICENSE).
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.rules.SelectorEngine
import cn.worktool.open.feature.executor.runtime.UiDriver
import java.security.MessageDigest

/**
 * W1 block 1a — real-machine identity verification chain for trusted-send targets
 * (V2 contract §五.4: "目标唯一不是标题节点只有一个；account/targetId从配置复制不是实机身份核验").
 *
 * The configured [SendScope] (device/account/appVersion/windowGeneration/targetId) is
 * administrative input, NOT proof that the observed chat screen belongs to that target.
 * This file defines the evidence structure and collection seam that BINDS the configured
 * target to observed window/tree facts:
 *
 *  1. window binding — package + windowId of the ACTIVE window the anchors were resolved in;
 *  2. anchor binding — structural identity keys of the unique chat-title node and the unique
 *     message-list container resolved with the CALIBRATED profile selectors (never guessed:
 *     missing or ambiguous anchors are returned as verdicts, not "best match");
 *  3. title binding — the text observed at the title node must equal the configured
 *     targetRoom (a same-titled second node anywhere in the anchored subtree is ambiguity);
 *  4. digest — a structural digest over (1)-(3) so receipts/audit logs can reference the
 *     exact evidence without persisting message bodies.
 *
 * This chain proves "the configured target is bound to THIS observed window/tree" — it does
 * NOT prove action attribution (that is the observation ledger + E-1 clause in
 * [TrustedTextSendV2]) and does NOT invent stable platform identities (rowIds stay
 * adapter-minted observation ordinals).
 */
data class TargetBindingEvidence(
    /** Package of the active window the anchors were resolved in (never a fallback root). */
    val windowPackage: String,
    /** Window id observed at collection time; null when the platform did not expose one. */
    val windowId: Int?,
    /** Structural identity key of the unique title anchor node. */
    val titleNodeKey: String,
    /** Text observed at the title anchor (equals the configured targetRoom when BOUND). */
    val observedTitle: String,
    /** Structural identity key of the unique message-list container anchor. */
    val listContainerKey: String,
    /** Row count resolved under the list container at collection time. */
    val observedRowCount: Int,
    /** Structural digest binding window + anchors + title (see [SendScopeIdentityChain.bindingDigest]). */
    val treeDigest: String,
    /** Wall clock of the observation; informational, never an authorization token. */
    val collectedAtMillis: Long,
    /** Calibration artifact reference the collector's selectors were calibrated against. */
    val evidenceRef: String,
)

/** Closed vocabulary; never carries platform strings beyond package names. */
enum class TargetIdentityVerdict {
    /** Configured target is bound to the observed window/tree (title matches, anchors unique). */
    BOUND,

    /** The title anchor resolved uniquely but its text differs from the configured target. */
    TITLE_MISMATCH,

    /** A calibrated anchor resolved to zero distinct nodes. */
    ANCHOR_MISSING,

    /** A calibrated anchor resolved to more than one distinct node. */
    ANCHOR_AMBIGUOUS,

    /** No active root, or the active root belongs to a package other than the calibrated one. */
    WINDOW_MISSING,

    /** The active root's package is not the profile's calibrated target package. */
    WINDOW_FOREIGN,

    /** No calibrated profile is registered for the installed target version. */
    UNCALIBRATED,
}

/** Result of one collection pass: the verdict plus evidence only when BOUND. */
data class TargetIdentityEvidence(
    val verdict: TargetIdentityVerdict,
    val binding: TargetBindingEvidence?,
) {
    init { require((verdict == TargetIdentityVerdict.BOUND) == (binding != null)) }
}

/**
 * Collection seam implemented by adapters that can observe the live accessibility tree.
 * Implementations MUST NOT guess selectors: anchors come from a calibrated
 * [CalibratedChatEvidenceProfile]; any missing/ambiguous anchor returns the matching
 * non-BOUND verdict with null binding and zero side effects.
 */
interface SendTargetEvidenceCollector {
    fun collect(targetRoom: String): TargetIdentityEvidence
}

/**
 * Pure-Kotlin collector over the production [UiDriver] seam and a calibrated profile.
 * JVM-testable against synthetic trees exactly like [AccessibilityTrustedTextUi].
 */
class AccessibilitySendTargetEvidenceCollector(
    private val driver: UiDriver,
    private val profile: CalibratedChatEvidenceProfile,
    private val targetPackage: String = "com.tencent.wework",
    private val clock: () -> Long = System::currentTimeMillis,
) : SendTargetEvidenceCollector {

    private val engine = SelectorEngine()

    override fun collect(targetRoom: String): TargetIdentityEvidence {
        fun evidence(verdict: TargetIdentityVerdict) = TargetIdentityEvidence(verdict, null)
        if (targetRoom.isBlank()) return evidence(TargetIdentityVerdict.ANCHOR_MISSING)
        val root = driver.currentActiveRoot() ?: return evidence(TargetIdentityVerdict.WINDOW_MISSING)
        val windowPackage = root.packageName ?: return evidence(TargetIdentityVerdict.WINDOW_MISSING)
        if (windowPackage != targetPackage) return evidence(TargetIdentityVerdict.WINDOW_FOREIGN)
        val windowId = root.windowId?.takeIf { it >= 0 } ?: return evidence(TargetIdentityVerdict.WINDOW_MISSING)
        val titleNode = unique(root, profile.chatTitle)
            ?: return evidence(
                if (engine.resolveAll(root, profile.chatTitle).isEmpty())
                    TargetIdentityVerdict.ANCHOR_MISSING else TargetIdentityVerdict.ANCHOR_AMBIGUOUS,
            )
        val observedTitle = titleNode.text ?: return evidence(TargetIdentityVerdict.ANCHOR_MISSING)
        val listNode = unique(root, profile.messageList)
            ?: return evidence(
                if (engine.resolveAll(root, profile.messageList).isEmpty())
                    TargetIdentityVerdict.ANCHOR_MISSING else TargetIdentityVerdict.ANCHOR_AMBIGUOUS,
            )
        // A second distinct node carrying the same title text inside the anchored window
        // is ambiguity even when the title selector resolved uniquely (V2 §五.2).
        val sameTitleNodes = countNodesWithTitle(root, targetRoom)
        if (sameTitleNodes != 1 || observedTitle != targetRoom)
            return evidence(
                if (sameTitleNodes == 0 || observedTitle != targetRoom)
                    TargetIdentityVerdict.TITLE_MISMATCH else TargetIdentityVerdict.ANCHOR_AMBIGUOUS,
            )
        val rowCount = engine.resolveAll(listNode, profile.messageRow).distinctBy { it.identityKey() }.size
        val binding = TargetBindingEvidence(
            windowPackage = windowPackage,
            windowId = windowId,
            titleNodeKey = titleNode.identityKey(),
            observedTitle = observedTitle,
            listContainerKey = listNode.identityKey(),
            observedRowCount = rowCount,
            treeDigest = "",
            collectedAtMillis = clock(),
            evidenceRef = profile.evidenceRef,
        )
        return TargetIdentityEvidence(
            TargetIdentityVerdict.BOUND,
            binding.copy(treeDigest = SendScopeIdentityChain.bindingDigest(binding)),
        )
    }

    /** Exactly one distinct node or null (never the first "best" match). */
    private fun unique(root: cn.worktool.open.core.accessibility.tree.UiNode, def: SelectorDef) =
        engine.resolveAll(root, def).distinctBy { it.identityKey() }.singleOrNull()

    private fun countNodesWithTitle(
        root: cn.worktool.open.core.accessibility.tree.UiNode,
        title: String,
        ): Int {
        var count = 0
        fun visit(node: cn.worktool.open.core.accessibility.tree.UiNode) {
            if (node.text == title) count += 1
            for (i in 0 until node.childCount) node.childAt(i)?.let(::visit)
        }
        visit(root)
        return count
    }
}

/**
 * Derives and audits the scope-identity chain. A [SendScope] whose windowGeneration was
 * copied from configuration is NOT execution-ready evidence; only a BOUND verdict may
 * mint a window-bound scope, and the minted scope records the observed window token so
 * the v2 core's scope equality gate rejects any later drift.
 */
object SendScopeIdentityChain {

    /** Canonical structural digest over the binding evidence (no message bodies). */
    fun bindingDigest(binding: TargetBindingEvidence): String {
        val canonical = listOf(
            binding.windowPackage,
            binding.windowId?.toString() ?: "unknown",
            binding.titleNodeKey,
            binding.observedTitle,
            binding.listContainerKey,
            binding.observedRowCount.toString(),
            binding.evidenceRef,
        ).joinToString("\u001f")
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Provision a window-bound scope for ONE command targeting [targetRoom], from the
     * configured administrative identity + observed evidence. The configured template's
     * [SendScope.windowGeneration] MUST be blank ("not yet bound") — only a BOUND verdict
     * mints the observed window token; every other verdict, a title mismatch, or a
     * pre-filled windowGeneration returns null (refuse, never fall back to configured
     * identity as evidence). device/account/appVersion/targetId stay administrative
     * fields — the chain binds what is observable (window, anchors, title), and the
     * account/targetId copy is explicitly NOT treated as machine identity proof.
     */
    fun provisionScope(configured: SendScope, targetRoom: String, evidence: TargetIdentityEvidence): SendScope? {
        if (targetRoom.isBlank()) return null
        if (configured.windowGeneration.isNotBlank()) return null // templates must start unbound
        if (listOf(configured.device, configured.account, configured.appVersion, configured.targetId).any { it.isBlank() }) return null
        val binding = evidence.binding ?: return null
        if (evidence.verdict != TargetIdentityVerdict.BOUND) return null
        if (binding.observedTitle != targetRoom) return null
        if (binding.windowPackage.isBlank()) return null
        val windowId = binding.windowId?.takeIf { it >= 0 } ?: return null
        val observedWindowToken = "${binding.windowPackage}#$windowId"
        return configured.copy(windowGeneration = observedWindowToken)
    }

    /** True when [scope] still matches the binding evidence (scope drift audit). */
    fun matchesEvidence(scope: SendScope, evidence: TargetIdentityEvidence): Boolean {
        val binding = evidence.binding ?: return false
        val windowId = binding.windowId?.takeIf { it >= 0 } ?: return false
        return scope.valid() && evidence.verdict == TargetIdentityVerdict.BOUND &&
            scope.windowGeneration == "${binding.windowPackage}#$windowId" &&
            scope.targetId == binding.observedTitle
    }
}
