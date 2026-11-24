/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    @Test fun memberGridReadsNamesAndSkipsAddCell() {
        val page = fakeNode(cls = VIEW_GROUP) { add(memberGrid("朱杰", "哒哒哒", "ovan", "嘻嘻哈哈")) }
        assertEquals(listOf("朱杰", "哒哒哒", "ovan", "嘻嘻哈哈"), GroupSettingsRows.memberNames(page))
    }
    @Test fun twoCandidateGridsAreAmbiguousAndYieldNothing() {
        val page = fakeNode(cls = VIEW_GROUP) { add(memberGrid("A")); add(memberGrid("B")) }
        assertEquals(emptyList<String>(), GroupSettingsRows.memberNames(page))
    }
    @Test fun noGridYieldsNothing() {
        assertEquals(emptyList<String>(), GroupSettingsRows.memberNames(fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "x", cls = TEXT_VIEW)) }))
    }
}
