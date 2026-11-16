/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.AccessibilitySendTargetEvidenceCollector
import cn.worktool.open.feature.executor.commands.AccessibilityTrustedTextUi
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceProfile
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import cn.worktool.open.feature.executor.commands.SendScope
import cn.worktool.open.feature.executor.commands.SendScopeIdentityChain
import cn.worktool.open.feature.executor.commands.SendWindowWatch
import cn.worktool.open.feature.executor.commands.TrustedTextUiV2
import cn.worktool.open.feature.executor.runtime.UiDriver

/** Explicit per-session v2 trusted-send provision (mirrors [TrustedTextConfiguration]). */
data class TrustedTextV2Provision(
    val scope: SendScope,
    val ui: TrustedTextUiV2,
    val profileEvidenceRef: String,
)

/**
 * 用户裁决开关（W1 块 1c）。缺省 false；没有任何生产代码路径置 true——Lab 校准表只提供界面结构。翻转它 = 用户
 * 对 TrustedTextSendV2 E-1 条款（同账号并发同文单行归因）与平台残余风险的显式裁决，
 * 不是构建默认值。203 的关闭语义在开关翻开之前保持逐字不变。
 */
internal object TrustedSendV2EnableSwitch {
    @Volatile
    var explicitlyEnabledByUserAdjudication: Boolean = false

    fun enabled(): Boolean = explicitlyEnabledByUserAdjudication
}

/** Closed blocked reasons surfaced to assembly diagnostics (never platform strings). */
enum class TrustedSendV2BlockedReason {
    NOT_ADJUDICATED,
    NO_CALIBRATED_PROFILE,
    TITLE_WINDOW_EVIDENCE_UNBOUND,
    ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE,
}

/** Only offline tests request the display-title/window observation. */
enum class TrustedSendEvidenceRequirement { WINDOW_AND_DISPLAY_TITLE, ACCOUNT_AND_CONVERSATION }

class TrustedSendV2Assembly(
    private val driver: UiDriver,
    private val windowWatch: SendWindowWatch?,
    private val targetPackage: String = "com.tencent.wework",
) {
    /**
     * 为一条目标为 [targetRoom] 的指令组装 provision。任何门失败 → null（调用方保持
     * 203 阻断路径）；[blocked] 回传首个失败门供诊断。
     */
    fun assemble(
        configured: SendScope,
        targetRoom: String,
        installedAppVersion: String,
        requiredEvidence: TrustedSendEvidenceRequirement = TrustedSendEvidenceRequirement.ACCOUNT_AND_CONVERSATION,
        blocked: (TrustedSendV2BlockedReason) -> Unit = {},
    ): TrustedTextV2Provision? {
        if (!TrustedSendV2EnableSwitch.enabled()) {
            blocked(TrustedSendV2BlockedReason.NOT_ADJUDICATED)
            return null
        }
        // This collector can only observe the window, display title and structure.
        // An administrative SendScope cannot supply a stronger runtime observation.
        if (requiredEvidence == TrustedSendEvidenceRequirement.ACCOUNT_AND_CONVERSATION) {
            blocked(TrustedSendV2BlockedReason.ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE)
            return null
        }
        val profile: CalibratedChatEvidenceProfile =
            CalibratedChatEvidenceRegistry.lookup(installedAppVersion)
                ?: run {
                    blocked(TrustedSendV2BlockedReason.NO_CALIBRATED_PROFILE)
                    return null
                }
        // Offline structural observation of the window and display title.
        val collector = AccessibilitySendTargetEvidenceCollector(driver, profile, targetPackage = targetPackage)
        val evidence = collector.collect(targetRoom)
        val scope = SendScopeIdentityChain.provisionScope(configured, targetRoom, evidence)
            ?: run {
                blocked(TrustedSendV2BlockedReason.TITLE_WINDOW_EVIDENCE_UNBOUND)
                return null
            }
        val ui = AccessibilityTrustedTextUi(
            driver = driver,
            profile = profile,
            expectedScope = scope,
            windowWatch = windowWatch,
        )
        return TrustedTextV2Provision(scope, ui, profile.evidenceRef)
    }
}

/** Session-level configuration carried into DeviceSessionLoop (mirrors TrustedTextConfiguration). */
data class TrustedSendV2Configuration(
    /**
     * Per-command administrative scope template factory: (targetRoom, installedVersion)
     * -> administrative scope request. Device/account fields originate from configuration.
     * The installed UI must independently prove the current account and conversation.
     */
    val scopeFor: (targetRoom: String, installedVersion: String) -> SendScope,
    /** Installed target (WeCom) version provider; package-manager-backed in production. */
    val installedTargetVersion: () -> String,
    val assembly: TrustedSendV2Assembly,
    internal val openWindowWatch: (() -> AutoCloseable)? = null,
)

/**
 * SessionRuntime 装配入口：开关关闭（缺省）→ null（203 保持既有阻断语义，逐字不变）；
 * 开关打开 → 组装 [TrustedSendV2Configuration]（registry/证据门仍会在逐指令装配时拒绝）。
 * 本函数是"代码就绪 + 默认关 + 显式启用开关归用户裁决"的落点。
 */
internal fun trustedSendV2SessionConfiguration(
    driverProvider: () -> UiDriver,
    scopeFor: (targetRoom: String, installedVersion: String) -> SendScope,
    installedTargetVersion: () -> String,
    watchProvider: () -> AccessibilityForeignWindowWatch,
    bindingProvider: (AccessibilityForeignWindowWatch) -> AccessibilityForeignWindowWatchBinding =
        { AccessibilityForeignWindowWatchBinding(it) },
): TrustedSendV2Configuration? {
    if (!TrustedSendV2EnableSwitch.enabled()) return null
    val watch = watchProvider()
    return TrustedSendV2Configuration(scopeFor, installedTargetVersion,
        TrustedSendV2Assembly(driverProvider(), watch),
        openWindowWatch = { bindingProvider(watch).also { it.start() } },
    )
}
