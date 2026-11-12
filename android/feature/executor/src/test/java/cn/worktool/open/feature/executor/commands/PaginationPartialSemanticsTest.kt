/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingQuerySink
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.ContactsFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MyCustomersFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.QueryStopReason
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 分页车道（契约 §三.D）：502/507 分页读取的停止原因分类与 partial 语义。
 * 每个分支用 JVM 夹具驱动：同名多行、跨页重复出现、真实末页（页耗尽边界）、
 * 卡住无进展、非连续重复页、预算耗尽作废。停止读取≠完整名单：诊断只是观察，
 * 永不构成末页证明；partial 标记由回执层（DeviceSessionLoop metaJson）携带，
 * 名单数据本体形状（rawMsg nameList / 507 结构化 nameList）保持冻结不变。
 */
class PaginationPartialSemanticsTest {

    private val clock = FakeClock()
    private val gate = FakePauseGate()

    // ---- 502 真实执行器世界（通讯录 → 联系人分页） ----

    private fun run502(
        friendPages: List<List<String>>,
        maxPages: Int = 5,
        stallAfterScrolls: Int = -1,
    ): Triple<cn.worktool.open.feature.executor.runtime.ExecutionReport, RecordingQuerySink, UiDriver> {
        val world = cn.worktool.open.feature.executor.fixture.FriendListWorld(friendPages = friendPages)
        var scrolls = 0
        val driver = object : UiDriver by world.driver {
            override fun scroll(node: UiNode, direction: ScrollDirection): Boolean {
                scrolls++
                // 卡住场景：滚动被接纳但列表内容不再变化（真实窗口型列表的停滞形态）。
                if (stallAfterScrolls in 0..scrolls) return true
                return world.driver.scroll(node, direction)
            }
        }
        val sink = RecordingQuerySink()
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetFriendList(maxPages = maxPages),
            ExecutorRegistry.of(GetFriendListExecutor(sink)),
        )
        return Triple(report, sink, driver)
    }

    @Test
    fun `502同名多行逐行保留不去重`() {
        val (report, sink, _) = run502(listOf(listOf("同名甲", "同名甲", "同名乙")))
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        // 显示名不是稳定身份：同名行按观察顺序逐行保留，不合并、不丢弃。
        assertEquals(listOf("同名甲", "同名甲", "同名乙"),
            (sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(QueryStopReason.SCROLL_REJECTED, report.queryStopDiagnostics?.reason)
    }

    @Test
    fun `502跨页重复出现的名字保留全部观察`() {
        val (report, sink, _) = run502(listOf(listOf("甲", "乙"), listOf("乙", "丙")))
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        // 累积夹具：第 2 页观察=全容器，重复出现的"乙"再次入列（跨页重叠是观察不是身份）。
        assertEquals(listOf("甲", "乙", "甲", "乙", "乙", "丙"),
            (sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(QueryStopReason.SCROLL_REJECTED, report.queryStopDiagnostics?.reason)
        assertEquals(2, report.queryStopDiagnostics?.observedPages)
    }

    @Test
    fun `502真实末页夹具-页耗尽边界停止且名单完整外发`() {
        // 页耗尽=滚动动作不再被接纳（边界信号）；这是停止证据而非完整性证明——
        // 离线无法证明真实末页，诊断只记录 SCROLL_REJECTED，partial 语义由回执层恒标记。
        val (report, sink, _) = run502(listOf(listOf("a", "b"), listOf("c")))
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(QueryStopReason.SCROLL_REJECTED, report.queryStopDiagnostics?.reason)
        assertEquals(2, report.queryStopDiagnostics?.observedPages)
        assertEquals(listOf("a", "b", "a", "b", "c"),
            (sink.results.single().second as QueryResult.FriendList).friends)
    }

    @Test
    fun `502卡住无进展-滚动接纳但页面未变化则诚实停止保留partial名单`() {
        // 第 1 次滚动后列表停滞：第 2 页观察与第 1 页一致 → NO_SCROLL_PROGRESS 停止，
        // 已观察名单保留外发（partial），不烧尽预算、不作废。
        val (report, sink, _) = run502(listOf(listOf("a", "b")), stallAfterScrolls = 1)
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(QueryStopReason.NO_SCROLL_PROGRESS, report.queryStopDiagnostics?.reason)
        assertEquals(2, report.queryStopDiagnostics?.observedPages)
        assertEquals(listOf("a", "b", "a", "b"),
            (sink.results.single().second as QueryResult.FriendList).friends)
    }

    @Test
    fun `502预算耗尽-持续新内容则失败作废不外发`() {
        val world = cn.worktool.open.feature.executor.fixture.FriendListWorld(
            friendPages = listOf(listOf("a")),
            infiniteScroll = true,
        )
        val sink = RecordingQuerySink()
        val report = CommandRunner(world.driver, gate).execute(
            CommandIntent.GetFriendList(maxPages = 3),
            ExecutorRegistry.of(GetFriendListExecutor(sink)),
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(QueryStopReason.PAGE_BUDGET_EXHAUSTED, report.queryStopDiagnostics?.reason)
        assertTrue("预算耗尽时部分名单作废不外发", sink.results.isEmpty())
    }

    // ---- 507 我的客户（共享分页逻辑 + 结构化 nameList 形状冻结） ----

    private fun customersWorld(names: List<String>, pages: List<List<String>>, stall: Boolean = false): Pair<FakeUiDriver, MyCustomersFixture> {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        val customers = MyCustomersFixture(names = names, pages = pages)
        customers.entryNode?.let { contacts.screen.root.add(it) }
        var scrolls = 0
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            customers.entryNode?.let { onClick(contacts.screen, it) { push(customers.screen) } }
            customers.listContainer?.let { container ->
                onScrollResult(customers.screen, container) {
                    scrolls++
                    if (stall && scrolls > 1) return@onScrollResult true // 接纳但内容不变
                    customers.appendNextPage()
                }
            }
        }
        return driver to customers
    }

    @Test
    fun `507卡住无进展-停止原因分类贯通且nameList形状不变`() {
        // 两页后停滞：滚动接纳但第 3 页观察与第 2 页一致 → NO_SCROLL_PROGRESS。
        val (driver, _) = customersWorld(listOf("a", "a"), listOf(listOf("a"), listOf("a")), stall = true)
        val sink = RecordingStructuredSink()
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetAllFriendInfo(),
            ExecutorRegistry.of(GetAllFriendInfoExecutor(sink)),
        )
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(QueryStopReason.NO_SCROLL_PROGRESS, report.queryStopDiagnostics?.reason)
        assertEquals(3, report.queryStopDiagnostics?.observedPages)
        // 数据本体形状冻结：仅 nameList（partial/停止原因走回执 metaJson，不改正文）。
        // 累积夹具：观察=全容器，三页观察分别为 [a]/[a,a]/[a,a]。
        assertEquals(setOf("nameList"), sink.results.single().second.keys)
        assertEquals(List(5) { "a" }, sink.results.single().second["nameList"]!!.jsonArray.map { (it as JsonPrimitive).content })
    }

    @Test
    fun `507同名跨页保留观察-边界停止`() {
        val (driver, _) = customersWorld(
            listOf("同客", "同客", "next"),
            listOf(listOf("同客"), listOf("同客", "next")),
        )
        val sink = RecordingStructuredSink()
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetAllFriendInfo(),
            ExecutorRegistry.of(GetAllFriendInfoExecutor(sink)),
        )
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(QueryStopReason.SCROLL_REJECTED, report.queryStopDiagnostics?.reason)
        val names = sink.results.single().second["nameList"]!!.jsonArray.map { (it as JsonPrimitive).content }
        assertEquals(listOf("同客", "同客", "同客", "next"), names)
    }

    // ---- 诊断内容不泄露（内容无关） ----

    @Test
    fun `诊断快照不含名单内容`() {
        val (report, _) = run502(listOf(listOf("私人观察甲")))
        val diagnostic = report.queryStopDiagnostics.toString()
        assertTrue(diagnostic.isNotEmpty())
        assertTrue("诊断不得携带名单内容", !diagnostic.contains("私人观察甲"))
    }
}
