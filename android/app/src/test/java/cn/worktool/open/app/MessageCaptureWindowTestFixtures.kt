package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode

private fun rootLease(roots: () -> UiNode?): MessageCaptureWindowLease? {
    val root = roots() ?: return null
    return object : MessageCaptureWindowLease {
        override val initialRoot = root
        override fun confirmRoot() = checkNotNull(roots())
        override fun checkpoint() = Unit
        override fun close() = Unit
    }
}

internal fun MessageCollectionProfiles.createWithTestRoots(
    identity: MessageCalibrationIdentity,
    reviewRecord: ByteArray? = null,
    roots: () -> UiNode?,
): VerifiedMessageExtractor? = create(identity, reviewRecord, versionCurrent = { true }) { rootLease(roots) }

internal fun CaptureProfileRegistry.ActiveCaptureProfile.extractorWithTestRoots(
    clock: () -> Long,
    installedVersion: () -> TargetAppVersion?,
    authorization: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean,
    roots: () -> UiNode?,
): VerifiedMessageExtractor? = extractor(clock, installedVersion, authorization) { rootLease(roots) }
