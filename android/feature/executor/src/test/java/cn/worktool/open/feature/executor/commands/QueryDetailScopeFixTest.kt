package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Diagnostic only. All screens/actions/observations synthetic; actual registry/runner/guard. */
class QueryDetailScopeFixTest {
    private class Observed(val fake: FakeUiDriver, val mode: String) : UiDriver by fake, QueryWindowDriverFactory {
        private val windows = mutableMapOf<String, Int>()
        private fun window() = if (mode == "false-restored") 7 else windows.getOrPut(fake.current!!.name) { windows.size + 1 }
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
        }, { when (mode) { "back-false", "back-cross" -> { fake.actionLog += "back-rejected"; false }; "true-stuck" -> true; "false-restored" -> { fake.goBack(); false }; else -> fake.goBack() } })
    }

    private fun run(type: Int, mode: String) {
        val home = HomeFixture(conversations = listOf("synthetic-home"))
        val d = FakeUiDriver().apply { show(home.screen) }
        val list: FakeScreen
        val container: FakeExecutorNode
        val intent: CommandIntent
        if (type == 508) {
            val contacts = ContactsFixture(withNewFriendsEntry = false, withGroupChatEntry = true)
            val groups = GroupListFixture(listOf(listOf("same-name")), itemClickable = true)
            list = groups.screen; container = groups.listContainer
            d.onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            d.onClick(contacts.screen, contacts.groupChatEntry!!) { push(list) }
            intent = CommandIntent.GetAllGroupInfo(queryResultVersion = 1)
        } else {
            val workbench = WorkbenchFixture(withCalendar = true)
            home.screen.root.children.last().add(workbench.workbenchTab)
            val calendar = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
            val meetings = CalendarMeetingFixture(listOf("same-name"))
            list = meetings.screen; container = meetings.listContainer
            d.onClick(home.screen, workbench.workbenchTab) { push(workbench.screen) }
            d.onClick(workbench.screen, workbench.calendarEntryGroup!!) { push(calendar.screen) }
            d.onClick(calendar.screen, calendar.cell("5")!!) { push(list) }
            intent = CommandIntent.GetMeetingInfo("2026-11-05")
        }
        val itemId = if (type == 508) "group_list_item_name" else "n5g"
        fun item(name: String) = fakeNode(text = name, resId = "com.tencent.wework:id/$itemId", cls = TEXT_VIEW, clickable = true)
        fun detail(owner: String, key: String): FakeScreen = if (type == 508) {
            val f = GroupDetailFixture(groupName = if(key == "detail-second") "second-name" else "same-name", owner = owner, announcement = "synthetic", members = listOf("synthetic-member"))
            FakeScreen(key, f.screen.root)
        } else MeetingDetailFixture("2026-11-05 14:00", "", owner, screenName = key).screen
        if (mode == "rules-custom") {
            container.textValue = "synthetic-custom-region"
            container.children.toList().forEach { it.detachFromParent() }
            container.add(fakeNode(text = "same-name", resId = "synthetic:custom-item", clickable = true))
        }
        val first = container.children.single()
        d.onClick(list, first) {
            val firstDetail = detail("intended-owner", "detail-first")
            if (mode in listOf("back-cross", "true-stuck")) firstDetail.root.add(fakeNode(text = "second-name", clickable = true))
            push(firstDetail)
        }
        if (mode == "outside" || mode == "outside-item") {
            val decoy = if (mode == "outside-item") item("same-name") else fakeNode(text = "same-name", clickable = true)
            val old = list.root.children.toList()
            old.forEach { it.detachFromParent() }
            list.root.add(decoy); old.forEach { list.root.add(it) }
            d.onClick(list, decoy) { push(detail("outside-owner", "detail-decoy")) }
        }
        if (mode == "duplicate") {
            val second = item("same-name"); container.add(second)
            d.onClick(list, second) { push(detail("second-owner", "detail-second")) }
        }
        if (mode in listOf("back-cross", "two-normal", "true-stuck", "false-restored")) {
            val second = item("second-name"); container.add(second)
            d.onClick(list, second) { push(detail("second-owner", "detail-second")) }
        }
        var moved = false
        d.onScrollResult(list, container) {
            if ((mode == "replacement" || mode == "append") && !moved) {
                moved = true
                if (mode == "replacement") container.children.toList().forEach { it.detachFromParent() }
                val second = item("second-name"); container.add(second)
                onClick(list, second) { push(detail("second-owner", "detail-second")) }
                true
            } else {
                if (mode == "missing-container") container.detachFromParent()
                // 511 的容器选择器是 ViewPager lwz → 第 0 页 RecyclerView：诱饵也得是同形（ViewPager 带 RecyclerView 子节点）才算歧义
                if (mode == "multiple-containers") list.root.add(
                    if (type == 508) fakeNode(resId = container.viewIdResourceName, cls = container.className ?: VIEW_GROUP)
                    else fakeNode(resId = "com.tencent.wework:id/lwz", cls = "androidx.viewpager.widget.ViewPager") {
                        add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", visible = true))
                    },
                )
                if (mode == "missing-item") first.detachFromParent()
                false
            }
        }
        val sink = RecordingStructuredSink()
        val injected = WeworkScreenRules(cn.worktool.open.core.accessibility.rules.RuleConfig(1, listOf(
            cn.worktool.open.core.accessibility.rules.SelectorDef(
                if (type == 508) WeworkSelectorIds.GROUP_LIST_CONTAINER else WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER,
                if (mode == "rules-custom") cn.worktool.open.core.accessibility.rules.MatchSpec(text = "synthetic-custom-region")
                else cn.worktool.open.core.accessibility.rules.MatchSpec(resourceId = "synthetic:never-present")),
            cn.worktool.open.core.accessibility.rules.SelectorDef(
                if (type == 508) WeworkSelectorIds.GROUP_LIST_ITEM else WeworkSelectorIds.MEETING_LIST_ITEM,
                cn.worktool.open.core.accessibility.rules.MatchSpec(resourceId = "synthetic:custom-item")),
        )))
        val registry = if (mode == "rules-direct") ExecutorRegistry.of(
            if (type == 508) GetAllGroupInfoExecutor(sink, injected) else GetMeetingInfoExecutor(sink, injected)
        ) else ExecutorRegistry.defaultFullBatch(testBindings(structured = sink), if (mode == "rules-registry" || mode == "rules-custom") injected else null)
        val report = CommandRunner(Observed(d, mode), FakePauseGate()).execute(intent, registry)
        println("AUDIT type=$type mode=$mode status=${report.status} code=${report.errorCode} step=${report.errorStepId} outputs=${sink.results} current=${d.current?.name} actions=${d.actionLog}")
        if (type == 508 && mode in listOf("back-false", "back-cross", "false-restored")) {
            assertEquals(ExecutionStatus.FAILED,report.status)
            assertEquals(ExecutorErrorCodes.ACTION_REJECTED,report.errorCode)
            assertEquals(1,sink.results.size) // first content was read; failed Back never authorizes another target
            assertFalse(d.actionLog.any { it.startsWith("click") && it.contains("second-name") })
            return
        }
        if (type == 508 && mode == "append") {
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(3, sink.results.size) // page1 A, page2 A+B are observations, not stable identities
            assertEquals(listOf("0","1","2"), sink.results.map { it.second["resultItemIndex"].toString() })
            assertEquals(JsonPrimitive("intended-owner"),sink.results.first().second["groupOwner"])
            assertEquals(JsonPrimitive(false),sink.results[1].second["succeeded"])
            assertEquals(JsonPrimitive("second-owner"), sink.results.last().second["groupOwner"])
            return
        }
        if(type==508 && mode in listOf("true-stuck","missing-container","multiple-containers","missing-item")) {
            assertEquals(ExecutionStatus.FAILED,report.status)
            assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
            assertEquals(1,sink.results.size)
            assertEquals(JsonPrimitive("intended-owner"),sink.results.single().second["groupOwner"])
            assertFalse(d.actionLog.any { it.startsWith("click") && it.contains("second-name") })
            return
        }
        if (mode == "back-false") {
            if (type == 508) return // 508 已在上方 ACTION_REJECTED 分支返回，不可达兜底
            // C1 批 A 修复后 511 与 508 同语义：返回失败显式传播（不再把
            // 「停在详情页」当成功——原 characterization（SUCCEEDED+detail-first）
            // 即本批修复的原错锚点）。
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
            assertEquals("read-meeting-details", report.errorStepId)
            assertEquals("失败发生在推送前：零结果外发", 0, sink.results.size)
            assertEquals("detail-first", d.current?.name)
            assertTrue(d.actionLog.contains("back-rejected"))
            return
        }
        if (mode == "rules-direct" || mode == "rules-registry") {
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertTrue(sink.results.isEmpty())
            return
        }
        if (mode in listOf("back-cross", "true-stuck", "false-restored", "duplicate", "missing-container", "multiple-containers", "missing-item")) {
            if (type == 508) {
                assertEquals(ExecutionStatus.FAILED, report.status)
                assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
                assertEquals("verify-group-pages", report.errorStepId)
                assertEquals(if (mode in listOf("back-cross", "true-stuck", "duplicate")) 2 else 1, sink.results.size)
                assertEquals(JsonPrimitive(false), sink.results.last().second["succeeded"])
                if (mode in listOf("back-cross", "true-stuck")) assertEquals(JsonPrimitive("intended-owner"), sink.results.first().second["groupOwner"])
            } else when (mode) {
                // 批 A 修复：返回被拒（back-cross/false-restored 同型）→ ACTION_REJECTED；
                // 返回「成功」但页面未回列表（true-stuck）→ 返回签名校验 VERIFY_FAILED；
                // 条目不可见/不唯一（duplicate/missing-*）→ NODE_NOT_FOUND（含重找后）。
                "back-cross", "false-restored" -> {
                    assertEquals(ExecutionStatus.FAILED, report.status)
                    assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
                    assertEquals("read-meeting-details", report.errorStepId)
                    assertTrue(sink.results.isEmpty())
                }
                "true-stuck" -> {
                    assertEquals(ExecutionStatus.FAILED, report.status)
                    assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
                    assertEquals("read-meeting-details", report.errorStepId)
                    assertTrue(sink.results.isEmpty())
                }
                else -> {
                    assertEquals(ExecutionStatus.FAILED, report.status)
                    assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
                    assertEquals("read-meeting-details", report.errorStepId)
                    assertTrue(sink.results.isEmpty())
                }
            }
            assertFalse(d.actionLog.any { it.contains("second-name") && it.startsWith("click") })
            return
        }
        assertEquals("Collected existing entries should remain navigable", ExecutionStatus.SUCCEEDED, report.status)
        val rows = if (type == 508) sink.results.map { it.second } else
            sink.results.single().second.getValue("meetingInfoList").jsonArray.map { it.jsonObject }
        if (mode == "duplicate") {
            // Existing display-name set contract; not a stable-identity completeness assertion.
            assertEquals(1, rows.size)
            assertEquals(JsonPrimitive("intended-owner"), rows.single()[if (type == 508) "groupOwner" else "orgName"])
        } else if (mode in listOf("replacement", "append", "two-normal", "back-cross", "false-restored")) {
            assertEquals("Two distinct synthetic list rows must not collapse or be lost", 2, rows.size)
            assertFalse("No missing-page false result", rows.any { it["succeeded"] == JsonPrimitive(false) })
            assertEquals("Second entry must retain its own detail association", JsonPrimitive("second-owner"), rows.last()[if (type == 508) "groupOwner" else "orgName"])
        } else {
            assertEquals(1, rows.size)
            assertEquals("Detail must belong to the selected list entry", JsonPrimitive("intended-owner"), rows.single()[if (type == 508) "groupOwner" else "orgName"])
        }
    }
    @Test fun groupNormalControl() = run(508, "normal")
    @Test fun meetingNormalControl() = run(511, "normal")
    @Test fun groupOutsideNameMustNotHijack() = run(508, "outside")
    @Test fun meetingOutsideNameMustNotHijack() = run(511, "outside")
    @Test fun groupDuplicateRowsAreRefused() = run(508, "duplicate")
    @Test fun meetingDuplicateRowsAreRefused() = run(511, "duplicate")
    @Test fun groupRejectedBackCharacterization() = run(508, "back-false")
    @Test fun meetingRejectedBackCharacterization() = run(511, "back-false")
    @Test fun groupAppendPaginationControl() = run(508, "append")
    @Test fun meetingAppendPaginationControl() = run(511, "append")
    @Test fun groupTwoRowsBackControl() = run(508, "two-normal")
    @Test fun meetingTwoRowsBackControl() = run(511, "two-normal")
    @Test fun groupRejectedBackMustNotMisassociateNextRow() = run(508, "back-cross")
    @Test fun meetingRejectedBackMustNotMisassociateNextRow() = run(511, "back-cross")
    @Test fun groupOutsideActualItem() = run(508, "outside-item")
    @Test fun meetingOutsideActualItem() = run(511, "outside-item")
    @Test fun groupMissingContainer() = run(508, "missing-container")
    @Test fun meetingMissingContainer() = run(511, "missing-container")
    @Test fun groupMultipleContainers() = run(508, "multiple-containers")
    @Test fun meetingMultipleContainers() = run(511, "multiple-containers")
    @Test fun groupMissingItem() = run(508, "missing-item")
    @Test fun meetingMissingItem() = run(511, "missing-item")
    @Test fun groupAcceptedBackStillDetail() = run(508, "true-stuck")
    @Test fun meetingAcceptedBackStillDetail() = run(511, "true-stuck")
    @Test fun groupRejectedBackActuallyRestored() = run(508, "false-restored")
    @Test fun meetingRejectedBackActuallyRestored() = run(511, "false-restored")
    @Test fun groupInjectedRulesDirectNegative() = run(508, "rules-direct")
    @Test fun meetingInjectedRulesDirectNegative() = run(511, "rules-direct")
    @Test fun groupInjectedRulesRegistryNegative() = run(508, "rules-registry")
    @Test fun meetingInjectedRulesRegistryNegative() = run(511, "rules-registry")
    @Test fun groupCustomRulesPositive() = run(508, "rules-custom")
    @Test fun meetingCustomRulesPositive() = run(511, "rules-custom")
}
