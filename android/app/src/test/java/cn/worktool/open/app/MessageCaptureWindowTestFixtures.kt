package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.protocol.WeworkMessageBean

internal fun VerifiedMessageExtractor.extract(event: AccessibilityEventSnapshot): List<WeworkMessageBean> =
    extract(event, 1L)?.bean?.let(::listOf) ?: emptyList()

internal fun testObservation(bean: WeworkMessageBean) =
    VerifiedMessageObservation(bean, CaptureObservationAttempt({ true }, { true }))

/** Delegating adapter for preexisting test-only synthetic publication assertions. */
internal fun ContinuousMessageCollection(
    extractor: VerifiedMessageExtractor?,
    generation: () -> Long?,
    admit: (Long, WeworkMessageBean) -> Boolean,
    execute: (() -> Unit) -> Unit = { it() },
): ContinuousMessageCollection = ContinuousMessageCollection(
    extractor?.let { delegate ->
        VerifiedMessageExtractor { event, observed ->
            delegate.extract(event, observed)?.let { observation ->
                observation.copy(attempt = CaptureObservationAttempt(observation.attempt.current) { bean ->
                    admit(observed, bean)
                })
            }
        }
    },
    generation,
    execute,
)

internal fun rootLease(roots: () -> UiNode?): MessageCaptureWindowLease? {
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
): VerifiedMessageExtractor? = create(identity, reviewRecord, versionCurrent = { true }, openAttempt = { CaptureObservationAttempt({ true }, { true }) }, capture = { rootLease(roots) })

internal fun CaptureProfileRegistry.ActiveCaptureProfile.extractorWithTestRoots(
    clock: () -> Long,
    installedVersion: () -> TargetAppVersion?,
    authorization: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean,
    roots: () -> UiNode?,
): VerifiedMessageExtractor? = extractor(clock, installedVersion, authorization, openAttempt = { _, _, _ -> CaptureObservationAttempt({ true }, { true }) }, capture = { rootLease(roots) })
