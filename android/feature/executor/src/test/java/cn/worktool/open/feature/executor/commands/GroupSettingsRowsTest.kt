/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 群设置页行值读取（2026-11-24 真机校准）：三层行结构 + 旧兄弟布局兼容 + 未命名语义。 */
class GroupSettingsRowsTest {
    private val rules = WeworkScreenRules()

    /** 实测三层结构：rowParent > [hm2 > nn5 > hn1 标签] + [lkv > lm8 值]。 */
    private fun liveRow(label: String, value: String?) = fakeNode(cls = VIEW_GROUP, clickable = true) {
        add(fakeNode(resId = "com.tencent.wework:id/hm2", cls = VIEW_GROUP) {
            add(fakeNode(resId = "com.tencent.wework:id/nn5", cls = "android.widget.LinearLayout") {
                add(fakeNode(resId = "com.tencent.wework:id/hn1", cls = TEXT_VIEW, text = label))
            })
        })
        if (value != null) add(fakeNode(resId = "com.tencent.wework:id/lkv", cls = VIEW_GROUP) {
            add(fakeNode(resId = "com.tencent.wework:id/lm8", cls = TEXT_VIEW, text = value))
        })
    }
    private fun livePage(nameValue: String?) = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(text = "聊天信息(4)", cls = TEXT_VIEW))
        add(liveRow("查看全部群成员", "4人")); add(liveRow("群聊名称", nameValue)); add(liveRow("群二维码", null)); add(liveRow("群公告", ""))
    }

    @Test fun liveThreeLevelRowResolvesValueAndMarker() {
        val page = livePage("显式群名")
        assertEquals("显式群名", GroupSettingsRows.rowText(page, rules, "群聊名称"))
        assertNull("无值行（群二维码入口）不是行值", GroupSettingsRows.rowValue(page, rules, "群二维码"))
    }
    @Test fun legacySiblingLayoutStillResolves() {
        val legacy = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "群聊名称", cls = TEXT_VIEW))
            add(fakeNode(resId = "com.tencent.wework:id/lm8", cls = TEXT_VIEW, text = "旧布局群名"))
        }
        assertEquals("旧布局群名", GroupSettingsRows.rowText(legacy, rules, "群聊名称"))
    }
    @Test fun unnamedFallsBackToRequestedNameAndExplicitWins() {
        val requested = "朱杰、ovan、嘻嘻哈哈、哒哒哒"
        assertEquals(requested, GroupSettingsRows.resolveGroupName(livePage("未命名"), rules, requested))
        assertEquals(requested, GroupSettingsRows.resolveGroupName(livePage(""), rules, requested))
        assertEquals("显式群名", GroupSettingsRows.resolveGroupName(livePage("显式群名"), rules, requested))
    }
    @Test fun missingLabelYieldsNull() {
        assertNull(GroupSettingsRows.rowValue(livePage("x"), rules, "不存在的行"))
    }

    /** 实测成员网格:横向 RecyclerView(无 id)>LinearLayout 单元>名字 TextView;末尾「+」单元无文本。 */
    private fun memberGrid(vararg names: String) = fakeNode(cls = "androidx.recyclerview.widget.RecyclerView") {
        names.forEach { add(fakeNode(cls = "android.widget.LinearLayout") { add(fakeNode(cls = TEXT_VIEW, text = it)) }) }
        add(fakeNode(cls = "android.widget.LinearLayout") { add(fakeNode(cls = "android.view.View")) })
    }
    /** 实测页眉区:成员网格(top 249,bottom 580) 在「查看全部群成员」行(top 625)之上;页尾另有快捷行(top 1563)。 */
    private fun memberRow(label: String, top: Int, texts: List<String>) = fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", bounds = NodeRect(33, top, 1047, top + 331)) {
        texts.forEach { add(fakeNode(cls = "android.widget.LinearLayout", bounds = NodeRect(0, top + 55, 166, top + 287)) { add(fakeNode(cls = TEXT_VIEW, text = it)) }) }
    }
    @Test fun memberGridAboveMemberRowIsReadAndToolsRowIgnored() {
        val page = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "聊天信息(4)", cls = TEXT_VIEW, bounds = NodeRect(132, 129, 381, 193)))
            add(memberRow("grid", 249, listOf("朱杰", "哒哒哒", "ovan", "嘻嘻哈哈")))
            add(fakeNode(text = "查看全部群成员", cls = TEXT_VIEW, bounds = NodeRect(66, 625, 395, 689)))
            add(memberRow("tools", 1563, listOf("文件", "图片/视频", "链接", "群工具", "小程序")))
        }
        assertEquals(listOf("朱杰", "哒哒哒", "ovan", "嘻嘻哈哈"), GroupSettingsRows.memberNames(page, rules))
    }
    @Test fun twoHeaderGridsOrMissingBoundaryYieldNothing() {
        val two = fakeNode(cls = VIEW_GROUP) {
            add(memberRow("a", 100, listOf("A"))); add(memberRow("b", 450, listOf("B")))
            add(fakeNode(text = "查看全部群成员", cls = TEXT_VIEW, bounds = NodeRect(66, 900, 395, 960)))
        }
        assertEquals(emptyList<String>(), GroupSettingsRows.memberNames(two, rules))
        val noBoundary = fakeNode(cls = VIEW_GROUP) { add(memberRow("a", 100, listOf("A"))) }
        assertEquals(emptyList<String>(), GroupSettingsRows.memberNames(noBoundary, rules))
    }

    @Test fun memberListPartialCrossChecksHeaderCount() {
        fun page(header: String?, rows: Int): FakeExecutorNode {
            val root = fakeNode(cls = VIEW_GROUP)
            if (header != null) root.add(fakeNode(text = header, cls = TEXT_VIEW))
            repeat(rows) { root.add(liveRow("群聊名称", if (it == 0) "未命名" else "x")) }
            return root
        }
        assertFalse("页头计数一致不得标 partial", GroupSettingsRows.memberListPartial(page("聊天信息(4)", 4), rules, 4))
        assertTrue("页头 9 人仅读到 4 须标 partial", GroupSettingsRows.memberListPartial(page("聊天信息(9)", 4), rules, 4))
        assertTrue("页头不可读=保守标 partial", GroupSettingsRows.memberListPartial(page(null, 4), rules, 4))
        assertTrue("页头格式异常=保守标 partial", GroupSettingsRows.memberListPartial(page("聊天信息", 4), rules, 4))
    }
    @Test fun explicitNameReflectsUnnamedSemantics() {
        assertTrue(GroupSettingsRows.isExplicitName(livePage("显式群名"), rules))
        assertFalse(GroupSettingsRows.isExplicitName(livePage("未命名"), rules))
        assertFalse(GroupSettingsRows.isExplicitName(livePage(""), rules))
    }
}
