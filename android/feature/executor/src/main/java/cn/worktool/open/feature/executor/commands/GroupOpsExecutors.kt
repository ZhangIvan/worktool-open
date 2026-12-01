/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.ExtendedCommandTypes
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 指令 219 DISMISS_GROUP 解散群（docs/10 B3，**L2**：需群主身份、解散不可逆；
 * FR-53 独立 approver 由服务端治理，端侧执行前复检）：
 * 进群 → 群设置 →「解散群聊」→ 确认弹窗 → 校验群会话消失。
 */
const val MAX_MANAGE_SCROLLS = 3

class DismissGroupExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.DismissGroup>() {

    override val commandType: Int get() = MessageTypes.DISMISS_GROUP

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L2

    override fun buildTypedPlan(intent: CommandIntent.DismissGroup): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "groupName=${intent.groupName}",
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                openManageStep(),
                openDismissStep(),
                confirmDismissStep(),
                verifyDismissedStep(),
            ),
            afterRun = { driver -> CommonSteps.returnHomeQuietly(driver, rules) },
        )

    /** 2026-11-30 真机：解散入口在群设置页「群管理」行 → 二级页 GroupManagerActivity（非群主只见「仅群主或群管理员可管理」）。 */
    private fun openManageStep(): PlanStep = PlanStep(
        id = "open-manage",
        description = "在群设置页点击「群管理」行（首屏之下则有界向下滚动再找）",
    ) { driver ->
        var entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「群管理」行") { root ->
            rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_MANAGE_ENTRY)
        }
        var scrolls = 0
        var pagerMissing = false
        // 真机 11-30/12-01 实证：紧接建群的解散约一半首发在此失败——「群管理」行在首屏之下。
        // 有界：最多 3 次向下滚（主体 ViewPager pnv），每次落定后再找；滚动被拒（到底）即停。
        while (entry == null && scrolls < MAX_MANAGE_SCROLLS) {
            val pager = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.SETTINGS_PAGER) }
            if (pager == null) { pagerMissing = true; break }
            if (!driver.scroll(pager, ScrollDirection.FORWARD)) break
            scrolls += 1
            driver.sleep(600)
            entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "滚动后的「群管理」行") { root ->
                rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_MANAGE_ENTRY)
            }
        }
        entry ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            if (pagerMissing) "群设置页未出现主体容器（pnv），无法向下找「群管理」行"
            else "群设置页滚动 $scrolls 次后仍无「群管理」行（非群主身份族？）",
        )
        val clicked = CommonSteps.clickViaAncestor(driver, entry, "「群管理」行")
        if (clicked is StepOutcome.Failure) return@PlanStep clicked
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群管理页「解散群聊」入口") { root ->
            rules.find(root, WeworkSelectorIds.SETTINGS_DISMISS_ENTRY)
        }?.let { StepOutcome.Success } ?: StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "群管理页未出现「解散群聊」（仅群主可解散）")
    }

    private fun openDismissStep(): PlanStep = PlanStep(
        id = "open-dismiss",
        description = "在群管理页点击「解散群聊」",
    ) { driver ->
        val entry = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.SETTINGS_DISMISS_ENTRY) }
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "「解散群聊」入口不可见")
        val clicked = CommonSteps.clickViaAncestor(driver, entry, "「解散群聊」入口")
        if (clicked is StepOutcome.Failure) return@PlanStep clicked
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "解散确认弹窗") { root ->
            rules.find(root, WeworkSelectorIds.DIALOG_DISMISS_TEXT)
        }?.let { StepOutcome.Success } ?: StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "点「解散群聊」后未出现确认弹窗（界面拒绝解散入口）")
    }

    private fun confirmDismissStep(): PlanStep = PlanStep(
        id = "confirm-dismiss",
        description = "在「解散群聊后，所有群成员都会被移出群聊」弹窗点击「解散」（不可逆）",
    ) { driver ->
        val confirm = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.DIALOG_DISMISS_CONFIRM) }
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "解散确认弹窗缺「解散」按钮")
        CommonSteps.clickViaAncestor(driver, confirm, "解散确认「解散」")
    }

    /** 真机后验（2026-11-30）：解散后回到聊天页，标题变「群聊」，列表出现「你已解散群聊，所有群成员被移出了群聊」。 */
    private fun verifyDismissedStep(): PlanStep = PlanStep(
        id = "verify-dismissed",
        description = "校验聊天页出现「你已解散群聊」提示",
    ) { driver ->
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "解散提示") { root ->
            rules.find(root, WeworkSelectorIds.DISMISSED_NOTICE)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "点「解散」后未见「你已解散群聊」提示（解散未生效？）",
        )
        StepOutcome.Success
    }
}

/**
 * 指令 244 EXIT_GROUP 退出群聊（docs/10 B3，L1；**异常不重试**语义在回执/调度面）：
 * 进群 → 群设置 →「退出群聊」→（群主身份被拦截 → ILLEGAL_OPERATION 不退出）→
 * 确认弹窗「退出」→ 校验退出成功。
 */
class ExitGroupExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.ExitGroup>() {

    override val commandType: Int get() = ExtendedCommandTypes.EXIT_GROUP

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L2

    override fun buildTypedPlan(intent: CommandIntent.ExitGroup): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "groupName=${intent.groupName}",
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                openExitStep(),
                confirmExitStep(),
                verifyExitedStep(intent),
            ),
        )

    private fun openExitStep(): PlanStep = PlanStep(
        id = "open-exit",
        description = "在群设置页点击「退出群聊」入口",
    ) { driver ->
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「退出群聊」入口") { root ->
            rules.find(root, WeworkSelectorIds.SETTINGS_EXIT_ENTRY)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "「退出群聊」入口未出现（目标不是群聊？）",
        )
        CommonSteps.clickOrReject(driver, entry, "「退出群聊」入口")
    }

    private fun confirmExitStep(): PlanStep = PlanStep(
        id = "confirm-exit",
        description = "识别退出拦截（群主身份）或确认弹窗并点击「退出」",
    ) { driver ->
        // 群主拦截：页面提示「当前身份为群主 / 请转让群主后退出」→ 拦截退出
        val ownerBlock = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "退出确认态") { root ->
            rules.findTextContains(root, "群主") ?: rules.find(root, WeworkSelectorIds.DIALOG_CONFIRM)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "未找到退群确认框，未确认退出",
        )
        val blocked = ownerBlock.text?.let { it.contains("群主") } == true
        if (blocked) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ILLEGAL_OPERATION,
                "当前身份为群主，请转让群主后退出（拦截退出）",
            )
        }
        CommonSteps.clickOrReject(driver, ownerBlock, "退群确认「确定」")
    }

    private fun verifyExitedStep(intent: CommandIntent.ExitGroup): PlanStep = PlanStep(
        id = "verify-exited",
        description = "返回会话列表校验已退出并清空「${intent.groupName}」",
    ) { driver ->
        if (!driver.goBack()) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "返回列表失败，不能确认群操作结果")
        val root = driver.currentRoot() ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "列表不可读，不能确认群操作结果")
        val lists = rules.findAll(root, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER)
        if (lists.size != 1) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "会话列表范围不明确，不能确认群操作结果")
        val stillThere = rules.findByText(lists.single(), intent.groupName)
        if (stillThere != null) {
            StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED,
                "已提交退出但会话仍可见（请核实群状态）",
            )
        } else {
            StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "目标未显示不等于操作完成；缺少绑定目标的已校准后验")
        }
    }
}

/**
 * 指令 214 SHOW_GROUP_INFO 展示/读取群信息（docs/10 B3，L1）：
 * 进群 → 群设置读取群名/群主/公告/成员列表 → 结构化推送（501 形态）。
 * 「已退出群」标记 → GROUP_EXITED 失败（对照 515 同态=成功）。
 */
class ShowGroupInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.ShowGroupInfo>() {

    override val commandType: Int get() = MessageTypes.SHOW_GROUP_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.ShowGroupInfo): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "groupName=${intent.groupName}",
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                readAndPushStep(intent),
            ),
            // 2026-11-29 真机实证：读完停在群设置页，下一条指令的会话定位必然失败——跑完后用原生驱动回消息列表。
            afterRun = { CommonSteps.returnHomeQuietly(it, rules) },
        )

    private fun readAndPushStep(intent: CommandIntent.ShowGroupInfo): PlanStep = PlanStep(
        id = "read-and-push",
        description = "读取群名/群主/公告/成员列表并结构化推送",
    ) { driver ->
        val root = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群设置页") {
            if (GroupSettingsRows.hasLabel(it, rules, "群聊名称")) it else null
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "群设置页未就绪（未进入群成员列表页族）",
        )
        if (rules.findTextContains(root, "无法在已退出的群聊中发送消息") != null) {
            return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.GROUP_EXITED, "检测到已退出的群聊：${intent.groupName}")
        }
        // 2026-11-25 审计补门:214 此前缺 512 的行唯一性/身份比对门——与 512/515 同口径。
        val nameRows = GroupSettingsRows.rowValues(root, rules, "群聊名称")
        if (nameRows.size != 1) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群详情链路歧义或读取超限；不输出结果")
        val explicit = nameRows.single().text?.trim().orEmpty()
        val groupName = GroupSettingsRows.resolveGroupName(root, rules, intent.groupName)
        if (groupName.isBlank() || (groupName != intent.groupName)) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "群详情与请求名称或备注不匹配；不输出结果",
        )
        val remarks = rules.findAllUniqueChains(root, WeworkSelectorIds.SETTINGS_GROUP_REMARK_VALUE).orEmpty()
        if (remarks.size > 1) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群备注不唯一；不输出结果")
        val owner = rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_OWNER)?.text.orEmpty()
        val announcement = rules.find(root, WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_VALUE)?.text.orEmpty()
        val members = rules.findAll(root, WeworkSelectorIds.GROUP_MEMBER_LIST_ITEM)
            .mapNotNull { it.text?.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { GroupSettingsRows.memberNames(root, rules) }
        structured.onStructuredResult(
            commandType,
            buildJsonObject {
                put("groupName", groupName)
                put("groupRemark", remarks.singleOrNull()?.text.orEmpty())
                put("explicitName", explicit.isNotEmpty() && explicit != GroupSettingsRows.UNNAMED)
                put("groupOwner", owner)
                put("groupAnnouncement", announcement)
                put("memberList", JsonArray(members.map { JsonPrimitive(it) }))
                put("memberCount", members.size)
                put("memberListPartial", GroupSettingsRows.memberListPartial(root, rules, members.size))
            },
        )
        StepOutcome.Success
    }
}
