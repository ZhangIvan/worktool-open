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
 * 指令 206 INIT_GROUP（FR-09 拉人建群）。
 *
 * 2026-11-30 真机校准（企微 5.0.13，所有者放行「先建群再删」）。真实流程与此前按文档假设的
 * 「先输群名再建」不同：
 *  1. 主界面右上「+」(o70) → 菜单「发起群聊」(ibi，可点的是外层 RelativeLayout)；
 *  2. 选人页 CreateConversationSelectActivity：顶层两个入口「企业通讯录」/「智能机器人」各自进入子列表
 *     （「选择联系人」/ 机器人列表），**勾选跨子列表累计**，底栏按钮文案「完成(n)」实时计数；
 *     成员行是不可点 TextView（名字），可点的是外层行；选中后头像 ImageView selected=true；
 *  3. 选满 ≥2 人点「完成(n)」→ **直接建群**，默认群名「群聊(n+1)」（没有群名输入页）；只选 1 人 = 开单聊；
 *  4. 群名在群设置页「群聊名称」行 → GroupNameEditActivity（EditText fuz + 「确定」)事后修改。
 *
 * 风险级（FR-53）：**L1（建群）**。D-4 fail-closed：selectList 为空首步拒收。
 */
class InitGroupExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.InitGroup>() {

    override val commandType: Int get() = MessageTypes.INIT_GROUP

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L1

    override fun buildTypedPlan(intent: CommandIntent.InitGroup): ExecutionPlan {
        if (intent.members.isEmpty()) {
            return ExecutionPlan(
                commandType = commandType,
                riskLevel = riskLevel(intent),
                target = intent.groupName,
                paramsSummary = "members=0（拒收：selectList 必填）",
                steps = listOf(requireSelectListStep()),
            )
        }
        if (intent.members.toSet().size != intent.members.size) {
            return ExecutionPlan(
                commandType = commandType,
                riskLevel = riskLevel(intent),
                target = intent.groupName,
                paramsSummary = "members=${intent.members.size}（拒收：名单有重复）",
                steps = listOf(requireUniqueMembersStep()),
            )
        }
        if (intent.members.size < MIN_GROUP_MEMBERS) {
            return ExecutionPlan(
                commandType = commandType,
                riskLevel = riskLevel(intent),
                target = intent.groupName,
                paramsSummary = "members=${intent.members.size}（拒收：真机只选 1 人=开单聊不建群）",
                steps = listOf(requireEnoughMembersStep(intent.members.size)),
            )
        }
        val defaultName = defaultGroupName(intent.members.size)
        val steps = buildList {
            add(openCreateMenuStep())
            add(chooseInitGroupStep())
            intent.members.forEachIndexed { index, member -> add(selectMemberStep(member, index + 1)) }
            add(confirmCreateStep(intent.members.size))
            add(verifyCreatedStep(defaultName))
            if (intent.groupName.isNotBlank() && intent.groupName != defaultName) {
                add(renameGroupStep(intent.groupName))
                add(verifyRenamedStep(intent.groupName))
            }
        }
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.groupName,
            paramsSummary = "members=${intent.members.size}${intent.members.take(5).joinToString(prefix = "（", separator = "、", postfix = "）")}",
            steps = steps,
            afterRun = { driver -> CommonSteps.returnHomeQuietly(driver, rules) },
        )
    }

    /** 真机默认群名：n 位受邀成员 + 发起人。 */
    private fun defaultGroupName(memberCount: Int): String = "群聊(${memberCount + 1})"

    private fun requireSelectListStep(): PlanStep = PlanStep(
        id = "require-select-list",
        description = "校验拉人名单（selectList）",
    ) { _ ->
        StepOutcome.Failure(
            ExecutorErrorCodes.PAYLOAD_INVALID,
            "selectList 为空：206 建群=拉人建群（FR-09），拉人名单必填" +
                "（catalog/prevalidate/upstream api-23520350 同口径；D-4 端侧 fail-closed）——空名单请用 207 或补名单",
        )
    }

    private fun requireUniqueMembersStep(): PlanStep = PlanStep(
        id = "require-unique-members",
        description = "校验拉人名单无重复",
    ) { _ ->
        StepOutcome.Failure(ExecutorErrorCodes.PAYLOAD_INVALID, "selectList 含重复成员：拉人建群按名定位，重复会导致重复勾选/误判")
    }

    private fun requireEnoughMembersStep(size: Int): PlanStep = PlanStep(
        id = "require-enough-members",
        description = "校验拉人名单人数（真机：≥2 人才建群）",
    ) { _ ->
        StepOutcome.Failure(
            ExecutorErrorCodes.PAYLOAD_INVALID,
            "selectList 只有 $size 人：企微 5.0.13 发起群聊只选 1 人会开单聊而不建群——至少 2 人",
        )
    }

    private fun openCreateMenuStep(): PlanStep = PlanStep(
        id = "open-create-menu",
        description = "回消息首页并点击右上「+」打开发起聊天菜单",
    ) { driver ->
        CommonSteps.ensureMessageHome(driver, rules)?.let { return@PlanStep it }
        val plus = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "主界面「+」入口") { root ->
            rules.find(root, WeworkSelectorIds.HOME_CREATE_PLUS)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "主界面「+」入口缺失（当前不在主界面？）",
        )
        clickOrReject(driver, plus, "「+」入口")
    }

    private fun chooseInitGroupStep(): PlanStep = PlanStep(
        id = "choose-init-group",
        description = "在菜单中选择「发起群聊」并进入选人页",
    ) { driver ->
        val menu = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "发起聊天菜单") { root ->
            rules.find(root, WeworkSelectorIds.INIT_GROUP_MENU)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "「发起群聊」菜单项未出现（${timeouts.awaitNodeMs}ms）",
        )
        val clicked = CommonSteps.clickViaAncestor(driver, menu, "「发起群聊」菜单项")
        if (clicked is StepOutcome.Failure) return@PlanStep clicked
        onPickerTop(driver)
    }

    /** 选人页顶层：标题「发起群聊」+「企业通讯录」/「智能机器人」两个入口。 */
    private fun onPickerTop(driver: UiDriver): StepOutcome {
        val ok = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "选人页顶层") { root ->
            rules.findByText(root, "企业通讯录")?.takeIf { rules.findByText(root, "发起群聊") != null && atPickerTop(root) }
        } != null
        return if (ok) StepOutcome.Success else StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「发起群聊」后未进入选人页顶层")
    }

    /**
     * 勾选一位成员：先在「企业通讯录」子列表找，找不到回顶层再进「智能机器人」；勾选后以底栏「完成(n)」计数为后验。
     * 成员行是不可点文字 → 点最近可点祖先（行）。勾选后若在子列表，返回顶层给下一位。
     */
    private fun selectMemberStep(member: String, index: Int): PlanStep = PlanStep(
        id = "select-member:$member",
        description = "在选人页勾选成员「$member」（第 $index 位）",
    ) { driver ->
        var row: UiNode? = null
        for (entry in listOf(PICKER_ENTRY_CONTACTS, PICKER_ENTRY_BOTS)) {
            val opened = openSubList(driver, entry)
            if (opened is StepOutcome.Failure) return@PlanStep opened
            // 审计（2026-12-01，高）：与 225 同类——两人同名时取先序第一个会把另一个人拉进群，且「完成(n)」计数照样通过。
            // 子列表里精确命中要求恰一；同名歧义不猜。
            row = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "成员「$member」行") { root ->
                val hits = rules.findAllByText(root, member)
                if (hits.size == 1) hits.single() else null
            }
            if (row != null) break
            // 本子列表没有：回顶层（选择保留）再试下一个入口
            val back = backToPickerTop(driver)
            if (back is StepOutcome.Failure) return@PlanStep back
        }
        val target = row ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "选人页「企业通讯录」与「智能机器人」均未唯一找到「$member」（不存在或同名歧义不猜）",
        )
        val clicked = CommonSteps.clickViaAncestor(driver, target, "成员「$member」行")
        if (clicked is StepOutcome.Failure) return@PlanStep clicked
        val counted = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「完成($index)」计数") { root ->
            rules.findByText(root, "完成($index)")
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "点「$member」后底栏未显示「完成($index)」（勾选未被受理？）",
        )
        backToPickerTop(driver)
    }

    /**
     * 真机（2026-11-30 22:02 实证）：子列表页叠在顶层之上，无障碍树里**同时**有顶层入口文字与子列表内容——
     * 「入口文字消失」不成立。子页特征：「企业通讯录」子页有标题「选择联系人」；「智能机器人」子页有分区头「企业创建的」。
     */
    private fun inContactsList(root: UiNode): Boolean = rules.findByText(root, "选择联系人") != null
    private fun inBotsList(root: UiNode): Boolean = rules.findByText(root, "企业创建的") != null
    private fun atPickerTop(root: UiNode): Boolean =
        rules.findByText(root, "企业通讯录") != null && !inContactsList(root) && !inBotsList(root)

    private fun openSubList(driver: UiDriver, entryText: String): StepOutcome {
        val inList: (UiNode) -> Boolean = if (entryText == PICKER_ENTRY_CONTACTS) ::inContactsList else ::inBotsList
        // 已在该子列表（上一位成员刚从这里选完）→ 不再点入口
        if (driver.currentRoot()?.let(inList) == true) return StepOutcome.Success
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「$entryText」入口") { root ->
            rules.findByText(root, entryText)
        } ?: return StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "选人页顶层没有「$entryText」入口")
        val clicked = CommonSteps.clickViaAncestor(driver, entry, "「$entryText」入口")
        if (clicked is StepOutcome.Failure) return clicked
        val ok = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「$entryText」子列表") { root ->
            if (inList(root)) root else null
        } != null
        return if (ok) StepOutcome.Success else StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「$entryText」后未进入子列表")
    }

    /** 从子列表回到选人页顶层（返回是异步的：落定后再判）。已在顶层则空过。 */
    private fun backToPickerTop(driver: UiDriver): StepOutcome {
        fun atTop(): Boolean = driver.currentRoot()?.let { atPickerTop(it) } == true
        if (atTop()) return StepOutcome.Success
        if (!driver.goBack()) return StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "从子列表返回选人页顶层被拒绝")
        driver.sleep(500)
        return if (atTop()) StepOutcome.Success else StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "返回后不在选人页顶层")
    }

    private fun confirmCreateStep(memberCount: Int): PlanStep = PlanStep(
        id = "confirm-create",
        description = "点击「完成($memberCount)」建群",
    ) { driver ->
        val confirm = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「完成($memberCount)」按钮") { root ->
            rules.findByText(root, "完成($memberCount)")
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "底栏「完成($memberCount)」按钮缺失（勾选计数不对？）",
        )
        clickOrReject(driver, confirm, "「完成($memberCount)」按钮")
    }

    private fun verifyCreatedStep(defaultName: String): PlanStep = PlanStep(
        id = "verify-group-created",
        description = "校验已进入新群聊天页（默认标题「$defaultName」）",
    ) { driver ->
        val title = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "新群聊天页") { root ->
            rules.find(root, WeworkSelectorIds.CHAT_TITLE)?.takeIf { it.text == defaultName }
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "建群后未见默认群「$defaultName」聊天页",
        )
        StepOutcome.Success
    }

    /** 真机：群名在建群后经群设置「群聊名称」行修改（EditText fuz + 「确定」）。 */
    private fun renameGroupStep(groupName: String): PlanStep = PlanStep(
        id = "rename-group",
        description = "群设置「群聊名称」改为「$groupName」",
    ) { driver ->
        val settings = CommonSteps.openGroupSettings(rules, timeouts).action(driver)
        if (settings is StepOutcome.Failure) return@PlanStep settings
        val row = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「群聊名称」行") { root ->
            rules.findByText(root, "群聊名称")
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "群设置页没有「群聊名称」行")
        val opened = CommonSteps.clickViaAncestor(driver, row, "「群聊名称」行")
        if (opened is StepOutcome.Failure) return@PlanStep opened
        val input = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群名输入框") { root ->
            rules.find(root, WeworkSelectorIds.GROUP_NAME_INPUT)
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.STEP_TIMEOUT, "群名编辑页输入框未出现（${timeouts.awaitNodeMs}ms）")
        if (!driver.inputText(input, groupName)) {
            return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "输入群名被界面拒绝")
        }
        val ok = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群名「确定」") { root ->
            rules.find(root, WeworkSelectorIds.GROUP_NAME_CONFIRM)
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "群名编辑页「确定」按钮缺失")
        clickOrReject(driver, ok, "群名「确定」")
    }

    private fun verifyRenamedStep(groupName: String): PlanStep = PlanStep(
        id = "verify-group-renamed",
        description = "校验群设置页显示新群名并回到聊天页核对标题",
    ) { driver ->
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群设置页新群名") { root ->
            rules.findByText(root, groupName)
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群设置页未显示新群名「$groupName」（「确定」未被受理？）")
        // 成功判据 = 设置页已显示新群名（写入后验）。回到聊天页只是善后（下一条指令由 openConversation 自己回首页再定位）：
        // 真机 22:21 实证改名已生效（219 随后按新群名找到并解散），但返回聊天页的标题核对偶发不中，不作判据。
        var backs = 0
        while (backs < 3 && driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_INPUT) } == null) {
            if (!driver.goBack()) break
            backs += 1
            driver.sleep(500)
        }
        StepOutcome.Success
    }

    private fun clickOrReject(driver: UiDriver, node: UiNode, what: String): StepOutcome =
        if (driver.click(node)) StepOutcome.Success else StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击$what 被界面拒绝")

    companion object {
        /** 真机：只选 1 人点「完成」= 开单聊，不建群。 */
        const val MIN_GROUP_MEMBERS = 2
        const val PICKER_ENTRY_CONTACTS = "企业通讯录"
        const val PICKER_ENTRY_BOTS = "智能机器人"
    }
}
