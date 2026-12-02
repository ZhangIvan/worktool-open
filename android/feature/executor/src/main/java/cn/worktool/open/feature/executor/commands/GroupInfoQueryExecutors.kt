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
 * 今天或未来 28 天内）：工作台 → 「日程」入口 → 日历页 → 月网格定位日期格并点击 →
 * 以选中日期头部「M月D日」核对落点 → **分页滚动采集当日列表**（[PaginatedListReader]，
 * 507/508 同形态：读无新增=末页收敛）→ **逐会进详情读取**预定时间/实际时间/组织人
 * （按页面文本返回，不归一化）→ 推送 meetingInfoList；**指定日期无会议不推送**（任务回执仍成功）。
 *
 * 2026-12-02 真机校准（Redmi K30 / 企微 5.0.13(84802)，证据
 * local-private/evidence/2026-12-02/511-calendar/）：工作台入口标签「日程」（经最近可点祖先）；
 * 日期格=GridView l_8 内 RelativeLayout，content-desc=日号、每月 1 号为「M月」，网格可滚动。
 * **空态**：列表区两页各只有一行「预定会议...」提示行，点它会打开 CalendarCreateActivity
 * （新建表单，可写）——按文本识别为无会议、绝不点击。点击日期格后若选中日期头部不是
 * 「M月D日」（真机曾落到 AiAssistantSceneMessageListActivity），日历页已不在则 BACK 一次并如实失败。
 * 会议行与详情页（2026-12-02 晚真机，自建测试日程校准）：真实行 = LinearLayout ＞ 时间列 + **n5g 标题**；容器链到
 * ViewPager 第 0 页 RecyclerView（滚 ViewPager 会翻到次日）；详情页 CalendarEventDetailActivity 的预定时间 nqf、
 * 组织人 =「组织人」标签 → 兄弟 → 名字；日程详情无「实际时间」= 如实空串。详情锚点读不到 = 先退出详情页、
 * 再如实 NODE_NOT_FOUND，**不虚构详情读取成功**。
 */
class GetMeetingInfoExecutor(
    private val structured: StructuredResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.GetMeetingInfo>() {

    override val commandType: Int get() = ExtendedCommandTypes.GET_MEETING_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetMeetingInfo): ExecutionPlan {
        val reader = PaginatedListReader(
            rules = rules,
            containerSelector = WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER,
            itemSelector = WeworkSelectorIds.MEETING_LIST_ITEM,
            what = "当日日程列表",
        )
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "date=${intent.date}",
            steps = listOf(
                openWorkbenchStep(),
                openCalendarStep(),
                clickDateCellStep(intent.date),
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
        description = "在工作台列表找到「日程」入口（折叠区则有界滚动 ≤$MAX_ENTRY_SCROLLS 次），经最近可点祖先点击并确认日历页标题",
    ) { driver ->
        val entry = awaitCalendarEntry(driver)
            ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "未找到日程入口（工作台「日程」，含 $MAX_ENTRY_SCROLLS 次有界滚动）")
        val clicked = CommonSteps.clickViaAncestor(driver, entry, "「日程」入口")
        if (clicked !is StepOutcome.Success) return@PlanStep clicked
        driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "日历页标题") { root ->
            if (onCalendarPage(root)) root else null
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "点击日程入口后日历页未出现（标题「yyyy年M月」缺失）",
        )
        StepOutcome.Success
    }

    /**
     * 工作台是懒加载 RecyclerView（2026-12-02 真机：顶部横幅把「日程」挤到折叠区时，条目不在无障碍树里）：
     * 先在当前屏找入口，找不到就把唯一可滚动的工作台列表向前滚一屏再找，最多 [MAX_ENTRY_SCROLLS] 次；
     * 列表不唯一/滚动被拒/用尽则返回 null（调用方如实失败）。
     */
    private fun awaitCalendarEntry(driver: UiDriver): UiNode? {
        repeat(MAX_ENTRY_SCROLLS + 1) { attempt ->
            driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「日程」入口") { root ->
                rules.find(root, WeworkSelectorIds.CALENDAR_ENTRY)
            }?.let { return it }
            if (attempt == MAX_ENTRY_SCROLLS) return null
            val list = driver.currentRoot()?.let { root ->
                rules.findAll(root, WeworkSelectorIds.WORKBENCH_LIST).filter { it.isScrollable }.singleOrNull()
            } ?: return null
            if (!driver.scroll(list, ScrollDirection.FORWARD)) return null
        }
        return null
    }

    private fun clickDateCellStep(date: String): PlanStep = PlanStep(
        id = "click-date-cell",
        description = "在月网格定位 $date 日期格并点击；以选中日期头部「M月D日」核对落点",
    ) { driver ->
        val (year, month, day) = yearMonthDayOf(date) ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND, "日期不是 yyyy-MM-dd：$date",
        )
        val label = "${month}月${day}日"
        val cell = locateDayCell(driver, year, month, day) ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "日历网格里找不到 $label 日期格（翻月上限 $MAX_MONTH_SCROLLS 次内未显示目标月，或同月内不唯一）",
        )
        val clicked = CommonSteps.clickOrReject(driver, cell, "「$label」日期格")
        if (clicked !is StepOutcome.Success) return@PlanStep clicked
        // 2026-12-02 真机：日期格点击后头部/当日列表刷新会撞上查询守卫的双读观测（WINDOW_CONTEXT_CHANGED 黏性毒化整发）；
        // 守卫侧已对 511 放宽导航落定（QueryWindowGuard.CALENDAR_NAVIGATION_SETTLE_MS），这里再留一小段缓冲。
        driver.sleep(POST_TAP_SETTLE_MS)
        // 2026-12-02 真机：查询窗口守卫下每次属性读取都是一次重新观测，整树 find 一遍要数秒；点格子后首次观测
        // 常仍是旧头部，默认 5s 上限等不到第二次观测——落点校验单独给更宽的有界上限（Fake 时钟下测试不受影响）。
        val landed = driver.awaitNode(maxOf(timeouts.awaitNodeMs, LANDING_AWAIT_MS), timeouts.pollMs, "选中日期头部 $label") { root ->
            if (onCalendarPage(root) && dayHeaderText(root)?.contains(label) == true) root else null
        }
        if (landed == null) {
            // 真机实证：点日期格可能被别的页面截走（AI 助手页）；不在日历页就退一步，不留陌生页面
            if (driver.currentRoot()?.let { onCalendarPage(it) } != true) driver.goBack()
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED,
                "点击「$label」日期格后未停留在日历页或选中日期头部不符；不读列表",
            )
        }
        StepOutcome.Success
    }

    /**
     * 月网格定位（2026-12-02/03 真机形态）：格子 content-desc=日号，每月 1 号格是「M月」；网格是**无限月滚动**——
     * 纵向滑过折叠行即滚到下/上一个月（标题 o64「yyyy年M月」随之变化；点标题/横滑都不切月）。
     * 规则：① 标题解析出当前显示月；② 目标月 ≠ 显示月 → 目标月在后 FORWARD、在前 BACKWARD，每滚一次重读标题
     * （上限 [MAX_MONTH_SCROLLS]）；③ 同月内：目标月自己的格在「M月」格（若可见）之后、次月「M+1月」格（若可见）之前；
     * 「M月」格不可见时网格里就没有前月格（它们与 1 号同一行，整行同进退），按日号取唯一即可；④ 同月仍找不到 →
     * 小日期（≤15）往前翻、大日期往后翻一屏再找一次；仍不唯一/不存在返回 null（不点任何格子）。
     */
    private fun locateDayCell(driver: UiDriver, year: Int, month: Int, day: Int): UiNode? {
        val want = if (day == 1) "${month}月" else day.toString()
        val nextMark = "${month % 12 + 1}月"
        var sameMonthRetries = 0
        var monthScrolls = 0
        while (true) {
            val root = driver.currentRoot() ?: return null
            val grid = rules.find(root, WeworkSelectorIds.CALENDAR_MONTH_GRID) ?: return null
            val shown = displayedMonth(root) ?: return null
            val cells = (0 until grid.childCount).mapNotNull { grid.childAt(it) }.filter { it.isClickable }
            val delta = (year - shown.first) * 12 + (month - shown.second)
            if (delta !in -1..1) {
                val forward = delta > 0
                if (monthScrolls++ >= MAX_MONTH_SCROLLS ||
                    !driver.scroll(grid, if (forward) ScrollDirection.FORWARD else ScrollDirection.BACKWARD)) return null
                continue
            }
            val start = cells.indexOfFirst { it.contentDescription == "${month}月" } // 目标月 1 号格（可见才算）
            val shownMark = cells.indexOfFirst { it.contentDescription == "${shown.second}月" } // 显示月 1 号格
            val end = cells.indexOfFirst { it.contentDescription == nextMark }
            var candidates = cells.withIndex().filter { it.value.contentDescription == want }
            when (delta) {
                0 -> {
                    if (start >= 0) candidates = candidates.filter { it.index >= start }
                    if (end >= 0) candidates = candidates.filter { it.index < end }
                }
                // 目标月是显示月的下一个月：目标日若已作为尾巴显示在「M月」标记之后（2026-12-03 真机：2 月初的格子
                // 挂在 1 月网格末尾），直接取；标记不可见则翻到下个月再找
                1 -> if (start >= 0) candidates = candidates.filter { it.index >= start } else candidates = emptyList()
                // 目标月是显示月的上一个月：目标日作为前月尾巴显示在显示月「M'月」标记之前（1 月网格顶部的 12 月 27–31），
                // 直接取；标记不可见则不能确认格子的月份 → 翻回上个月
                -1 -> if (shownMark >= 0) candidates = candidates.filter { it.index < shownMark } else candidates = emptyList()
            }
            if (delta == 0 || start >= 0 || shownMark >= 0) candidates.singleOrNull()?.let { return it.value }
            if (delta != 0) {
                if (monthScrolls++ >= MAX_MONTH_SCROLLS ||
                    !driver.scroll(grid, if (delta > 0) ScrollDirection.FORWARD else ScrollDirection.BACKWARD)) return null
                continue
            }
            // 同月但目标格不在可见区：小日期多半在上方折叠行，大日期在下方；只补翻一屏。翻页是整月翻的——
            // 大日期翻 FORWARD 会落到下个月网格，其顶部恰好显示本月底那几天（走 delta=-1 分支取用）。
            if (sameMonthRetries++ > 0) return null
            if (!driver.scroll(grid, if (day <= 15) ScrollDirection.BACKWARD else ScrollDirection.FORWARD)) return null
        }
    }

    /** 标题「2027年1月」→ (2027, 1)；不是日历页返回 null。 */
    private fun displayedMonth(root: UiNode): Pair<Int, Int>? {
        val m = YEAR_MONTH.matchEntire(rules.find(root, WeworkSelectorIds.CALENDAR_PAGE_TITLE)?.text ?: return null) ?: return null
        return m.groupValues[1].toInt() to m.groupValues[2].toInt()
    }

    private fun onCalendarPage(root: UiNode): Boolean =
        rules.find(root, WeworkSelectorIds.CALENDAR_PAGE_TITLE)?.text?.let { YEAR_MONTH.matches(it) } == true

    /** 重新读一次第 0 页的日程标题（空态确认用；容器不可得返回空表）。 */
    private fun rereadMeetingTitles(driver: UiDriver): List<String> {
        val page = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER) } ?: return emptyList()
        return rules.findAll(page, WeworkSelectorIds.MEETING_LIST_ITEM).mapNotNull { it.text?.trim() }
            .filter { it.isNotEmpty() && !EMPTY_DAY_HINT.matches(it) }
    }

    /** 选中日期头部文本（drx 内第一个形如「M月D日」的文本；缺失返回 null）。 */
    private fun dayHeaderText(root: UiNode): String? {
        val header = rules.find(root, WeworkSelectorIds.CALENDAR_DAY_HEADER) ?: return null
        return firstTextMatching(header) { DAY_HEADER.containsMatchIn(it) } // 真机「12月4日 周五 (今天)」：部分匹配
    }

    private fun firstTextMatching(node: UiNode, pred: (String) -> Boolean): String? {
        node.text?.trim()?.takeIf(pred)?.let { return it }
        for (index in 0 until node.childCount) {
            node.childAt(index)?.let { child -> firstTextMatching(child, pred)?.let { return it } }
        }
        return null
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
        // 2026-12-02 真机：空态列表只有「预定会议...」提示行——它是新建入口（点开是
        // CalendarCreateActivity 可写表单）。识别为无会议：不推送、绝不点击；出现任何非提示行才走详情路径。
        var meetings = reader.collected.filterNot { EMPTY_DAY_HINT.matches(it) }.toList()
        if (meetings.isEmpty()) {
            // 「无会议」必须被确认（2026-12-02 晚真机：有会议日也被读空过）：① 日历刚打开时列表可能还在加载，
            // 间隔 [EMPTY_CONFIRM_DELAY_MS] 再读一次，两次都空才算；② 第 0 页要有空态提示行；③ 其它 ViewPager 页
            // 若出现真实行 = 页序与预期不符（当日行不在第 0 页）→ 如实失败，不推送、不冒充空日。
            driver.sleep(EMPTY_CONFIRM_DELAY_MS)
            meetings = rereadMeetingTitles(driver)
            if (meetings.isEmpty()) {
                val root = driver.currentRoot()
                val page = root?.let { rules.find(it, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER) }
                val hints = page?.let { rules.findAll(it, WeworkSelectorIds.MEETING_LIST_EMPTY_HINT) }?.size ?: 0
                val pager = root?.let { rules.find(it, WeworkSelectorIds.CALENDAR_PAGER) }
                val otherPages = pager?.childCount ?: 0
                val rowsElsewhere = if (pager != null) {
                    (1 until pager.childCount).mapNotNull { pager.childAt(it) }
                        .sumOf { other -> rules.findAll(other, WeworkSelectorIds.MEETING_LIST_ITEM).size }
                } else 0
                if (rowsElsewhere > 0) {
                    // 只记计数与可见性标志，不记页面文本
                    val pageShape = if (pager != null) (0 until pager.childCount).mapNotNull { pager.childAt(it) }.mapIndexed { i, other ->
                        "#$i rows=${other.childCount} items=${rules.findAll(other, WeworkSelectorIds.MEETING_LIST_ITEM).size} visible=${other.isVisibleToUser}"
                    }.joinToString(" ") else ""
                    return@PlanStep StepOutcome.Failure(
                        ExecutorErrorCodes.VERIFY_FAILED,
                        "当日列表第 0 页为空但 ViewPager 其它页出现 $rowsElsewhere 条日程行（页序与预期不符/页数=$otherPages；$pageShape），不能判为无会议；不推送",
                    )
                }
                if (hints == 0) {
                    return@PlanStep StepOutcome.Failure(
                        ExecutorErrorCodes.VERIFY_FAILED,
                        "当日列表既无日程行也无空态提示行（第 0 页行数=${page?.childCount ?: -1}），不能判为无会议；不推送",
                    )
                }
                return@PlanStep StepOutcome.Success // 指定日期无会议安排（空态提示行在场，重读仍空），无需回调
            }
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
            }
            if (detailRoot == null) {
                // 点击已发生而锚点读不到（详情族选择器 NOT_CALIBRATED 占位或界面不匹配）：
                // 先退出可能进入的详情页，再如实失败——不把设备留在陌生页面。
                driver.goBack()
                return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.NODE_NOT_FOUND,
                    "会议详情页未出现（预定时间行 nqf 未渲染或界面不匹配）；已退回一步",
                )
            }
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

        /** 工作台列表找「日程」入口的有界滚动次数（真机横幅把入口挤下一屏；≤3 与 219 群管理行同口径）。 */
        const val MAX_ENTRY_SCROLLS = 3

        /** 点击日期格后落点校验的最长等待（守卫下整树观测慢，2026-12-02 真机 5s 不够；仍有界）。 */
        const val LANDING_AWAIT_MS = 20_000L

        /** 点击日期格后的额外缓冲（守卫导航落定之外；见 clickDateCellStep 注释）。 */
        const val POST_TAP_SETTLE_MS = 2_000L

        /** 空态确认前的间隔重读（日历刚打开时列表可能仍在加载；真机 2026-12-02 晚实证有会议日被读空）。 */
        const val EMPTY_CONFIRM_DELAY_MS = 1_500L

        /** 空态提示行（2026-12-02 真机原文「预定会议...」，ASCII 三个点）。 */
        val EMPTY_DAY_HINT = Regex("^预定会议(?:\\.{3}|…)?$")

        /** 日历页标题「2026年12月」。 */
        val YEAR_MONTH = Regex("^\\s*(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*$")

        /** 选中日期头部里的日期「12月2日」。 */
        val DAY_HEADER = Regex("\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日")

        /** 翻月上限：目标月与显示月最多相差约两个月（限今天或未来 28 天内），每次滚动一个月页。 */
        const val MAX_MONTH_SCROLLS = 4

        /** yyyy-MM-dd → (年, 月, 日)；格式不符返回 null。 */
        fun yearMonthDayOf(date: String): Triple<Int, Int, Int>? {
            val parts = date.split('-')
            if (parts.size != 3) return null
            val year = parts[0].toIntOrNull() ?: return null
            val month = parts[1].toIntOrNull() ?: return null
            val day = parts[2].toIntOrNull() ?: return null
            if (year !in 2000..2100 || month !in 1..12 || day !in 1..31) return null
            return Triple(year, month, day)
        }
    }
}
