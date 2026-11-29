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
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.findUniqueListItem
import cn.worktool.open.feature.executor.runtime.observeScopedList
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.feature.executor.runtime.PaginatedListReader
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 指令 507 GET_ALL_FRIEND_INFO 获取全部好友信息（docs/10 B2，L0）：
 * 通讯录 →「我的客户」→ 分页保留观察到的重复显示名 → nameList 推送（非稳定身份或完整名单证明）
 * （采集范围=外部客户，不含内部同事；与 508 群聊列表对称）。
 */
class GetAllFriendInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetAllFriendInfo>() {

    override val commandType: Int get() = MessageTypes.GET_ALL_FRIEND_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetAllFriendInfo): ExecutionPlan {
        val reader = PaginatedListReader(
            rules = rules,
            containerSelector = WeworkSelectorIds.MY_CUSTOMERS_LIST_CONTAINER,
            itemSelector = WeworkSelectorIds.MY_CUSTOMERS_LIST_ITEM,
            what = "我的客户列表",
            preserveRepeatedNames = true, // Same names and overlapping pages are observations, not identities.
            scopedItems = ::customerItems,
        )
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            queryStopDiagnostics = reader::stopDiagnostics,
            paramsSummary = "maxPages=${DEFAULT_MAX_PAGES}",
            steps = listOf(
                CommonSteps.openContactsTab(rules),
                openMyCustomersStep(),
            ) + reader.pageSteps(DEFAULT_MAX_PAGES, "collect-page") + listOf(
                emitStep(reader),
            ),
        )
    }

    private fun openMyCustomersStep(): PlanStep = PlanStep(
        id = "open-my-customers",
        description = "Require a unique actionable customer entry; uncalibrated inline sections are unsupported",
    ) { driver ->
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "Customer entry") { root ->
            rules.findAll(root, WeworkSelectorIds.MY_CUSTOMERS_ENTRY).singleOrNull()
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND,
            "507 customer entry missing or ambiguous; inline customer section is uncalibrated")
        // 2026-11-29 真机树：5.0.13 通讯录页的「我的客户」是富行 ViewGroup lqg（clickable=true），
        // 文字节点 mid1Txt 本身不可点——点击目标取最近可点祖先（与 openConversation 的会话行同口径）。
        var target: UiNode = entry
        var hops = 0
        while (!target.isClickable && hops < 6) {
            target = target.parent ?: break
            hops += 1
        }
        if (!target.isClickable) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,
            "507 non-clickable customer section is unsupported without calibrated region boundaries")
        // Rejection and exceptions must not silently continue reading the previous page.
        CommonSteps.clickOrReject(driver, target, "Customer entry")
    }

    /** Reject the known enterprise region on every page. This is not positive customer identity proof. */
    private fun customerItems(region: UiNode): List<UiNode>? {
        val pending = mutableListOf(region to 0)
        var remaining = 4096
        while (pending.isNotEmpty()) {
            val (node, depth) = pending.removeAt(pending.lastIndex)
            if (--remaining < 0 || depth > 96 || node.childCount < 0 ||
                node.childCount > remaining - pending.size) return null
            // Same observed header shape used by ContactsMemberScope for enterprise members.
            if (node.className == "android.widget.TextView" && node.viewIdResourceName.isNullOrEmpty() &&
                node.text == "企业通讯录" && !node.isClickable) return null
            for (index in 0 until node.childCount) {
                pending += (node.childAt(index) ?: return null) to (depth + 1)
            }
        }
        return rules.findAll(region, WeworkSelectorIds.MY_CUSTOMERS_LIST_ITEM)
    }

    private fun emitStep(reader: PaginatedListReader): PlanStep = PlanStep(
        id = "emit-result",
        description = "输出全量客户名 nameList 至结构化结果端口",
    ) { _ ->
        structured.onStructuredResult(
            commandType,
            buildJsonObject {
                put("nameList", kotlinx.serialization.json.JsonArray(reader.collected.toList().map { JsonPrimitive(it) }))
            },
        )
        StepOutcome.Success
    }

    private companion object {
        const val DEFAULT_MAX_PAGES = 50
    }
}

/**
 * 指令 508 GET_ALL_GROUP_INFO 获取全部群信息（docs/10 B2，L0）：
 * 两段式——①「群聊」列表有界分页观察；②逐项进入详情读取
 * （群名/群主/公告/已见成员）→ 原 APK type501 字段。queryResultVersion/resultItemIndex 为 zcode 扩展，非稳定身份或完整性证明。
 *
 * 段②的群集合运行期才可得 → 单步内循环逐群读取（只读零副作用；暂停门粒度=
 * 步边界，副作用面为零符合 FR-52 语义）。逐群进房失败 → 该群记 failList 推送
 * （容错不中断其余群）。
 */
class GetAllGroupInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetAllGroupInfo>() {

    override val commandType: Int get() = MessageTypes.GET_ALL_GROUP_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetAllGroupInfo): ExecutionPlan {
        if (intent.queryResultVersion != 1) return ExecutionPlan(
            commandType, riskLevel(intent), intent.targetDescription, "queryResultVersion=unsupported",
            listOf(PlanStep("require-result-version", "Require explicit zcode query result version") {
                StepOutcome.Failure(ExecutorErrorCodes.COMMAND_UNSUPPORTED, "508 requires queryResultVersion=1; legacy output disabled")
            }),
        )
        val state = PageState()
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "maxPages=${DEFAULT_MAX_PAGES}",
            steps = listOf(
                CommonSteps.openContactsTab(rules),
                openGroupListStep(),
            ) + (1..DEFAULT_MAX_PAGES).map { page -> readPageStep(state, page) } + listOf(
                PlanStep("verify-group-pages", "Verify bounded observation stopped; completeness remains unverified") {
                    when {
                        state.nextIndex>=MAX_OBSERVED_ITEMS -> observationBudgetFailure()
                        !state.stopped -> StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群列表达到50页预算；未证明停止或完整")
                        state.nextIndex == 0 -> StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "群列表没有可读观察项；不证明真实末页")
                        state.failed > 0 -> StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "部分群观察无法确认身份或详情；名单范围未验证")
                        else -> StepOutcome.Success
                    }
                },
            ),
        )
    }

    private fun openGroupListStep(): PlanStep = PlanStep(
        id = "open-group-list",
        description = "进入通讯录「群聊」列表页",
    ) { driver ->
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「群聊」入口") { root ->
            rules.find(root, WeworkSelectorIds.GROUP_CHAT_ENTRY)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "「群聊」入口未出现（通讯录页未就绪？）",
        )
        CommonSteps.clickOrReject(driver, entry, "「群聊」入口")
    }

    private class PageState {
        var nextIndex=0;var failed=0;var stopped=false
        val seenNames=mutableSetOf<String>()
        val pages=mutableSetOf<String>()
    }
    private fun observe(driver:UiDriver)=driver.currentRoot()?.let {
        observeScopedList(it,rules,WeworkSelectorIds.GROUP_LIST_CONTAINER,WeworkSelectorIds.GROUP_LIST_ITEM)
    }
    /** Read each page in place before scrolling. A return must match its observed full list signature. */
    private fun readPageStep(state:PageState,page:Int)=PlanStep("read-group-page-$page","Read current group page in place and verify each single return") { driver ->
        if(state.stopped)return@PlanStep StepOutcome.Success
        val original=observe(driver) ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"群列表观察不可读或不唯一")
        if(original.names.isEmpty()) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"空列表区域可能仍在加载；无法证明停止或名单为空")
        if(!state.pages.add(original.signature)) {
            for(name in original.names) {
                if(state.nextIndex>=MAX_OBSERVED_ITEMS)return@PlanStep observationBudgetFailure()
                pushGroupResult(state.nextIndex++,name,false,"页面未证明前进；观察项不作为稳定群身份");state.failed++
            }
            return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"滚动后页面签名重复；停止且不认定真实末页")
        }
        val counts=original.names.groupingBy { it }.eachCount()
        for(group in original.names) {
            if(state.nextIndex>=MAX_OBSERVED_ITEMS)return@PlanStep observationBudgetFailure()
            val index=state.nextIndex++
            if(counts[group] != 1 || group in state.seenNames) {
                state.failed++;pushGroupResult(index,group,false,"同名或重复观察无法证明群身份；不按名称选择目标")
                continue
            }
            if(observe(driver)?.signature != original.signature) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"群列表在读取前发生变化；停止选择")
            val node=driver.currentRoot()?.let { findUniqueListItem(it,rules,WeworkSelectorIds.GROUP_LIST_CONTAINER,WeworkSelectorIds.GROUP_LIST_ITEM,group) }
            if(node==null || !driver.click(node)) {
                state.failed++;pushGroupResult(index,group,false,"群入口不唯一或点击未被接纳")
                if(observe(driver)?.signature != original.signature)return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"拒绝点击后群列表已变化")
                continue
            }
            val detail=driver.awaitNode(timeouts.awaitNodeMs,timeouts.pollMs,"群详情页") {
                val titles=rules.findAll(it,WeworkSelectorIds.SETTINGS_GROUP_NAME_TITLE)
                if(titles.size==1 && titles.single().text==group)it else null
            }
            if(detail==null) {
                state.failed++;pushGroupResult(index,group,false,"群详情未与当前观察项匹配")
            } else structured.onStructuredResult(MessageTypes.GET_GROUP_INFO,buildJsonObject {
                put("queryResultVersion",1);put("resultItemIndex",index);put("groupName",group)
                put("groupOwner",rules.find(detail,WeworkSelectorIds.SETTINGS_GROUP_OWNER)?.text.orEmpty())
                put("groupAnnouncement",rules.find(detail,WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_VALUE)?.text.orEmpty())
                put("nameList",kotlinx.serialization.json.JsonArray(rules.findAll(detail,WeworkSelectorIds.GROUP_MEMBER_LIST_ITEM)
                    .mapNotNull { it.text?.trim()?.takeIf(String::isNotEmpty) }.map { JsonPrimitive(it) }))
            })
            if(!driver.goBack())return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED,"单次返回未被接纳；停止且不追加Back")
            if(observe(driver)?.signature != original.signature)return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"返回后列表签名漂移；已读取内容不代表导航完整")
        }
        // The last detail has already received its single Back and return verification.
        // No next-page action is authorized after exhausting the observation budget.
        if(state.nextIndex>=MAX_OBSERVED_ITEMS)return@PlanStep observationBudgetFailure()
        state.seenNames.addAll(original.names)
        val current=observe(driver) ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"翻页前列表不可读")
        if(current.signature != original.signature)return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"翻页前列表已变化")
        if(!driver.scroll(current.container,ScrollDirection.FORWARD)) {
            if(observe(driver)?.signature != original.signature)return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,"滚动未接纳且列表已变化；不能作为正常停止")
            state.stopped=true
        } else driver.sleep(200L)
        StepOutcome.Success
    }

    private fun observationBudgetFailure()=StepOutcome.Failure(
        ExecutorErrorCodes.VERIFY_FAILED,"群观察达到10000项预算；停止读取且名单范围与完整性未验证",
    )

    private fun pushGroupResult(index: Int, group: String, succeeded: Boolean, reason: String) {
        structured.onStructuredResult(
            MessageTypes.GET_GROUP_INFO,
            buildJsonObject {
                put("queryResultVersion", 1)
                put("resultItemIndex", index)
                put("groupName", group)
                put("succeeded", succeeded)
                put("reason", reason)
            },
        )
    }

    private companion object {
        const val DEFAULT_MAX_PAGES = 50
        const val MAX_OBSERVED_ITEMS = 10000
    }
}
