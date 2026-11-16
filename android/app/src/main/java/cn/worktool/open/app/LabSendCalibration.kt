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
 * Historical lab selectors pinned to WeCom 5.0.13(84802). The lab build property
 * registers these selectors only and leaves 203 closed.
 *
 * The W6/W7 dossier records reported title, list, row, draft and send controls.
 * The trailing avatar rule is inferred from outgoing observations. The historical
 * material lacks a verified received text bubble and an exclusive failure marker.
 * Account and stable conversation identity require independent evidence.
 */
internal object LabSendCalibration {

    /** The reviewed selectors are pinned to the exact installed name and code. */
    private const val REVIEWED_VERSION = "5.0.13(84802)"

    private fun profileFor(appVersion: String): CalibratedChatEvidenceProfile? = when (appVersion) {
        REVIEWED_VERSION -> CalibratedChatEvidenceProfile(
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
            evidenceRef = "docs/calib/chat-evidence-5_0_13-84802.json",
        )
        else -> null
    }

    /** Register only the reviewed exact version from the lab build configuration. */
    fun install(flag: String): Boolean {
        val version = flag.trim()
        val profile = profileFor(version) ?: return false
        if (version !in CalibratedChatEvidenceRegistry.registeredVersions()) {
            CalibratedChatEvidenceRegistry.register(profile)
        }
        return true
    }
}
