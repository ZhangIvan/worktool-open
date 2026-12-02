package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.CalendarMeetingFixture
import cn.worktool.open.feature.executor.fixture.CalendarPageFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MeetingDetailFixture
import cn.worktool.open.feature.executor.fixture.WorkbenchFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 511 GET_MEETING_INFO 分页往返重找与返回失败传播（C1 批 A；508 已冻结模式对齐，
 * fixture 照 QueryDetailScopeFixTest 合成世界同族）：
 * - 跨页条目真实不可见（替换式翻页，非既有 append 同屏形态）时经有界回翻/前翻重找，
 *   全部命中且详情关联正确（旧代码在该形态对第一页条目直接 NODE_NOT_FOUND 误失败）；
 * - goBack 返回 false 显式 ACTION_REJECTED 传播（旧代码忽略返回值、停在详情页仍报
 *   成功——即 QueryDetailScopeFixTest 原 meetingRejectedBackCharacterization 的原错）；
 * - 重找两方向护栏用尽（条目消失）如实 NODE_NOT_FOUND，零结果外发。
 */
class GroupInfoPagingRecoveryTest {

    /**
     * 替换式双向翻页会议世界：FORWARD/BACKWARD 逐页移动并整页渲染（旧页条目真实
     * 不可见——区别于 append 式同屏追加）。[vanishOnBackward] 首次回翻时把该条目
     * 从所有页永久移除（重找用尽反例：条目跨页消失）。
     */
    private class PagedMeetingWorld(
        pages: List<List<String>>,
        private val vanishOnBackward: String? = null,
    ) {
        val fake = FakeUiDriver(FakeClock())
        private val pageData = pages.map { it.toMutableList() }.toMutableList()
        var page = 0
            private set
        private var vanished = false

        /** 第 0 页（当天）RecyclerView：容器选择器链到这里，采集与滚动都在当天列表内。 */
        val container: FakeExecutorNode = fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true, visible = true)

        /** 外层 ViewPager lwz（真机可横向翻日；执行器不滚它）。 */
        private val pager: FakeExecutorNode = fakeNode(
            cls = "androidx.viewpager.widget.ViewPager",
            resId = "com.tencent.wework:id/lwz",
            scrollable = true,
        ) { add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", visible = false) { add(CalendarMeetingFixture.emptyStateRow()) }); add(container) }

        /** 选中 11月5日 后的页面：真机骨架（标题 o64 + 网格 l_8 + 头部 drx/mme「11月5日 周四」）+ 当日列表区。 */
        private val listScreen = CalendarPageFixture(month = 11, day = 5, list = pager, screenName = "calendar-meeting").screen

        init {
            val home = HomeFixture(conversations = listOf("synthetic-home"))
            val workbench = WorkbenchFixture(withCalendar = true)
            home.screen.root.children.last().add(workbench.workbenchTab)
            val calendar = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
            val nodes = pageData.flatten().associateWith { meetingNode(it) }
            fake.apply {
                show(home.screen)
                onClick(home.screen, workbench.workbenchTab) { push(workbench.screen) }
                onClick(workbench.screen, workbench.calendarEntryGroup!!) { push(calendar.screen) }
                onClick(calendar.screen, calendar.cell("5")!!) { push(listScreen) }
                nodes.forEach { (name, node) -> onClick(listScreen, node) { push(detailScreen(name)) } }
                onScrollResult(listScreen, container) {
                    val backward = actionLog.last().contains("BACKWARD")
                    if (backward && vanishOnBackward != null && !vanished) {
                        vanished = true
                        pageData.forEach { it.remove(vanishOnBackward) }
                    }
                    val moved = if (backward) page > 0 else page < pageData.size - 1
                    if (moved) {
                        page += if (backward) -1 else 1
                        render()
                        true
                    } else {
                        false
                    }
                }
            }
            render()
        }

        private fun meetingNode(name: String) = fakeNode(
            text = name, resId = "com.tencent.wework:id/n5g",
            cls = TEXT_VIEW, clickable = true,
        )

        private fun detailScreen(name: String) = FakeScreen(
            "detail-$name",
            MeetingDetailFixture("2026-11-05 14:00", "", "owner-$name").screen.root,
        )

        /** 整页渲染：清空容器后按当前页重建条目（复用导航注册形态）。 */
        private fun render() {
            container.children.toList().forEach { it.detachFromParent() }
            pageData[page].forEach { name ->
                val rebuilt = meetingNode(name)
                container.add(rebuilt)
                fake.onClick(listScreen, rebuilt) { push(detailScreen(name)) }
            }
        }
    }

    /** QueryWindowGuard 装配（511 经 CommandRunner 走查询窗口；照 Observed 同型）。 */
    private class Guarded(private val fake: FakeUiDriver, private val backAction: () -> Boolean) : UiDriver by fake, QueryWindowDriverFactory {
        private val windows = mutableMapOf<String, Int>()
        private fun window() = windows.getOrPut(fake.current!!.name) { windows.size + 1 }

        private inner class ApiNode(val node: UiNode, override val windowId: Int) : UiNode by node {
            override val packageName = "com.tencent.wework"
            // 底层节点显式给了可见性就沿用（511 的 ViewPager 离屏页 visible=false），否则按可见处理以通过守卫动作检查
            override val isVisibleToUser: Boolean? get() = node.isVisibleToUser ?: true
            override val isEnabled = true
            override fun childAt(index: Int) = node.childAt(index)?.let { ApiNode(it, windowId) }
            override val parent get() = node.parent?.let { ApiNode(it, windowId) }
            override fun performAction(action: Int, textArgument: String?): Boolean = when (action) {
                NodeAction.CLICK -> fake.click(node)
                NodeAction.SCROLL_FORWARD -> fake.scroll(node, ScrollDirection.FORWARD)
                NodeAction.SCROLL_BACKWARD -> fake.scroll(node, ScrollDirection.BACKWARD)
                else -> false
            }
        }

        override fun openQueryWindowDriver() = QueryWindowGuard(fake, {
            fake.currentRoot()?.let { QueryWindowObservation(ApiNode(it, window()), window()) }
        }, backAction)
    }

    private val intent = CommandIntent.GetMeetingInfo("2026-11-05")

    private fun execute(world: PagedMeetingWorld, sink: RecordingStructuredSink, backAccepted: () -> Boolean) =
        CommandRunner(Guarded(world.fake, backAccepted), FakePauseGate())
            .execute(intent, ExecutorRegistry.of(GetMeetingInfoExecutor(sink)))

    private fun realBack(world: PagedMeetingWorld): () -> Boolean = { world.fake.goBack() }

    // ---- ① 跨页重找正例：替换式两页，第一页条目经回翻重找、第二页条目经前翻重找 ----

    @Test
    fun `跨页重找-替换式翻页两页条目全部命中且详情关联正确`() {
        val world = PagedMeetingWorld(pages = listOf(listOf("晨会"), listOf("周会")))
        val sink = RecordingStructuredSink()
        val report = execute(world, sink, realBack(world))

        assertEquals(
            "替换式翻页下两页条目都应经往返重找命中（旧代码第一页条目直接 NODE_NOT_FOUND 误失败）",
            ExecutionStatus.SUCCEEDED,
            report.status,
        )
        val rows = sink.results.single().second["meetingInfoList"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, rows.size)
        assertEquals("晨会", rows[0]["meetingName"]?.jsonPrimitive?.content)
        assertEquals("owner-晨会", rows[0]["orgName"]?.jsonPrimitive?.content)
        assertEquals("周会", rows[1]["meetingName"]?.jsonPrimitive?.content)
        assertEquals("owner-周会", rows[1]["orgName"]?.jsonPrimitive?.content)
        // 往返轨迹：采集 FORWARD 到末页后，处理首条目回翻 BACKWARD、处理次条目前翻 FORWARD
        val scrolls = world.fake.actionLog.filter { it.startsWith("scroll") }
        assertTrue("处理第一页条目应有回翻（BACKWARD）", scrolls.any { it.contains("BACKWARD") })
        assertTrue("处理第二页条目应有前翻（FORWARD 总数 ≥ 采集 2 次 + 重找 1 次）",
            scrolls.count { it.contains("FORWARD") } >= 3)
    }

    // ---- ② 返回失败传播：goBack=false 显式 ACTION_REJECTED，零结果外发，不追加 Back ----

    @Test
    fun `返回失败传播-单次Back被拒不追加不冒充成功`() {
        val world = PagedMeetingWorld(pages = listOf(listOf("晨会")))
        val sink = RecordingStructuredSink()
        val report = execute(world, sink) { false }

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("read-meeting-details", report.errorStepId)
        assertEquals("失败发生在推送前：零结果外发", 0, sink.results.size)
        assertEquals("拒绝的返回不追加任何 back 动作", 0, world.fake.actionLog.count { it == "back" })
        assertEquals("返回未被接纳，仍停留详情页", "detail-晨会", world.fake.current?.name)
    }

    // ---- ③ 重找用尽：条目首次回翻时跨页消失，两方向护栏用尽如实 NODE_NOT_FOUND ----

    @Test
    fun `重找失败显式失败-条目消失两方向护栏用尽`() {
        val world = PagedMeetingWorld(
            pages = listOf(listOf("晨会"), listOf("周会")),
            vanishOnBackward = "晨会",
        )
        val sink = RecordingStructuredSink()
        val report = execute(world, sink, realBack(world))

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("read-meeting-details", report.errorStepId)
        assertTrue("重找失败零结果外发", sink.results.isEmpty())
        assertFalse("不虚构点击消失条目", world.fake.actionLog.any { it.startsWith("click") && it.contains("晨会") })
    }

    // ---- ④ 控制组：单页单会正常往返（重找与签名校验不破坏既有正常路径） ----

    @Test
    fun `单页控制组-正常返回签名一致成功推送`() {
        val world = PagedMeetingWorld(pages = listOf(listOf("晨会")))
        val sink = RecordingStructuredSink()
        val report = execute(world, sink, realBack(world))

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        val rows = sink.results.single().second["meetingInfoList"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, rows.size)
        assertEquals("owner-晨会", rows[0]["orgName"]?.jsonPrimitive?.content)
    }
}
