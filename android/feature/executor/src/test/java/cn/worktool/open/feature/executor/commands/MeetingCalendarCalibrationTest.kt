/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.fixture.CalendarMeetingFixture
import cn.worktool.open.feature.executor.fixture.CalendarPageFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MeetingDetailFixture
import cn.worktool.open.feature.executor.fixture.WorkbenchFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionReport
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 511 日历页 2026-12-02 真机校准回归（Redmi K30 / 企微 5.0.13(84802)，证据
 * local-private/evidence/2026-12-02/511-calendar/）：工作台入口标签「日程」本身不可点、经可点祖先
 * 进入并确认标题；日期格按「M月」起点序数定位（前月尾巴/次月开头同号格不误选、折叠区先滚网格、
 * 月份未显示不点任何格）；点击后以选中日期头部「M月D日」核对落点（被其他页面截走则 BACK 一次）；
 * 空态提示行「预定会议...」= 无会议、绝不点击；详情锚点读不到先退回再如实失败。
 */
class MeetingCalendarCalibrationTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)

    /** 首页 → 工作台（「日程」入口）→ [calendarPage]；[onCell]（尾随 lambda）注册日期格点击后的页面；[onWorkbench] 可自定义工作台侧。 */
    private fun world(
        calendarPage: CalendarPageFixture,
        workbench: WorkbenchFixture = WorkbenchFixture(withCalendar = true),
        onWorkbench: (FakeUiDriver.(WorkbenchFixture, FakeScreen) -> Unit)? = null,
        onCell: FakeUiDriver.(CalendarPageFixture) -> Unit = {},
    ): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("synthetic-home"))
        home.screen.root.children.last().add(workbench.workbenchTab)
        return FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, workbench.workbenchTab) { push(workbench.screen) }
            if (onWorkbench != null) {
                onWorkbench(this, workbench, calendarPage.screen)
            } else {
                onClick(workbench.screen, workbench.calendarEntryGroup!!) { push(calendarPage.screen) }
            }
            onCell(calendarPage)
        }
    }

    private fun run(driver: UiDriver, date: String): Pair<ExecutionReport, RecordingStructuredSink> {
        val sink = RecordingStructuredSink()
        val report = CommandRunner(driver, FakePauseGate()).execute(
            CommandIntent.GetMeetingInfo(date),
            ExecutorRegistry.of(GetMeetingInfoExecutor(sink, timeouts = timeouts)),
        )
        return report to sink
    }

    /** 同号格第 n 个（0 起）：前月尾巴在前、目标月在后。 */
    private fun CalendarPageFixture.nthCell(desc: String, n: Int): FakeExecutorNode =
        (visibleCells + hiddenCells).filter { it.contentDescription == desc }[n]

    /** 会议日世界：点 12月2日 格进入带真实行的当日列表；点标题进详情（真机 2026-12-02 晚形态）。 */
    private fun meetingWorld(
        meetingPage: CalendarMeetingFixture,
        detailFor: (String) -> MeetingDetailFixture? = {
            MeetingDetailFixture("12月2日 周三 (今天) 下午 8:00 - 9:00", "", "哒哒哒", withActual = false)
        },
    ): FakeUiDriver = world(CalendarPageFixture(month = 12, day = 2, screenName = "calendar")) { page ->
        onClick(page.screen, page.cell("2")!!) { push(meetingPage.screen) }
        meetingPage.meetingNodes.values.forEach { node ->
            val detail = detailFor(node.textValue!!)
            onClick(meetingPage.screen, node) { detail?.let { push(it.screen) } }
        }
    }

    @Test
    fun `511会议日-首次读到加载期空态-间隔重读后出现日程行-进详情推送`() {
        // 2026-12-02 晚真机推断：日历刚打开时列表先显示空态提示，数据到达后才换成真实行
        val page = CalendarMeetingFixture(emptyList(), month = 12, day = 2, emptyHint = true)
        val detail = MeetingDetailFixture("12月2日 周三 (今天) 下午 8:00 - 9:00", "", "哒哒哒", withActual = false)
        val fake = world(CalendarPageFixture(month = 12, day = 2, screenName = "calendar")) { p ->
            onClick(p.screen, p.cell("2")!!) { push(page.screen) }
        }
        val row = fakeNode(text = "WT-511-自测", resId = "com.tencent.wework:id/n5g", cls = TEXT_VIEW, clickable = true)
        fake.onClick(page.screen, row) { push(detail.screen) }
        var appeared = false
        val driver = object : UiDriver by fake {
            override fun sleep(ms: Long) {
                fake.sleep(ms)
                if (!appeared && ms == 1_500L && fake.current === page.screen) { appeared = true; page.listContainer.children.add(0, row); row.parent = page.listContainer }
            }
        }
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertTrue(appeared)
        assertEquals("WT-511-自测", sink.results.single().second["meetingInfoList"]!!.jsonArray.single().jsonObject["meetingName"]!!.jsonPrimitive.content)
    }

    @Test
    fun `511会议日-日程行出现在 ViewPager 非第 0 页-页序不符如实失败不冒充空日`() {
        val page = CalendarMeetingFixture(emptyList(), month = 12, day = 2, emptyHint = true, nextPageRows = listOf("WT-511-自测"))
        val driver = world(CalendarPageFixture(month = 12, day = 2, screenName = "calendar")) { p ->
            onClick(p.screen, p.cell("2")!!) { push(page.screen) }
        }
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue(report.errorReason.orEmpty().contains("页序与预期不符"))
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511会议日-列表区没有任何行-不能判为无会议-VERIFY_FAILED不推送`() {
        // 2026-12-02 晚真机：有会议日被读空后回执成功却不推送——"空"必须有空态提示行在场才算确认
        val page = CalendarMeetingFixture(emptyList(), month = 12, day = 2) // 第 0 页 RecyclerView 存在但零行
        val driver = world(CalendarPageFixture(month = 12, day = 2, screenName = "calendar")) { p ->
            onClick(p.screen, p.cell("2")!!) { push(page.screen) }
        }
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue(report.errorReason.orEmpty().contains("不能判为无会议"))
        assertTrue(report.errorReason.orEmpty().contains("行数=0"))
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511会议日-真实行采集-进详情读三字段-推送meetingInfoList-提示行不被点击`() {
        val page = CalendarMeetingFixture(listOf("WT-511-自测"), month = 12, day = 2)
        page.listContainer.add(CalendarMeetingFixture.emptyStateRow()) // 真机：真实行下面仍是「预定会议...」提示行
        val driver = meetingWorld(page)
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        val pushed = sink.results.single().second
        assertEquals("2026-12-02", pushed["date"]!!.jsonPrimitive.content)
        val item = pushed["meetingInfoList"]!!.jsonArray.single().jsonObject
        assertEquals("WT-511-自测", item["meetingName"]!!.jsonPrimitive.content)
        assertEquals("12月2日 周三 (今天) 下午 8:00 - 9:00", item["meetingTime"]!!.jsonPrimitive.content)
        assertEquals("", item["actualMeetingTime"]!!.jsonPrimitive.content)
        assertEquals("哒哒哒", item["orgName"]!!.jsonPrimitive.content)
        assertFalse(driver.actionLog.any { it.contains("预定会议") })
        assertEquals("calendar-meeting", driver.current?.name) // 详情后退回当日列表
    }

    @Test
    fun `511会议日-次日页的同名条目不参与采集与定位`() {
        // 真机 ViewPager 第 1 页 = 次日，同边界同形：采集与滚动必须只看第 0 页
        val page = CalendarMeetingFixture(listOf("WT-511-自测"), month = 12, day = 2, nextPageRows = listOf("WT-511-自测"))
        val driver = meetingWorld(page)
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, sink.results.single().second["meetingInfoList"]!!.jsonArray.size)
    }

    @Test
    fun `511会议日-详情页组织人行缺失-如实空串不虚构`() {
        val page = CalendarMeetingFixture(listOf("WT-511-自测"), month = 12, day = 2)
        val driver = meetingWorld(page) {
            MeetingDetailFixture("12月2日 周三 (今天) 下午 8:00 - 9:00", "", "哒哒哒", withActual = false, withOrganizer = false)
        }
        val (report, sink) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        val item = sink.results.single().second["meetingInfoList"]!!.jsonArray.single().jsonObject
        assertEquals("", item["orgName"]!!.jsonPrimitive.content)
        assertEquals("12月2日 周三 (今天) 下午 8:00 - 9:00", item["meetingTime"]!!.jsonPrimitive.content)
    }

    @Test
    fun `511入口-工作台日程标签本身不可点-经可点祖先进入并确认日历页标题`() {
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val emptyDay = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 11, day = 5)
        val driver = world(entry) { page -> onClick(page.screen, page.cell("5")!!) { push(emptyDay.screen) } }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertTrue(sink.results.isEmpty())
        assertEquals("calendar-meeting", driver.current?.name)
        assertTrue("应点可点容器 RelativeLayout", driver.actionLog.any { it.startsWith("click(android.widget.RelativeLayout") })
        assertFalse("不可点的「日程」标签本身不应被点", driver.actionLog.any { it.contains("mid1Txt") })
    }

    @Test
    fun `511入口-日程被横幅挤到折叠区-有界滚动工作台列表后找到并进入`() {
        // 真机 2026-12-02 晚：工作台顶部出现「AI 开放能力升级」横幅，「日程」掉到折叠区；懒加载列表里折叠区条目不在树上
        val emptyDay = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 11, day = 5)
        val wb = WorkbenchFixture(withCalendar = true)
        val group = wb.calendarEntryGroup!!
        group.detachFromParent()
        var scrolls = 0
        val driver = world(CalendarPageFixture(month = 11, day = 2, screenName = "calendar"), workbench = wb, onWorkbench = { w, cal ->
            onClick(w.screen, group) { push(cal) }
            onScroll(w.screen, w.workbenchList) { scrolls++; if (scrolls == 2) w.workbenchList.add(group) } // 第二屏才滚出来
        }) { page -> onClick(page.screen, page.cell("5")!!) { push(emptyDay.screen) } }
        val (report, _) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(2, scrolls)
    }

    @Test
    fun `511入口-滚动三次仍无日程入口-NODE_NOT_FOUND不点任何东西`() {
        val wb = WorkbenchFixture(withCalendar = true)
        wb.calendarEntryGroup!!.detachFromParent()
        var scrolls = 0
        var clicks = 0
        val driver = world(CalendarPageFixture(month = 11, day = 2, screenName = "calendar"), workbench = wb, onWorkbench = { w, _ ->
            onScroll(w.screen, w.workbenchList) { scrolls++ }
            onClick(w.screen, w.clockEntry!!) { clicks++ }
        })
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertTrue(report.errorReason.orEmpty().contains("3 次有界滚动"))
        assertEquals(3, scrolls)
        assertEquals(0, clicks)
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511空态-列表只有预定会议提示行-识别为无会议不推送且绝不点击`() {
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val emptyDay = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 11, day = 5)
        // 真机：ViewPager 两页各一行「预定会议...」
        emptyDay.listContainer.add(CalendarMeetingFixture.emptyStateRow())
        emptyDay.listContainer.add(CalendarMeetingFixture.emptyStateRow())
        val driver = world(entry) { page -> onClick(page.screen, page.cell("5")!!) { push(emptyDay.screen) } }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertTrue(sink.results.isEmpty())
        assertFalse(driver.actionLog.any { it.contains("预定会议") })
    }

    @Test
    fun `511日期格-折叠区目标先滚网格再定位-前月同号格不误选`() {
        // 真机 11 月形态：首屏 29/30（10 月尾巴）+「11月」+ 2..26；第五行折叠区 27..31 +「12月」+ 2、3
        val entry = CalendarPageFixture(
            month = 11, day = 2, screenName = "calendar",
            hiddenDescs = listOf("27", "28", "29", "30", "31", "12月", "2", "3"),
        )
        val nov30 = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 11, day = 30)
        var wrong = 0
        var scrolls = 0
        val driver = world(entry) { page ->
            onClick(page.screen, page.nthCell("30", 0)) { wrong++ } // 10月30日
            onClick(page.screen, page.nthCell("30", 1)) { push(nov30.screen) } // 11月30日
            onScroll(page.screen, page.monthGrid) { scrolls++; page.revealHiddenCells() }
        }
        val (report, _) = run(driver, "2026-11-30")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, scrolls)
        assertEquals(0, wrong)
        assertEquals("calendar-meeting", driver.current?.name)
    }

    @Test
    fun `511日期格-次月开头同号格不误选`() {
        // 12 月网格第五行可见的形态：29/30 是 11 月尾巴，末尾「1月」后的 2、3 是次年 1 月；
        // 请求 12月2日 时两格同号同屏，只能点「12月」之后、「1月」之前的那格
        val entry = CalendarPageFixture(
            month = 12, day = 1, screenName = "calendar",
            visibleDescs = listOf("29", "30", "12月") + (2..26).map(Int::toString) + listOf("27", "28", "29", "30", "31", "1月", "2", "3"),
        )
        val dec2 = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 12, day = 2)
        var wrong = 0
        val driver = world(entry) { page ->
            onClick(page.screen, page.nthCell("2", 1)) { wrong++ } // 次年 1月2日
            onClick(page.screen, page.nthCell("2", 0)) { push(dec2.screen) } // 12月2日
        }
        val (report, _) = run(driver, "2026-12-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(0, wrong)
    }

    @Test
    fun `511日期格-目标月份未显示-滚一屏仍无则NODE_NOT_FOUND且不点任何格`() {
        val december = CalendarPageFixture(month = 12, day = 2, screenName = "calendar")
        var clicks = 0
        var scrolls = 0
        val driver = world(december) { page ->
            page.visibleCells.forEach { cell -> onClick(page.screen, cell) { clicks++ } }
            onScroll(page.screen, page.monthGrid) { scrolls++ }
        }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertTrue(report.errorReason.orEmpty().contains("11月5日"))
        assertTrue(report.errorReason.orEmpty().contains("翻月上限"))
        assertEquals(0, clicks)
        assertEquals(4, scrolls) // 标题始终是 12 月：向后翻到上限即止，不再无限滚
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511跨月-目标月在下个月-网格向前翻到标题变成目标月后再定位`() {
        // 真机 2026-12-03：点标题/横滑都不切月，网格纵向滑过折叠行才滚到下一个月，标题随之变「2027年1月」
        val december = CalendarPageFixture(month = 12, day = 3, screenName = "calendar")
        val january = CalendarPageFixture(month = 1, day = 5, year = 2027, screenName = "calendar-jan",
            visibleDescs = listOf("1月") + (2..30).map(Int::toString), headerText = "1月5日", weekday = "周二")
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 1, day = 5, emptyHint = true)
        var scrolls = 0
        val driver = world(december, onWorkbench = { w, cal -> onClick(w.screen, w.calendarEntryGroup!!) { push(cal) } }) { page ->
            onScroll(page.screen, page.monthGrid) { scrolls++; show(january.screen) }
            onClick(january.screen, january.cell("5")!!) { push(emptyDay.screen) }
        }
        val (report, _) = run(driver, "2027-01-05")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, scrolls)
    }

    @Test
    fun `511跨月-目标日作为前月尾巴显示在下个月网格顶部-直接取用不翻页`() {
        // 真机 2026-12-03：1 月网格顶部一行是 12 月 27–31，再是「1月」标记；请求 12月30日 应点标记之前的那格
        val januaryTop = CalendarPageFixture(month = 1, day = 5, year = 2027, screenName = "calendar-jan-top",
            visibleDescs = listOf("27", "28", "29", "30", "31", "1月", "2") + (3..23).map(Int::toString), headerText = "2026年12月30日", weekday = "周三")
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 12, day = 30, emptyHint = true)
        var scrolls = 0
        val driver = world(januaryTop, onWorkbench = { w, cal -> onClick(w.screen, w.calendarEntryGroup!!) { push(cal) } }) { page ->
            onScroll(page.screen, page.monthGrid) { scrolls++ }
            onClick(januaryTop.screen, januaryTop.cell("30")!!) { push(emptyDay.screen) }
        }
        val (report, _) = run(driver, "2026-12-30")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(0, scrolls)
    }

    @Test
    fun `511跨月-目标日作为次月开头挂在显示月末尾-标记之后直接取用`() {
        // 1 月网格末尾：「2月」标记 + 2 月 2、3…；请求 2月2日 取标记之后那格（真机 2026-12-03 点到的是 2 月 2 日）
        val januaryBottom = CalendarPageFixture(month = 1, day = 2, year = 2027, screenName = "calendar-jan-bottom",
            visibleDescs = listOf("10", "11", "12", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "2月", "2", "3", "4"),
            headerText = "2027年2月2日", weekday = "周二")
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 2, day = 2, emptyHint = true)
        var scrolls = 0
        val driver = world(januaryBottom, onWorkbench = { w, cal -> onClick(w.screen, w.calendarEntryGroup!!) { push(cal) } }) { page ->
            onScroll(page.screen, page.monthGrid) { scrolls++ }
            onClick(januaryBottom.screen, januaryBottom.cell("2")!!) { push(emptyDay.screen) }
        }
        val (report, _) = run(driver, "2027-02-02")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(0, scrolls)
    }

    @Test
    fun `511跨月-目标月在显示月之前-网格向后翻`() {
        val january = CalendarPageFixture(month = 1, day = 5, year = 2027, screenName = "calendar-jan",
            visibleDescs = listOf("1月") + (2..30).map(Int::toString))
        val december = CalendarPageFixture(month = 12, day = 30, screenName = "calendar", visibleDescs = listOf("29", "30", "12月") + (2..31).map(Int::toString),
            headerText = "12月30日", weekday = "周三")
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 12, day = 30, emptyHint = true)
        var scrolls = 0
        val driver = world(january, onWorkbench = { w, cal -> onClick(w.screen, w.calendarEntryGroup!!) { push(cal) } }) { page ->
            onScroll(page.screen, page.monthGrid) { scrolls++; show(december.screen) }
            onClick(december.screen, december.nthCell("30", 1)!!) { push(emptyDay.screen) }
        }
        val (report, _) = run(driver, "2026-12-30")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, scrolls)
    }

    @Test
    fun `511落点-点日期格后头部日期不符-VERIFY_FAILED不读列表且仍在日历页不BACK`() {
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val otherDay = CalendarMeetingFixture(emptyList(), emptyHint = true, month = 11, day = 6) // 头部「11月6日」
        val driver = world(entry) { page -> onClick(page.screen, page.cell("5")!!) { push(otherDay.screen) } }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue(sink.results.isEmpty())
        assertFalse("仍在日历页不应 BACK", driver.actionLog.contains("back"))
    }

    @Test
    fun `511落点-点日期格被其他页面截走-BACK一次并VERIFY_FAILED`() {
        // 真机 2026-12-02：点「12」格被企微拉起 AiAssistantSceneMessageListActivity（没有日历标题）
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val elsewhere = FakeScreen("ai-assistant", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "synthetic", cls = TEXT_VIEW)) })
        val driver = world(entry) { page -> onClick(page.screen, page.cell("5")!!) { push(elsewhere) } }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(1, driver.actionLog.count { it == "back" })
        assertEquals("calendar", driver.current?.name)
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511详情-会议行点击后锚点读不到-先退回再NODE_NOT_FOUND`() {
        val meetingPage = CalendarMeetingFixture(listOf("周会"), month = 11, day = 5)
        val noAnchor = FakeScreen("detail-no-anchor", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "synthetic-detail", cls = TEXT_VIEW)) })
        val driver = world(CalendarPageFixture(month = 11, day = 2, screenName = "calendar")) { page ->
            onClick(page.screen, page.cell("5")!!) { push(meetingPage.screen) }
            onClick(meetingPage.screen, meetingPage.meetingNodes.getValue("周会")) { push(noAnchor) }
        }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertTrue(report.errorReason.orEmpty().contains("已退回一步"))
        assertEquals(1, driver.actionLog.count { it == "back" })
        assertEquals("calendar-meeting", driver.current?.name)
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511提示行与真实行并存-只读真实行详情-提示行不被点击`() {
        val meetingPage = CalendarMeetingFixture(listOf("周会"), month = 11, day = 5)
        val hint = CalendarMeetingFixture.emptyStateRow()
        meetingPage.listContainer.children.add(0, hint)
        hint.parent = meetingPage.listContainer
        val detail = MeetingDetailFixture("2026-11-05 14:00", "未开始", "组织者甲")
        val driver = world(CalendarPageFixture(month = 11, day = 2, screenName = "calendar")) { page ->
            onClick(page.screen, page.cell("5")!!) { push(meetingPage.screen) }
            onClick(meetingPage.screen, meetingPage.meetingNodes.getValue("周会")) { push(detail.screen) }
        }
        val (report, sink) = run(driver, "2026-11-05")
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, sink.results.size)
        assertFalse(driver.actionLog.any { it.contains("预定会议") })
    }
}
