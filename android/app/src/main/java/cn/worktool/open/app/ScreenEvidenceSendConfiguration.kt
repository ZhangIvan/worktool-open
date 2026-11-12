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
