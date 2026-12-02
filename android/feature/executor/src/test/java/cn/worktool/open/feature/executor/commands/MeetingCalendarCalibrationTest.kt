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

    private fun run(driver: FakeUiDriver, date: String): Pair<ExecutionReport, RecordingStructuredSink> {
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

    @Test
    fun `511入口-工作台日程标签本身不可点-经可点祖先进入并确认日历页标题`() {
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 11, day = 5)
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
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 11, day = 5)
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
        val emptyDay = CalendarMeetingFixture(emptyList(), month = 11, day = 5)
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
        val nov30 = CalendarMeetingFixture(emptyList(), month = 11, day = 30)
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
        val dec2 = CalendarMeetingFixture(emptyList(), month = 12, day = 2)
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
        assertEquals(0, clicks)
        assertEquals(1, scrolls)
        assertTrue(sink.results.isEmpty())
    }

    @Test
    fun `511落点-点日期格后头部日期不符-VERIFY_FAILED不读列表且仍在日历页不BACK`() {
        val entry = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
        val otherDay = CalendarMeetingFixture(emptyList(), month = 11, day = 6) // 头部「11月6日」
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
