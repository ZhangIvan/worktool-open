/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceProfile
import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import cn.worktool.open.feature.executor.commands.OutgoingGeometryRule

/**
 * W8 A3 lab 装配位（2026-11-15，DEC-1 链的实验位——G5 RELIABLEMODE-DECISION「B lab 实验位」先例）：
 *
 * - **生产语义逐字不变**：release / 未带 `-PworktoolLabCalibration` 的 labDebug 读到的
 *   恒为空串 → [install] 无操作，[TrustedSendV2EnableSwitch] 保持 false，
 *   203 阻断路径原样；没有任何生产路径会走到这里注册档案。
 * - **labDebug + 显式属性**（如 `-PworktoolLabCalibration=5.0.13(84802)`）：装配
 *   reviewed lab 档案并翻开裁决开关——仅供实验设备上的受控发送验证（226/203 复试轮）。
 * - 档案证据：w7 取证（chat-chat-idle/typed、chat-traj 三态、chat-fail 三态、
 *   chat-incoming）——7 锚 EVIDENCED；outgoingMarker=j3b 头像+**行右半几何谓词**
 *   （A1 能力，INFERRED：全样本出向行头像恒在行尾，入向气泡样本为零，几何谓词
 *   保证「猜不中就不判」）；failureIndicator=null（W8 轨迹实证：iup 状态槽在
 *   成功路径 t+2s 也出现并驻留，非失败独占——N1 判据下不可铸造；
 *   LOCAL_SENT 不可达=设计内安全默认）。
 */
internal object LabSendCalibration {

    /** Reviewed lab profiles keyed by appVersion（=PackageManager versionName——
     *  W10 实证：运行时 lookup 键取 versionName（如 5.0.13），非 name(code) 形态；
     *  构建属性可传任一形态，装配前归一化。证据引用见各 profile 的 evidenceRef）。 */
    private fun profileFor(appVersion: String): CalibratedChatEvidenceProfile? = when (appVersion) {
        "5.0.13" -> CalibratedChatEvidenceProfile(
            appVersion = appVersion,
            chatTitle = SelectorDef("lab.chat.title", MatchSpec(resourceId = "com.tencent.wework:id/o6j", className = "android.widget.TextView")),
            messageList = SelectorDef("lab.chat.list", MatchSpec(resourceId = "com.tencent.wework:id/j62", className = "android.widget.ListView")),
            messageRow = SelectorDef("lab.chat.row", MatchSpec(resourceId = "com.tencent.wework:id/cyi", className = "android.widget.RelativeLayout")),
            rowTextNode = SelectorDef("lab.chat.row.text", MatchSpec(resourceId = "com.tencent.wework:id/ith", className = "android.widget.TextView")),
            outgoingMarker = SelectorDef("lab.chat.outgoing.avatar", MatchSpec(resourceId = "com.tencent.wework:id/j3b")),
            outgoingGeometry = OutgoingGeometryRule(markerCenterInRightHalf = true),
            failureIndicator = null,
            chatInput = SelectorDef("lab.chat.input", MatchSpec(resourceId = "com.tencent.wework:id/iu5", className = "android.widget.EditText")),
            sendButton = SelectorDef("lab.chat.send", MatchSpec(resourceId = "com.tencent.wework:id/iu1", className = "android.widget.Button")),
            evidenceRef = "w8/lab-profile-5_0_13-84802.md（versionCode=84802 钉版；w7 取证：chat-chat-idle/typed + chat-traj×3 + chat-fail×3 + chat-incoming；INFERRED 项与设计默认如 KDoc）",
        )
        else -> null
    }

    /**
     * 幂等装配：flag 为空或无对应 reviewed 档案 → 无操作（含重复调用）。
     * flag 兼容「name」与「name(code)」两形态——归一化到 versionName（W10 实证：
     * runtime lookup 用 versionName；首轮 5.0.13(84802) 键导致 NO_CALIBRATED_PROFILE
     * 阻断，cmd 见 w10-203-result）。
     */
    fun install(flag: String): Boolean {
        val raw = flag.trim()
        if (raw.isEmpty()) return false
        val version = raw.substringBefore('(').trim().ifEmpty { raw }
        val profile = profileFor(version) ?: return false
        if (version !in CalibratedChatEvidenceRegistry.registeredVersions()) {
            CalibratedChatEvidenceRegistry.register(profile)
        }
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        return true
    }
}
