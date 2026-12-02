/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.runtime.PaginatedListReader
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 511 选择器直接吃真机 uiautomator 树（Redmi K30 / 企微 5.0.13(84802)，2026-12-02 晚，自建测试日程
 * 「WT-511-自测」后采集；文本已脱敏，结构/ID/类名/标志原样）。夹具是人手镜像，这里才是真机本身。
 */
class CalendarRealTreeTest {

    private val rules = WeworkScreenRules()

    private fun load(name: String): FakeExecutorNode {
        val stream = javaClass.getResourceAsStream("/calendar-5_0_13-84802/$name")!!
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
        fun elements(e: Element) = (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()
        fun conv(e: Element): FakeExecutorNode {
            val text = e.getAttribute("text")
            val desc = e.getAttribute("content-desc")
            val node = fakeNode(
                text = text.takeIf { it.isNotEmpty() && !it.startsWith("<redacted") },
                resId = e.getAttribute("resource-id").takeIf { it.isNotEmpty() },
                cls = e.getAttribute("class").ifEmpty { "android.view.View" },
                clickable = e.getAttribute("clickable") == "true",
                scrollable = e.getAttribute("scrollable") == "true",
                contentDesc = desc.takeIf { it.isNotEmpty() && !it.startsWith("<redacted") },
                visible = true, // uiautomator 只导出可见节点；真机当前页=第一个可见子页
            )
            elements(e).filter { it.tagName == "node" }.forEach { node.add(conv(it)) }
            return node
        }
        return conv(elements(doc.documentElement).first { it.tagName == "node" })
    }

    @Test
    fun `容器链解析到 ViewPager 第 0 页的 RecyclerView 且只含当天真实行`() {
        val root = load("calendar-meeting-day.xml")
        val containers = rules.findAll(root, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER)
        assertEquals(1, containers.size)
        val page0 = containers.single()
        assertEquals("androidx.recyclerview.widget.RecyclerView", page0.className)
        val titles = rules.findAll(page0, WeworkSelectorIds.MEETING_LIST_ITEM).mapNotNull { it.text }
        assertEquals(listOf("WT-511-自测"), titles) // 不含「预定会议...」提示行，也不含次日页
    }

    @Test
    fun `分页读取器在真机树上采集到真实行标题`() {
        val root = load("calendar-meeting-day.xml")
        val reader = PaginatedListReader(rules, WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER, WeworkSelectorIds.MEETING_LIST_ITEM, "当日日程列表")
        val driver = FakeUiDriver().apply { show(FakeScreen("calendar-meeting", root)) }
        val first = reader.pageSteps(3, "collect-meetings").first()
        assertEquals(cn.worktool.open.feature.executor.exec.StepOutcome.Success, first.action(driver))
        assertEquals(listOf("WT-511-自测"), reader.collected.toList())
    }

    @Test
    fun `详情页三字段在真机树上读到预定时间与组织人-实际时间不存在`() {
        val detail = load("calendar-event-detail.xml")
        assertEquals("12月2日 周三 (今天) 下午 8:00 - 9:00", rules.find(detail, WeworkSelectorIds.MEETING_DETAIL_SCHEDULED_TIME)?.text)
        assertEquals("哒哒哒", rules.find(detail, WeworkSelectorIds.MEETING_DETAIL_ORGANIZER)?.text)
        assertNull(rules.find(detail, WeworkSelectorIds.MEETING_DETAIL_ACTUAL_TIME))
        assertTrue(rules.find(detail, WeworkSelectorIds.CALENDAR_PAGE_TITLE) == null) // 详情页没有日历标题，不会被当成列表页
    }
}
