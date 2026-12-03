package cn.worktool.open.app

import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules

/**
 * Provisioned by SessionRuntime for the reliable session only: the screen-evidence
 * 203 adapter is minted per command after the existing durable journal claim
 * (ClaimedTextAuthority -> executeReliableRecord CAS; the A2-SAFE security-configuration
 * gate stays in front, unchanged — no new admission gate, no new permission).
 * Carries UI calibration parameters only. LOCAL_SENT is screen evidence; recipient
 * delivery is never claimed.
 */
data class ScreenEvidenceSendConfiguration(
    val rules: WeworkScreenRules = WeworkScreenRules(),
    val timeouts: StepTimeouts = StepTimeouts(),
)

/**
 * 装配口径（D1=③）：开关开 → 默认规则/超时的屏幕证据配置；关 → null（203 阻断语义不变）。
 * 纯函数便于单测锁定「默认关」。
 */
fun screenEvidenceSendConfigurationFor(enabled: Boolean): ScreenEvidenceSendConfiguration? =
    if (enabled) ScreenEvidenceSendConfiguration() else null
