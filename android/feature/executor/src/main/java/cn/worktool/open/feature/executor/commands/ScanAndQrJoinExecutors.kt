/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.ExtendedCommandTypes
import cn.worktool.open.feature.executor.ports.QrCodeJoinPort
import cn.worktool.open.feature.executor.ports.QrJoinOutcome
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 233 is blocked before all effects: qrContent has no trusted binding to the
 * currently displayed decoded destination, and album selection is uncalibrated.
 * The historical action plan below is retained for review, not reachable production
 * functionality. A nonempty input or a visible join button cannot authorize joining.
 */
class ScanQrCodeExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.ScanQrCode>() {

    override val commandType: Int get() = MessageTypes.SCAN_QR_CODE

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.ScanQrCode): ExecutionPlan {
        val qrContent = intent.qrContent?.takeIf { it.isNotBlank() }
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = if (qrContent != null) {
                "qrContent.length=${qrContent.length}, direct=true"
            } else {
                "qrContent=null, direct=false"
            },
            steps = listOf(PlanStep("require-bound-qr-evidence", "未执行：缺二维码输入与目标页面的可信绑定") { _ ->
                StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,
                    "未执行：缺二维码输入与目标页面的可信绑定；不导航、不选择相册首图、不点击入群")
            }) + if (qrContent != null) {
                // 直传分支：跳过相机/相册步（含选图），直接进入识别结果→入群判定。
                listOf(directQrResultStep(qrContent), joinStep())
            } else {
                listOf(
                    openScanStep(),
                    openAlbumStep(),
                    pickRecentQrImageStep(),
                    awaitResultStep(),
                    joinStep(),
                )
            },
        )
    }

    /** 直传分支识别结果步：qrContent 即识别结果（消费实际值，非布尔观测）。 */
    private fun directQrResultStep(qrContent: String): PlanStep = PlanStep(
        id = "direct-qr-result",
        description = "消费直传二维码内容为识别结果（qrContent.length=${qrContent.length}，跳过相机/相册步）",
    ) { _ ->
        if (qrContent.isBlank()) {
            StepOutcome.Failure(ExecutorErrorCodes.PAYLOAD_INVALID, "qrContent 为空白，直传识别结果不成立")
        } else {
            StepOutcome.Success
        }
    }

    private fun openScanStep(): PlanStep = PlanStep(
        id = "open-scan",
        description = "打开「扫一扫」",
    ) { driver ->
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「扫一扫」入口") { root ->
            rules.find(root, WeworkSelectorIds.SCAN_ENTRY)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "未找到扫一扫按钮",
        )
        CommonSteps.clickOrReject(driver, entry, "「扫一扫」入口")
    }

    private fun openAlbumStep(): PlanStep = PlanStep(
        id = "open-album",
        description = "在扫一扫页打开「相册」选图",
    ) { driver ->
        val album = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「相册」入口") { root ->
            rules.find(root, WeworkSelectorIds.SCAN_ALBUM_ENTRY)
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "未找到扫一扫列表（相册入口缺失）")
        CommonSteps.clickOrReject(driver, album, "「相册」入口")
    }

    /**
     * 相册选图步（W4Q6 补，P4 CMD-233 待实现项）：容器+首图（最近一张二维码图）
     * 模式对齐 501/507 已校准容器族；容器内首命中=网格首图=最近一张（同 243
     * 「相册第一张」假设）。选择器为占位默认，**live 复验待校准**——真机未命中
     * 即如实失败，不猜坐标。
     */
    private fun pickRecentQrImageStep(): PlanStep = PlanStep(
        id = "pick-recent-image",
        description = "在相册网格选择最近一张二维码图（首图；live 复验待校准）",
    ) { driver ->
        val grid = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "相册图片网格容器") { root ->
            rules.find(root, WeworkSelectorIds.SCAN_ALBUM_GRID_CONTAINER)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "相册图片网格未出现（选图步选择器 live 复验待校准，未命中即如实失败）",
        )
        val recent = rules.findAll(grid, WeworkSelectorIds.SCAN_ALBUM_RECENT_IMAGE).firstOrNull()
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "相册网格内无图片条目（相册为空或网格未加载）",
            )
        CommonSteps.clickOrReject(driver, recent, "相册最近一张二维码图（首图）")
    }

    private fun awaitResultStep(): PlanStep = PlanStep(
        id = "await-result",
        description = "等待二维码识别结果页",
    ) { driver ->
        val result = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "扫码结果页") { root ->
            rules.find(root, WeworkSelectorIds.SCAN_JOIN_BUTTON) ?: rules.findByText(root, "二维码")
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "扫码结果页未出现（二维码解析失败族）",
        )
        StepOutcome.Success
    }

    private fun joinStep(): PlanStep = PlanStep(
        id = "join-group",
        description = "点击「加入群聊」（入群扫码语义）",
    ) { driver ->
        val join = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.SCAN_JOIN_BUTTON) }
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "未找到扫码后加入群聊的选择入口",
            )
        CommonSteps.clickOrReject(driver, join, "「加入群聊」")
    }
}

/**
 * 指令 243 QR_CODE_JOIN_GROUP 二维码图片 URL 入群（docs/10 B3，L1；个微侧——
 * 依赖 FR-56 WeChat 规则包，生产接线经 [QrCodeJoinPort]，企微执行器不可用面）：
 * 下载二维码写相册 → 个微「扫一扫→相册第一张→加入群聊」→ 入群结果。
 * 二维码失效 → QR_CODE_INVALID（上游 201113）；下载失败 → DOWNLOAD_FAILED。
 */
class QrCodeJoinGroupExecutor(
    private val qrJoin: QrCodeJoinPort,
) : TypedCommandExecutor<CommandIntent.QrCodeJoinGroup>() {

    override val commandType: Int get() = ExtendedCommandTypes.QR_CODE_JOIN_GROUP

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L2

    override fun buildTypedPlan(intent: CommandIntent.QrCodeJoinGroup): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "fileUrl.length=${intent.fileUrl.length}, side=WeChat(FR-56)",
            steps = listOf(
                capabilityStep(),
                downloadStep(intent),
                scanAlbumJoinStep(),
            ),
        )

    private fun capabilityStep(): PlanStep = PlanStep(
        id = "require-calibrated-wechat",
        description = "确认个微扫码流程已完成校准",
    ) { _ ->
        if (runCatching { qrJoin.calibrated }.getOrDefault(false)) StepOutcome.Success
        else StepOutcome.Failure(ExecutorErrorCodes.COMMAND_UNSUPPORTED, "243 个微扫码流程尚不可用；未下载或写入相册")
    }

    private fun downloadStep(intent: CommandIntent.QrCodeJoinGroup): PlanStep = PlanStep(
        id = "download-and-save-album",
        description = "下载二维码图片并写入系统相册（相册第一张）",
    ) { _ ->
        if (!qrJoin.downloadAndSaveToAlbum(intent.fileUrl)) {
            StepOutcome.Failure(ExecutorErrorCodes.DOWNLOAD_FAILED, "二维码图片下载或写相册失败")
        } else {
            StepOutcome.Success
        }
    }

    private fun scanAlbumJoinStep(): PlanStep = PlanStep(
        id = "wechat-scan-album-join",
        description = "个微「发现→扫一扫→相册第一张→加入群聊」流程",
    ) { _ ->
        when (qrJoin.weChatScanAlbumJoin()) {
            QrJoinOutcome.JOINED -> StepOutcome.Success
            QrJoinOutcome.QR_EXPIRED ->
                StepOutcome.Failure(ExecutorErrorCodes.QR_CODE_INVALID, "二维码已过期/失效（页面中间提示）")
            QrJoinOutcome.QR_NOT_RECOGNIZED ->
                StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "扫码无结果（非群二维码）")
        }
    }
}
