/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 指令 225 MODIFY_GROUP_MEMBER_INFO（FR-10 修改群成员备注/标签）：
 * 会话列表进入群聊 → 群设置 → 成员列表定位成员 → 成员详情改备注/标签 → 返回。
 *
 * 风险级（FR-53）：L0（改备注/标签未列入 L1/L2 清单；分级策略可配置）。
 */
class ModifyGroupMemberInfoExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.ModifyGroupMemberInfo>() {

    override val commandType: Int get() = MessageTypes.MODIFY_GROUP_MEMBER_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.ModifyGroupMemberInfo): ExecutionPlan {
        val steps = buildList {
            add(CommonSteps.openConversation(rules, intent.targetGroup))
            add(CommonSteps.awaitChatReady(rules, timeouts))
            add(CommonSteps.openGroupSettings(rules, timeouts))
            add(openMemberStep(intent.memberName))
            if (intent.markName != null) {
                add(editMarkStep(intent.memberName, intent.markName))
            }
            if (intent.tagList.isNotEmpty()) {
                add(setTagsStep(intent.memberName, intent.tagList))
            }
            add(confirmMemberEditStep())
            if (intent.markName != null) add(verifyMarkSavedStep(intent.markName))
            add(backToChatStep())
        }
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = buildString {
                append("member=${intent.memberName}")
                append(", markName=${intent.markName ?: "无"}")
                append(", tags=${intent.tagList.size}")
                if (intent.tagList.isNotEmpty()) {
                    append(intent.tagList.joinToString(prefix = "（", separator = "、", postfix = "）"))
                }
            },
            steps = steps,
        )
    }

    private fun openMemberStep(memberName: String): PlanStep = PlanStep(
        id = "open-member",
        description = "在群设置成员列表定位成员「$memberName」并进入其详情页",
    ) { driver ->
        // 2026-11-30 真机实证：群设置页成员格子的标签是不可点 TextView——对它 ACTION_CLICK 返回 true 却可能不导航，
        // 或在网格重排（上一次改备注后标签变化）的瞬间落到相邻格子（实测出现「找 嘻嘻哈哈 却打开了 ovan 的页」）。
        // 改备注是写操作，开错页就是改错人：① 点最近可点祖先（格子本身）；② 进页后必须看到**该成员的名字**才继续。
        val member = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "成员「$memberName」") { root ->
            findMemberLabel(root, memberName)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "群设置成员列表未找到「$memberName」（格子标签显示的是备注时请用备注名；长备注在无障碍树里会被截断，用前缀即可）",
        )
        var target = member
        var hops = 0
        while (!target.isClickable && hops < 6) { target = target.parent ?: break; hops += 1 }
        val clicked = clickOrReject(driver, target, "成员「$memberName」")
        if (clicked is StepOutcome.Failure) return@PlanStep clicked
        // 受理≠导航、导航≠开对人：成员详情页（真人/机器人）都显示成员名；补点一次后仍看不到即如实失败，不进入改写。
        fun onMemberPage(): Boolean = driver.currentRoot()?.let { root ->
            rules.findByText(root, "查看全部群成员") == null && findMemberLabel(root, memberName) != null
        } == true
        if (!onMemberPage()) {
            driver.sleep(600)
            if (!onMemberPage()) {
                val again = clickOrReject(driver, target, "成员「$memberName」（补点）")
                if (again is StepOutcome.Failure) return@PlanStep again
                driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "成员「$memberName」详情页") { root ->
                    if (rules.findByText(root, "查看全部群成员") == null) findMemberLabel(root, memberName) else null
                } ?: return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.VERIFY_FAILED,
                    "打开的成员页不是「$memberName」（拒绝在未经核对的页面上改备注）",
                )
            }
        }
        StepOutcome.Success
    }

    private fun editMarkStep(memberName: String, markName: String): PlanStep = PlanStep(
        id = "edit-member-mark",
        description = "将成员「$memberName」备注改为「$markName」",
    ) { driver ->
        // 2026-11-30 真机（企微 5.0.13）：成员详情页（ContactDetailBaseContentActivity）上**没有**备注输入框，只有一行
        // 「设置备注和描述」（不可点文字，可点的是外层 RelativeLayout）；点进去是二级页 ContactRemarkColleagueEditActivity：
        // EditText d67（预填当前显示名）+ 右上「保存」。机器人成员（NewAiRobotDetailActivity）没有这一行 → 如实失败。
        // 夹具/旧形态若详情页直接带输入框，照旧不点入口。
        if (driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.MEMBER_MARK_INPUT) } == null) {
            val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "成员详情「设置备注和描述」入口") { root ->
                rules.findByText(root, "设置备注和描述")
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.STEP_TIMEOUT,
                "成员详情页没有备注输入框，也没有「设置备注和描述」入口（机器人成员？）",
            )
            var target = entry
            var hops = 0
            while (!target.isClickable && hops < 6) { target = target.parent ?: break; hops += 1 }
            val clicked = clickOrReject(driver, target, "「设置备注和描述」")
            if (clicked is StepOutcome.Failure) return@PlanStep clicked
        }
        val input = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "备注输入框") { root ->
            rules.find(root, WeworkSelectorIds.MEMBER_MARK_INPUT)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "备注输入框未出现（${timeouts.awaitNodeMs}ms）",
        )
        if (!driver.inputText(input, markName)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "输入成员备注被界面拒绝",
            )
        }
        StepOutcome.Success
    }

    /** 标签设置：真机 5.0.13 的备注页只有「备注」「描述」两栏，没有标签输入 → 选择器保持占位、如实失败（2026-11-30 实证）。 */
    private fun setTagsStep(memberName: String, tags: List<String>): PlanStep = PlanStep(
        id = "set-member-tags",
        description = "为成员「$memberName」设置标签 ${tags.joinToString("、")}",
    ) { driver ->
        val input = driver.currentRoot()
            ?.let { rules.find(it, WeworkSelectorIds.MEMBER_TAG_INPUT) }
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "成员详情标签输入框缺失（无法设置标签）",
            )
        if (!driver.inputText(input, tags.joinToString(","))) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "写入标签被界面拒绝",
            )
        }
        StepOutcome.Success
    }

    private fun confirmMemberEditStep(): PlanStep = PlanStep(
        id = "confirm-member-edit",
        description = "确认成员信息修改",
    ) { driver ->
        // 真机：备注页右上角「保存」（TextView o70）；有界等待——点进二级页后输入框与按钮同帧出现，但保险起见
        val confirm = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "备注页「保存」") { root ->
            rules.find(root, WeworkSelectorIds.MEMBER_MARK_CONFIRM)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "备注页「保存」按钮缺失",
        )
        var target = confirm
        var hops = 0
        while (!target.isClickable && hops < 6) { target = target.parent ?: break; hops += 1 }
        clickOrReject(driver, target, "备注页「保存」")
    }

    /** 写入后验（独立审计二轮，中）：「保存」点击受理≠写入。真机保存后回到成员详情页，备注行 = 新备注才算成功。 */
    private fun verifyMarkSavedStep(markName: String): PlanStep = PlanStep(
        id = "verify-mark-saved",
        description = "校验成员详情页已显示新备注",
    ) { driver ->
        val shown = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "详情页新备注") { root ->
            val onSettings = rules.findByText(root, "查看全部群成员") != null
            if (onSettings) null else findMemberLabel(root, markName)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "保存后成员详情页未见新备注「$markName」（保存未被界面受理？）",
        )
        StepOutcome.Success
    }

    private fun backToChatStep(): PlanStep = PlanStep(
        id = "back-to-chat",
        description = "返回群聊天页（尽力：成功判据是备注已写入，归位失败不改判）",
    ) { driver ->
        // 真机（2026-11-30）：写入后输入法弹着（第一次 BACK 只关键盘）→ 保存后回到成员详情页 → 群设置页 → 聊天页。
        // 全局返回是异步的：不等落定就连按会冲过头（真机 4 次返回停在群设置页）。每次返回后等页面落定再判，最多四次。
        fun onChat(): Boolean = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_INPUT) } != null
        var backs = 0
        while (backs < 4 && !onChat()) {
            if (Thread.currentThread().isInterrupted) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.STEP_ERROR, "返回群聊页被中断")
            if (!driver.goBack()) break
            backs += 1
            driver.sleep(HOME_SETTLE_MS)
        }
        // 归位是善后不是成功判据（独立审计二轮，中）：此前返回失败会让「备注已写入」的指令回执 failed。
        StepOutcome.Success
    }

    private companion object {
        const val HOME_SETTLE_MS = 500L
    }

    /**
     * 成员标签定位：精确文本优先；真机实证（2026-11-30）格子标签在无障碍树里是**截断文本**（长备注只留前半截），
     * 所以精确不中时接受「唯一的前缀命中」（页面文本以 memberName 开头且 memberName ≥4 字）——多个命中即歧义不猜。
     * 短名（<4 字）不做前缀放宽：开错页就是改错人。
     */
    private fun findMemberLabel(root: UiNode, memberName: String): UiNode? {
        // 独立审计（2026-11-30 二轮，高）：精确路径此前取先序第一个——两人标签截断后同名、或两人本就同名时，
        // 会开到第一个并在详情页核对（同一放宽规则）写穿。精确也要求**唯一**；前缀同理。多命中即歧义，不猜。
        val exact = rules.findAllByText(root, memberName)
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        if (memberName.length < 4) return null
        val hits = rules.findAllTextContains(root, memberName).filter { it.text?.startsWith(memberName) == true }
        return if (hits.size == 1) hits.single() else null
    }

    private fun clickOrReject(driver: UiDriver, node: UiNode, what: String): StepOutcome =
        if (driver.click(node)) {
            StepOutcome.Success
        } else {
            StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击$what 被界面拒绝")
        }
}
