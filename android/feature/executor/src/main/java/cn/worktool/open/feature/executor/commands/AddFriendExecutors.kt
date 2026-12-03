/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 指令 213 ADD_FRIEND_BY_PHONE（docs/10 B2，L1；**同 type 双语义**）：
 * - 添加语义（leavingMsg 存在）：通讯录 → 添加朋友 → 手机号搜索 → 发送申请
 *   （附言 leavingMsg）。日配额 100 人次/风控由服务端治理（端侧执行前复检风险级）。
 * - 修改语义（leavingMsg 缺省）：定位联系人（name 优先，phone 兜底）→ 详情页
 *   设置备注 markName/markExtra/标签 tagList → 确定。
 * 通过后的 105 事件回调归事件面（T3.5），不在本执行器。
 */
class AddFriendByPhoneExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.AddFriendByPhone>() {

    override val commandType: Int get() = MessageTypes.ADD_FRIEND_BY_PHONE

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L1

    override fun buildTypedPlan(intent: CommandIntent.AddFriendByPhone): ExecutionPlan =
        if (intent.leavingMsg != null) addPlan(intent) else modifyPlan(intent)

    /** 添加语义：搜索手机号 → 发送好友申请（附言）。 */
    private fun addPlan(intent: CommandIntent.AddFriendByPhone): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "mode=add, phone=${intent.phone}, markName=${intent.markName != null}, " +
                "tags=${intent.tagList.size}, leavingMsg.length=${intent.leavingMsg?.length ?: 0}",
            steps = listOf(
                CommonSteps.openContactsTab(rules),
                openAddFriendStep(),
                openPhoneSearchStep(),
                inputPhoneStep(intent),
                awaitProfileStep(intent),
                sendRequestStep(intent),
            ),
        )

    /** 修改语义：定位联系人详情 → 写备注/标签 → 确定。 */
    private fun modifyPlan(intent: CommandIntent.AddFriendByPhone): ExecutionPlan {
        val locateKey = intent.name ?: intent.phone
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "mode=modify, locate=$locateKey, markName=${intent.markName != null}, " +
                "markExtra=${intent.markExtra != null}, tags=${intent.tagList.size}",
            steps = listOf(
                CommonSteps.openContactsTab(rules),
                openContactDetailStep(locateKey),
                writeMarkStep(intent),
                confirmMarkStep(),
            ),
        )
    }

    private fun openAddFriendStep(): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "open-add-friend",
            description = "进入通讯录「添加朋友」页",
        ) { driver ->
            val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「添加朋友」入口") { root ->
                rules.find(root, WeworkSelectorIds.ADD_FRIEND_ENTRY)
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.STEP_TIMEOUT,
                "「添加朋友」入口未出现（通讯录页未就绪？）",
            )
            CommonSteps.clickOrReject(driver, entry, "「添加朋友」入口")
        }

    private fun inputPhoneStep(intent: CommandIntent.AddFriendByPhone): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "input-phone",
            description = "在搜索框输入手机号并等待结果卡片",
        ) { driver ->
            val input = driver.currentRoot()
                ?.let { rules.find(it, WeworkSelectorIds.SEARCH_INPUT) }
                ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "手机号搜索框缺失")
            if (!driver.click(input) || !driver.inputText(input, intent.phone)) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "输入手机号被界面拒绝")
            }
            val result = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "搜索结果卡片") { root ->
                rules.find(root, WeworkSelectorIds.SEARCH_RESULT_ITEM)
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "手机号 ${intent.phone} 无搜索结果（号码不存在或不可见）",
            )
            // 真机：结果行「网络查找手机/邮箱：<号码>」只是入口，点它才进资料页（下一步核对）
            CommonSteps.clickOrReject(driver, result, "「网络查找」结果行")
        }

    /** 2026-12-03 真机：「添加客户」页里点「搜索手机号添加」行进入手机号搜索页。 */
    private fun openPhoneSearchStep(): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "open-phone-search",
            description = "进入「搜索手机号添加」页",
        ) { driver ->
            val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「搜索手机号添加」入口") { root ->
                rules.find(root, WeworkSelectorIds.ADD_FRIEND_PHONE_SEARCH_ENTRY)
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.STEP_TIMEOUT,
                "「搜索手机号添加」入口未出现（「添加客户」页未就绪？）",
            )
            CommonSteps.clickOrReject(driver, entry, "「搜索手机号添加」入口")
        }

    /**
     * 真机 2026-12-03：点「网络查找」后进 ContactDetailBaseContentActivity。外部微信用户资料页底部是
     * 「添加为联系人」(bs7)；本企业同事/已是联系人只有「发消息」→ 不是可添加对象，如实失败、不点「发消息」。
     */
    private fun awaitProfileStep(intent: CommandIntent.AddFriendByPhone): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "await-contact-profile",
            description = "等待资料页并确认是可添加的外部联系人",
        ) { driver ->
            val outcome = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "资料页按钮") { root ->
                rules.find(root, WeworkSelectorIds.CONTACT_ADD_FRIEND_BUTTON)
                    ?: rules.findByText(root, "发消息")
            }
            when {
                outcome == null -> StepOutcome.Failure(
                    ExecutorErrorCodes.STEP_TIMEOUT,
                    "点「网络查找」后未出现资料页（号码 ${intent.phone} 无结果或页面未就绪）",
                )
                rules.findByText(driver.currentRoot() ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "资料页不可读"), "添加为联系人") != null ->
                    StepOutcome.Success
                else -> {
                    backToHome(driver, rules)
                    StepOutcome.Failure(
                        ExecutorErrorCodes.ACTION_REJECTED,
                        "号码 ${intent.phone} 的资料页只有「发消息」（本企业同事或已是联系人），不是可添加对象",
                    )
                }
            }
        }

    private fun sendRequestStep(intent: CommandIntent.AddFriendByPhone): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "send-request",
            description = "点击「添加为联系人」发申请（附言长度=${intent.leavingMsg?.length ?: 0}）",
        ) { driver ->
            val send = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「添加为联系人」按钮") { root ->
                rules.find(root, WeworkSelectorIds.CONTACT_ADD_FRIEND_BUTTON)
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "资料页「添加为联系人」按钮缺失（已是联系人=重复添加族？）",
            )
            // 真机：按钮文案是「添加为联系人」(213/220 同一个 bs7)，语义=发申请；点后三岔见 awaitSendOutcome
            if (!driver.click(send)) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击「添加为联系人」被界面拒绝")
            }
            awaitSendOutcome(driver, rules)
        }

    private fun openContactDetailStep(locateKey: String): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "open-contact-detail",
            description = "在通讯录定位「$locateKey」并进入详情页",
        ) { driver ->
            val node = driver.currentRoot()
                ?.let { rules.findByText(it, locateKey) }
                ?: return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.NODE_NOT_FOUND,
                    "通讯录未找到「$locateKey」（备注名通则：有备注必须用备注名）",
                )
            CommonSteps.clickOrReject(driver, node, "联系人「$locateKey」")
        }

    private fun writeMarkStep(intent: CommandIntent.AddFriendByPhone): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "write-mark",
            description = "在详情页写入备注/标签（markName=${intent.markName != null}, tags=${intent.tagList.size}）",
        ) { driver ->
            val mark = intent.markName ?: intent.tagList.joinToString(",").takeIf { it.isNotEmpty() }
            if (mark == null) {
                return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.PAYLOAD_INVALID,
                    "修改语义至少需要 markName/markExtra/tagList 之一",
                )
            }
            val input = driver.currentRoot()
                ?.let { rules.find(it, WeworkSelectorIds.CONTACT_MARK_INPUT) }
                ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "备注输入框缺失")
            if (!driver.click(input) || !driver.inputText(input, mark)) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "写入备注被界面拒绝")
            }
            StepOutcome.Success
        }

    private fun confirmMarkStep(): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "confirm-mark",
            description = "点击确定保存备注修改",
        ) { driver ->
            val confirm = driver.currentRoot()
                ?.let { rules.find(it, WeworkSelectorIds.CONTACT_MARK_CONFIRM) }
                ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "备注确定按钮缺失")
            CommonSteps.clickOrReject(driver, confirm, "备注确定")
        }
}

/**
 * 指令 220 ADD_FRIEND_BY_GROUP 群内加好友（docs/10 B2，L1）：
 * 进入目标外部群 → 群设置成员列表 → 点击成员头像进资料页 →「添加好友」
 * （附言）→ 申请发出。配额/风控同 213（服务端治理）。
 */
class AddFriendByGroupExecutor(
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.AddFriendByGroup>() {

    override val commandType: Int get() = MessageTypes.ADD_FRIEND_BY_GROUP

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L1

    override fun buildTypedPlan(intent: CommandIntent.AddFriendByGroup): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "group=${intent.groupName}, member=${intent.memberName}, " +
                "markName=${intent.markName != null}, tags=${intent.tagList.size}, " +
                "leavingMsg.length=${intent.leavingMsg?.length ?: 0}",
            // 注：afterRun 只在 SUCCEEDED 执行，闸恒败时不跑——设备会停在资料页，验收计划把 220 排最后一发并显式归位。
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                openMemberDetailStep(intent),
                clickAddFriendStep(intent),
            ),
        )

    private fun openMemberDetailStep(intent: CommandIntent.AddFriendByGroup): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "open-member-detail",
            description = "在群设置成员列表点击成员「${intent.memberName}」进入资料页",
        ) { driver ->
            val member = driver.currentRoot()
                ?.let { rules.findByText(it, intent.memberName) }
                ?: return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.NODE_NOT_FOUND,
                    "群成员列表未见「${intent.memberName}」（不在本群或须用备注名）",
                )
            CommonSteps.clickOrReject(driver, member, "成员「${intent.memberName}」")
        }

    private fun clickAddFriendStep(intent: CommandIntent.AddFriendByGroup): cn.worktool.open.feature.executor.exec.PlanStep =
        cn.worktool.open.feature.executor.exec.PlanStep(
            id = "click-add-friend",
            description = "在资料页点击「添加为联系人」（附言长度=${intent.leavingMsg?.length ?: 0}）",
        ) { driver ->
            // 真机 2026-12-03（RIG78/5.0.13，外部群「111」成员资料页）：底部按钮是「添加为联系人」(bs7)；
            // 点后被企微风控拦下（弹窗 dnb「当前功能暂时被限制…」→ 企业微信团队推送「需先进行安全验证」），
            // 测试账号未实名。已取证：不是开表单也不是直发——风控优先。风控弹窗识别与退回见 awaitSendOutcome。
            val add = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「添加为联系人」按钮") { root ->
                rules.find(root, WeworkSelectorIds.CONTACT_ADD_FRIEND_BUTTON)
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "资料页无「添加为联系人」按钮（已是联系人=重复添加族，或成员资料页不是外部联系人）",
            )
            if (!driver.click(add)) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击「添加为联系人」被界面拒绝")
            }
            awaitSendOutcome(driver, rules)
        }
}

/** 点「添加为联系人」后的沉降时间（真机 2026-12-03：风控弹窗 <1s 出现）。 */
private const val ADD_TAP_SETTLE_MS = 2_000L

/**
 * 点「添加为联系人」之后（2026-12-03 真机只取证到第 1 岔）：
 * 1) 风控弹窗（TextView dnb「当前功能暂时被限制…」/企业微信团队推送「需先进行安全验证」）→ 账号资质/风控：
 *    点「我知道了」关弹窗、退回通讯录、如实 ACTION_REJECTED，绝不重试；
 * 2) 没有弹窗且按钮仍是「添加为联系人」→ 申请没发出（或页面未变化）→ VERIFY_FAILED；
 * 3) 按钮消失/变化（表单或"等待验证"态）→ NOT_CALIBRATED：不开表单、不盲点，VERIFY_FAILED 带现场描述。
 */
private fun awaitSendOutcome(driver: UiDriver, rules: WeworkScreenRules): StepOutcome {
    driver.sleep(ADD_TAP_SETTLE_MS)
    val root = driver.currentRoot()
        ?: return StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「添加为联系人」后页面不可读")
    if (rules.find(root, WeworkSelectorIds.WEWORK_RISK_RESTRICTED_NOTICE) != null) {
        rules.findByText(root, "我知道了")?.let { driver.click(it) }
        backToHome(driver, rules)
        return StepOutcome.Failure(
            ExecutorErrorCodes.ACTION_REJECTED,
            "企微风控：本次申请添加联系人被限制（需安全验证/人脸核验或账号未实名），已停止，不重试",
        )
    }
    val stillAdd = rules.find(root, WeworkSelectorIds.CONTACT_ADD_FRIEND_BUTTON)
    val formSend = rules.find(root, WeworkSelectorIds.ADD_FRIEND_SEND_BUTTON)
    return when {
        stillAdd != null -> StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「添加为联系人」后按钮未变化，申请未发出")
        formSend != null -> StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "开出附言表单（含「发送」）——表单形态未校准，未填写未发送",
        )
        else -> StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「添加为联系人」后页面既无风控提示也无发送按钮，结果不明")
    }
}


/** 退回到带底栏的主界面（最多 4 次 BACK），把设备交还到干净态。 */
private fun backToHome(driver: UiDriver, rules: WeworkScreenRules) {
    repeat(4) {
        val root = driver.currentRoot() ?: return
        if (rules.bottomBarTab(root, WeworkSelectorIds.CONTACTS_TAB) != null) return
        driver.goBack()
        driver.sleep(500)
    }
}
