/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.ExtendedCommandTypes
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.ScopedListObservation
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.findUniqueListItem
import cn.worktool.open.feature.executor.runtime.observeScopedList
import cn.worktool.open.feature.executor.runtime.PaginatedListReader
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 指令 512 GET_GROUP_MEMBER_INFO 群成员信息查询（docs/10 B3，L0）：
 * 搜索进群 → 群详情读群名/备注/群主/公告/成员列表 → 结构化推送。
 * **已退出群=失败**（GROUP_EXITED；对照 515 同态=成功——重要分流差异）。
 * 空成员列表仍推送（memberList=[], memberCount=0）。
 */
class GetGroupMemberInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetGroupMemberInfo>() {

    override val commandType: Int get() = ExtendedCommandTypes.GET_GROUP_MEMBER_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetGroupMemberInfo): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "groupName=${intent.groupName}, exitedGroupMustFail=true",
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName, requireUniqueVisibleMatch = true),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                readAndPushStep(intent),
            ),
            // 2026-11-29 真机实证：读完停在群设置页，下一条指令的会话定位必然失败——跑完后用原生驱动回消息列表。
            afterRun = { CommonSteps.returnHomeQuietly(it, rules) },
        )

    private fun readAndPushStep(intent: CommandIntent.GetGroupMemberInfo): PlanStep = PlanStep(
        id = "read-and-push",
        description = "读群名/备注/群主/公告/成员列表并推送（空成员列表仍推送）",
    ) { driver ->
        // 2026-11-24 真机校准：页面标记=「群聊名称」行值可读（GroupSettingsRows，三层行结构）。
        val root = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群详情页") {
            if (GroupSettingsRows.hasLabel(it, rules, "群聊名称")) it else null
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "未找到群聊: ${intent.groupName}（未进入群详情页）",
        )
        if (rules.findTextContains(root, "无法在已退出的群聊中发送消息") != null) {
            return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.GROUP_EXITED, "检测到已退出的群聊：${intent.groupName}")
        }
        val nameRows = GroupSettingsRows.rowValues(root, rules, "群聊名称")
        if (nameRows.size != 1) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "群详情链路歧义或读取超限；不输出结果",
        )
        val groupName = GroupSettingsRows.resolveGroupName(root, rules, intent.groupName)
        if (groupName.isBlank() || nameRows.single().text.isNullOrBlank()) {
            return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "未找到群聊: ${intent.groupName}（未读取到真实群名）")
        }
        val remarks = rules.findAllUniqueChains(root, WeworkSelectorIds.SETTINGS_GROUP_REMARK_VALUE)
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群详情链路歧义或读取超限；不输出结果")
        if (remarks.size > 1) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "群备注不唯一；不输出结果",
        )
        val remark = remarks.singleOrNull()?.text.orEmpty()
        // Existing contract permits the exact remark as the navigation key. Neither
        // name nor remark is a stable identity; only visible navigation ambiguity is rejected; global identity is unproven.
        if (intent.groupName.isBlank() || (intent.groupName != groupName &&
                (remark.isBlank() || intent.groupName != remark))) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED, "群详情与请求名称或备注不匹配；不输出结果",
            )
        }
        val owner = rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_OWNER)?.text.orEmpty()
        val announcement = rules.find(root, WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_VALUE)?.text.orEmpty()
        val members = rules.findAll(root, WeworkSelectorIds.GROUP_MEMBER_LIST_ITEM)
            .mapNotNull { it.text?.trim() }
            .filter { it.isNotEmpty() }
            // 2026-11-24 真机：成员网格无资源 id（group_member_item 为占位）→ 结构校准兜底（GroupSettingsRows）。
            .ifEmpty { GroupSettingsRows.memberNames(root, rules) }
        structured.onStructuredResult(
            commandType,
            buildJsonObject {
                put("groupName", groupName)
                put("groupRemark", remark)
                put("explicitName", GroupSettingsRows.isExplicitName(root, rules))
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

/**
 * 指令 515 GET_GROUP_NAME_INFO 获取群名和群备注（docs/10 B3，L0；轻量查询：
 * **不读成员列表**）：搜索进群详情 → 只取群名/备注 → 推送。
 * **「搜索到已退出群聊」分支**（docs/10 §B 515 语义已定：已退群可搜索仍算成功、
 * 上游 201104 才算失败；对照 APK 还原稿 m3/a.java getGroupNameInfo：退群标记 +
 * 群名可读 → errorCode=0 照常回调群名/备注；群名不可读才落「未找到群聊」失败）：
 * 端侧显式处理 = 群详情页见「无法在已退出的群聊中发送消息」标记时**仍成功**推送
 * 群名/备注（与 512 同态失败相反，重要分流差异，见 GROUP_EXITED 注释）。
 */
class GetGroupNameInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetGroupNameInfo>() {

    override val commandType: Int get() = ExtendedCommandTypes.GET_GROUP_NAME_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetGroupNameInfo): ExecutionPlan =
        ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "groupName=${intent.groupName}, exitedGroupStillSuccess=true",
            steps = listOf(
                CommonSteps.openConversation(rules, intent.groupName, requireUniqueVisibleMatch = true),
                CommonSteps.awaitChatReady(rules, timeouts),
                CommonSteps.openGroupSettings(rules, timeouts),
                readAndPushStep(intent),
            ),
            // 2026-11-29 真机实证：读完停在群设置页，下一条指令的会话定位必然失败——跑完后用原生驱动回消息列表。
            afterRun = { CommonSteps.returnHomeQuietly(it, rules) },
        )

    private fun readAndPushStep(intent: CommandIntent.GetGroupNameInfo): PlanStep = PlanStep(
        id = "read-and-push",
        description = "轻量读取群名/群备注（不进成员列表）并推送；已退出群聊仍成功",
    ) { driver ->
        val root = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "群详情页") {
            if (GroupSettingsRows.hasLabel(it, rules, "群聊名称")) it else null
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "未找到群聊: ${intent.groupName}",
        )
        // 「搜索到已退出群聊」分支显式判定（512 同一标记文本，语义相反）
        val exited = rules.findTextContains(root, "无法在已退出的群聊中发送消息") != null
        val nameRows = GroupSettingsRows.rowValues(root, rules, "群聊名称")
        if (nameRows.size != 1) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群详情链路歧义或读取超限；不输出结果")
        val groupName = GroupSettingsRows.resolveGroupName(root, rules, intent.groupName)
        if (groupName.isBlank() || nameRows.single().text.isNullOrBlank()) {
            // 退群 + 群名不可读：对照上游 201104「未找到群聊」失败（不虚构成功）
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                if (exited) {
                    "搜索到已退出群聊: ${intent.groupName}（群名不可读，未找到群聊失败口径）"
                } else {
                    "未找到群聊: ${intent.groupName}（群名不可读）"
                },
            )
        }
        val remarks = rules.findAllUniqueChains(root, WeworkSelectorIds.SETTINGS_GROUP_REMARK_VALUE)
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "群详情链路歧义或读取超限；不输出结果")
        if (remarks.size > 1) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "群备注不唯一；不输出结果",
        )
        val remark = remarks.singleOrNull()?.text.orEmpty()
        // Existing contract permits the exact remark as the navigation key. Neither
        // name nor remark is a stable identity; only visible navigation ambiguity is rejected; global identity is unproven.
        if (intent.groupName.isBlank() || (intent.groupName != groupName &&
                (remark.isBlank() || intent.groupName != remark))) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED, "群详情与请求名称或备注不匹配；不输出结果",
            )
        }
        structured.onStructuredResult(
            commandType,
            buildJsonObject {
                put("groupName", groupName)
                put("groupRemark", remark)
                put("explicitName", GroupSettingsRows.isExplicitName(root, rules))
            },
        )
        StepOutcome.Success // 已退群仍可搜索=成功（回调搜索结果的群名/备注）
    }
}

/**
 * 指令 511 GET_MEETING_INFO 会议信息查询（docs/10 B3，L0；objectName=yyyy-MM-dd
 * 今天或未来 28 天内）：工作台 → 日历 → 定位日期格 → **分页滚动采集当日会议列表**
 * （[PaginatedListReader]，507/508 同形态：读无新增=末页收敛）→ **逐会进详情读取**
 * 预定时间/实际时间/组织人（按页面文本返回，不归一化）→ 推送 meetingInfoList；
 * **指定日期无会议不推送**（任务回执仍成功）。
 *
 * 会议详情族选择器为占位（**NOT_CALIBRATED，2026-11-04**，见 WeworkSelectorIds
 * 各常量注释）：详情页锚点（预定时间）真机读不到 = 如实 NODE_NOT_FOUND 失败并留痕，
 * **不虚构详情读取成功**（v1.6 前占位实现把三字段推空串冒充已读，已废弃）。
 * 锚点就绪但某字段缺失（如未开始会议无「实际时间」）→ 如实空串。
 */
class GetMeetingInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetMeetingInfo>() {

    override val commandType: Int get() = ExtendedCommandTypes.GET_MEETING_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetMeetingInfo): ExecutionPlan {
        val dayCell = intent.date.takeLast(2).trimStart('0') + "日"
        val reader = PaginatedListReader(
            rules = rules,
            containerSelector = WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER,
            itemSelector = WeworkSelectorIds.MEETING_LIST_ITEM,
            what = "当日会议列表",
        )
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "date=${intent.date}, cell=$dayCell",
            steps = listOf(
                openWorkbenchStep(),
                openCalendarStep(),
                clickDateCellStep(dayCell),
                awaitMeetingListStep(),
            ) + reader.pageSteps(MAX_PAGES, "collect-meetings") + listOf(
                readMeetingDetailsStep(intent, reader),
            ),
        )
    }

    private fun openWorkbenchStep(): PlanStep = PlanStep(
        id = "open-workbench",
        description = "切换到底部「工作台」Tab",
    ) { driver ->
        val tab = driver.currentRoot()?.let { rules.bottomBarTab(it, WeworkSelectorIds.WORKBENCH_TAB) }
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "「工作台」Tab 缺失")
        CommonSteps.clickOrReject(driver, tab, "「工作台」Tab")
    }

    private fun openCalendarStep(): PlanStep = PlanStep(
        id = "open-calendar",
        description = "进入「日历」页",
    ) { driver ->
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「日历」入口") { root ->
            rules.find(root, WeworkSelectorIds.CALENDAR_ENTRY)
        } ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "未找到日历入口")
        CommonSteps.clickOrReject(driver, entry, "「日历」入口")
    }

    private fun clickDateCellStep(dayCell: String): PlanStep = PlanStep(
        id = "click-date-cell",
        description = "在日历定位「$dayCell」日期格并点击",
    ) { driver ->
        val cell = driver.currentRoot()?.let { rules.findByText(it, dayCell) }
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "未找到$dayCell 日期（超出今天或未来 28 天窗口？）",
            )
        CommonSteps.clickOrReject(driver, cell, "「$dayCell」日期格")
    }

    /**
     * 等声明的会议列表区域；缺区域不能冒充无会议。存在空容器仍由首页步合法收敛。
     * 这里只等待、不采集；避免提前消费第一页导致分页步误判无新增。
     */
    private fun awaitMeetingListStep(): PlanStep = PlanStep(
        id = "await-meeting-list",
        description = "等待当日会议列表容器（缺失如实失败；空容器无会议不推送）",
    ) { driver ->
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "会议列表") { root ->
            if (rules.findAll(root, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER).isNotEmpty()) root else null
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "会议列表容器未出现，不能确认指定日期无会议",
        )
        StepOutcome.Success
    }

    /**
     * 逐会进详情读取三字段并推送（任一详情打不开 = 整体如实失败，不外发半份伪造结果）。
     *
     * 508 已冻结模式对齐（AllListExecutors.readPageStep，C1 批 A 修复）：
     * - **点击前重观察**（508:186 同型）：以列表页签名为准，签名漂移即停止选择；
     * - **分页往返重找**（508 逐页原位读的先采集后收敛等价物）：条目不在当前屏时
     *   经有界回翻/前翻重找（先 BACKWARD 找更早页——采集结束后光标常停在末页；
     *   顶页被拒后 FORWARD 找更晚页），两方向各 [MAX_PAGES] 次护栏，均未命中 =
     *   如实 NODE_NOT_FOUND，不虚构读取；
     * - **返回失败显式传播**（508:206 同型）：goBack 返回 false = ACTION_REJECTED
     *   （不追加 Back、不当成功继续）；
     * - **返回签名校验**（508:207 同型）：返回后列表签名必须与点击前一致，
     *   漂移 = VERIFY_FAILED（返回本身不是页面身份证明）。
     */
    private fun readMeetingDetailsStep(
        intent: CommandIntent.GetMeetingInfo,
        reader: PaginatedListReader,
    ): PlanStep = PlanStep(
        id = "read-meeting-details",
        description = "逐会进详情读取预定/实际时间与组织人并推送（跨页重找+返回签名校验；无会议不推送）",
    ) { driver ->
        val meetings = reader.collected.toList()
        if (meetings.isEmpty()) {
            return@PlanStep StepOutcome.Success // 指定日期无会议安排，无需回调
        }
        val rows = mutableListOf<JsonObject>()
        for (name in meetings) {
            val located = locateMeetingItemAcrossPages(driver, name)
                ?: return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.NODE_NOT_FOUND,
                    "会议条目在列表页不可见（含回翻/前翻重找）；不虚构读取",
                )
            val beforeClick = observeMeetingPage(driver)
                ?: return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.VERIFY_FAILED,
                    "会议列表观察不可读或不唯一；停止选择",
                )
            if (beforeClick.signature != located.signature || beforeClick.names.count { it == name } != 1) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,
                    "会议定位后列表已变化；不点击旧页节点")
            }
            if (!driver.click(located.node)) {
                return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.ACTION_REJECTED,
                    "点击会议被界面拒绝",
                )
            }
            val detailRoot = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "会议详情页") { root ->
                if (rules.find(root, WeworkSelectorIds.MEETING_DETAIL_SCHEDULED_TIME) != null) root else null
            } ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "会议详情页未出现（详情族选择器 NOT_CALIBRATED 占位或界面不匹配）",
            )
            rows += buildJsonObject {
                put("meetingName", name)
                put(
                    "meetingTime",
                    rules.find(detailRoot, WeworkSelectorIds.MEETING_DETAIL_SCHEDULED_TIME)?.text?.trim().orEmpty(),
                )
                put(
                    "actualMeetingTime",
                    rules.find(detailRoot, WeworkSelectorIds.MEETING_DETAIL_ACTUAL_TIME)?.text?.trim().orEmpty(),
                )
                put(
                    "orgName",
                    rules.find(detailRoot, WeworkSelectorIds.MEETING_DETAIL_ORGANIZER)?.text?.trim().orEmpty(),
                )
            }
            if (!driver.goBack()) {
                return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.ACTION_REJECTED,
                    "会议详情单次返回未被接纳；停止且不追加Back",
                )
            }
            val afterBack = observeMeetingPage(driver)
            if (afterBack?.signature != beforeClick.signature) {
                return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.VERIFY_FAILED,
                    "返回后会议列表签名漂移（点击前 ${beforeClick.names.size} 项 / 返回后 ${afterBack?.names?.size ?: -1} 项）；" +
                        "已读取内容不代表导航完整",
                )
            }
        }
        structured.onStructuredResult(
            commandType,
            buildJsonObject {
                put("date", intent.date)
                put("meetingInfoList", JsonArray(rows))
            },
        )
        StepOutcome.Success
    }

    /** 当前页完整观察（唯一容器 + 全部条目签名；508 observeScopedList 同一工具）。 */
    private fun observeMeetingPage(driver: UiDriver): ScopedListObservation? = driver.currentRoot()?.let { root ->
        observeScopedList(root, rules, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER, WeworkSelectorIds.MEETING_LIST_ITEM)
    }

    /**
     * 分页往返重找（C1 批 A 缺口 2 修复）：当前屏原位找唯一条目；未命中先 BACKWARD
     * 找更早页（先采集后收敛模式下处理从首条目开始，而采集光标停在末页），顶页被拒
     * 后 FORWARD 找更晚页。两方向各 [MAX_PAGES] 次滚动护栏；均未命中返回 null
     * （调用方如实失败，不猜条目位置、不虚构读取）。
     */
    private data class LocatedMeeting(val node: UiNode, val signature: String)

    private fun locateMeetingItemAcrossPages(driver: UiDriver, name: String): LocatedMeeting? {
        var unsafe = false
        fun findInCurrentPage(): LocatedMeeting? {
            val root = driver.currentRoot() ?: run { unsafe = true; return null }
            val page = observeScopedList(root, rules, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER,
                WeworkSelectorIds.MEETING_LIST_ITEM) ?: run { unsafe = true; return null }
            // Absence permits bounded navigation; ambiguity never does. Display
            // names are not identities, so another page cannot resolve duplicates.
            val count = page.names.count { it == name }
            if (count > 1) { unsafe = true; return null }
            if (count == 0) return null
            val node = findUniqueListItem(root, rules, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER,
                WeworkSelectorIds.MEETING_LIST_ITEM, name) ?: run { unsafe = true; return null }
            return LocatedMeeting(node, page.signature)
        }
        fun scrollUntilFound(direction: ScrollDirection): LocatedMeeting? {
            repeat(MAX_PAGES) {
                if (unsafe) return null
                val container = driver.currentRoot()?.let { root ->
                    rules.findAll(root, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER).singleOrNull()
                } ?: run { unsafe = true; return null }
                if (!driver.scroll(container, direction)) return null
                findInCurrentPage()?.let { return it }
                if (unsafe) return null
            }
            return null
        }
        findInCurrentPage()?.let { return it }
        if (unsafe) return null
        scrollUntilFound(ScrollDirection.BACKWARD)?.let { return it }
        if (unsafe) return null
        return scrollUntilFound(ScrollDirection.FORWARD)
    }

    private companion object {
        /** 翻页护栏（单日会议量小；507/508 全量=50，此处 10 足够）。 */
        const val MAX_PAGES = 10
    }
}
