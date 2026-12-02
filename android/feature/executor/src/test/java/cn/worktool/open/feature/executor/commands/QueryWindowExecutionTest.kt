package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Actual six executors/defaultFullBatch/runner/guard, with explicit synthetic window and UI APIs. */
class QueryWindowExecutionTest {
    @Test fun actualRunnerPreservesRefusalInventoryWithoutActionOrBody() {
        val fake=FakeUiDriver();var actions=0;var reads=0
        fake.onAfterAction={actions++}
        val inventory=QueryWindowInventory.summarize(2,listOf(
            WindowInventoryEntry(true,true,false,true),WindowInventoryEntry(true,false,true,false)),ActiveWindowOwner.TARGET)
        val driver=object:UiDriver by fake,QueryWindowDriverFactory {
            override fun openQueryWindowDriver()=QueryWindowGuard(fake,{
                reads++;throw QueryWindowRejected(QueryWindowRejection.MULTIPLE_FOREGROUND_WINDOWS,inventory)
            },{error("must not navigate")})
        }
        val raw=RecordingQuerySink();val structured=RecordingStructuredSink()
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetMyInfo(),
            ExecutorRegistry.defaultFullBatch(testBindings(querySink=raw,structured=structured)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertTrue(report.errorReason!!.contains("MULTIPLE_FOREGROUND_WINDOWS"))
        assertTrue(report.errorReason!!.contains(inventory.diagnostic()))
        assertEquals(1,reads);assertEquals(0,actions)
        assertTrue(raw.results.isEmpty());assertTrue(structured.results.isEmpty())
    }
    @Test fun actualRunnerReportsWindowContextRefusalWithoutSensitiveDetailsOrSideEffects() {
        for (reason in listOf(QueryWindowRejection.WINDOW_CONTEXT_CHANGED, QueryWindowRejection.WINDOW_OBSERVATION_BUDGET)) {
            for (initiallyTrusted in listOf(false, true)) {
                val fake = FakeUiDriver()
                var observations = 0
                var actions = 0
                fake.onAfterAction = { actions++ }
                val driver = object : UiDriver by fake, QueryWindowDriverFactory {
                    override fun openQueryWindowDriver() = QueryWindowGuard(fake, {
                        observations++
                        if (initiallyTrusted && observations == 1) {
                            QueryWindowObservation(fakeNode(cls = VIEW_GROUP), 7)
                        } else {
                            throw QueryWindowRejected(reason).apply {
                                initCause(IllegalStateException("private.package at [101,202,303,404]"))
                            }
                        }
                    }, { error("must not navigate") })
                }
                val raw = RecordingQuerySink()
                val structured = RecordingStructuredSink()
                val report = CommandRunner(driver, FakePauseGate()).execute(CommandIntent.GetMyInfo(),
                    ExecutorRegistry.defaultFullBatch(testBindings(querySink = raw, structured = structured)))
                assertEquals(ExecutionStatus.FAILED, report.status)
                val expectedCode = if (initiallyTrusted) ExecutorErrorCodes.STEP_ERROR
                    else ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED
                assertEquals(expectedCode, report.errorCode)
                assertTrue(report.errorReason.orEmpty().contains(reason.name))
                assertFalse(report.errorReason.orEmpty().contains("private.package"))
                assertFalse(report.errorReason.orEmpty().contains("101,202"))
                assertEquals(if (initiallyTrusted) 2 else 1, observations)
                assertEquals(0, actions)
                assertTrue(raw.results.isEmpty())
                assertTrue(structured.results.isEmpty())
            }
        }
    }

    private class Observed(val fake: FakeUiDriver, val rejectedLabel: String? = null) : UiDriver by fake, QueryWindowDriverFactory {
        var trusted = true
        var observations = 0
        var afterBack: () -> Unit = {}
        private val windows = mutableMapOf<String, Int>()
        private fun window() = windows.getOrPut(fake.current!!.name) { windows.size + 1 }
        private inner class ApiNode(val node: UiNode) : UiNode by node {
            override val packageName = "com.tencent.wework"
            override val windowId get() = window()
            // 底层节点显式给了可见性就沿用（511 的 ViewPager 离屏页 visible=false），否则按可见处理以通过守卫动作检查
            override val isVisibleToUser: Boolean? get() = node.isVisibleToUser ?: true
            override val isEnabled = true
            override fun childAt(index: Int) = node.childAt(index)?.let(::ApiNode)
            override val parent get() = node.parent?.let(::ApiNode)
            override fun performAction(action: Int, textArgument: String?): Boolean = when (action) {
                NodeAction.CLICK -> if (rejectedLabel != null && node.text == rejectedLabel) false else fake.click(node)
                NodeAction.SET_TEXT -> fake.inputText(node, textArgument.orEmpty())
                NodeAction.SCROLL_FORWARD -> fake.scroll(node, ScrollDirection.FORWARD)
                NodeAction.SCROLL_BACKWARD -> fake.scroll(node, ScrollDirection.BACKWARD)
                else -> false
            }
        }
        override fun openQueryWindowDriver() = QueryWindowGuard(fake, {
            observations++
            if (!trusted) null else fake.currentRoot()?.let { QueryWindowObservation(ApiNode(it), window()) }
        }, { fake.goBack().also { afterBack() } })
    }

    private fun world(type: Int, meetingFailure: String? = null): Pair<FakeUiDriver, CommandIntent> {
        if (type == 502) return FriendListWorld(friendPages = listOf(listOf("synthetic-a"))).driver to CommandIntent.GetFriendList()
        val home = HomeFixture(conversations = listOf("synthetic-home"))
        val d = FakeUiDriver().apply { show(home.screen) }
        when (type) {
            503 -> {
                val me = MePageFixture(); home.screen.root.children.last().add(me.meTab)
                d.onClick(home.screen, me.meTab) { push(me.screen) }
                return d to CommandIntent.GetMyInfo()
            }
            506 -> {
                val drawer = CorpDrawerFixture(listOf("synthetic-corp"), "synthetic-corp")
                val section = fakeNode(cls = VIEW_GROUP) {
                    add(fakeNode(text = "我的企业"))
                    add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView") {
                        drawer.corpNodes.values.forEach { add(it) }
                    })
                }
                drawer.drawerScreen.root.children.clear(); drawer.drawerScreen.root.add(section)
                home.screen.root.add(drawer.drawerEntry!!)
                d.onClick(home.screen, drawer.drawerEntry!!) { push(drawer.drawerScreen) }
                return d to CommandIntent.GetCorpList()
            }
            507, 508 -> {
                val contacts = ContactsFixture(withNewFriendsEntry = false, withGroupChatEntry = true)
                d.onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
                if (type == 507) {
                    val customers = MyCustomersFixture(names = listOf("synthetic-a"), pages = listOf(listOf("synthetic-a")))
                    contacts.screen.root.add(customers.entryNode!!)
                    d.onClick(contacts.screen, customers.entryNode!!) { push(customers.screen) }
                    d.onScrollResult(customers.screen, customers.listContainer!!) { customers.appendNextPage() }
                    return d to CommandIntent.GetAllFriendInfo()
                }
                val names = listOf("synthetic-a", "synthetic-b")
                val list = GroupListFixture(pages = listOf(names), itemClickable = true)
                d.onClick(contacts.screen, contacts.groupChatEntry!!) { push(list.screen) }
                d.onScrollResult(list.screen, list.listContainer) { list.appendNextPage() }
                names.forEach { name ->
                    val detail = GroupDetailFixture(groupName = name, owner = "synthetic-owner", announcement = "synthetic", members = listOf("synthetic-member"))
                    d.onClick(list.screen, list.listContainer.children.first { it.text == name }) { push(detail.screen) }
                }
                return d to CommandIntent.GetAllGroupInfo(queryResultVersion = 1)
            }
            511 -> {
                val workbench = WorkbenchFixture(withCalendar = true)
                home.screen.root.children.last().add(workbench.workbenchTab)
                val calendar = CalendarPageFixture(month = 11, day = 2, screenName = "calendar")
                val meetingName = if (meetingFailure == null) "synthetic-meeting" else "PRIVATE-MEETING-SENTINEL"
                val meetings = CalendarMeetingFixture(meetings = listOf(meetingName))
                val detail = MeetingDetailFixture(scheduledTime = "2026-11-05 14:00", actualTime = "", organizer = "synthetic-org", withScheduled = meetingFailure != "detail")
                d.onClick(home.screen, workbench.workbenchTab) { push(workbench.screen) }
                d.onClick(workbench.screen, workbench.calendarEntryGroup!!) { push(calendar.screen) }
                d.onClick(calendar.screen, calendar.cell("5")!!) { push(meetings.screen) }
                d.onScrollResult(meetings.screen, meetings.listContainer) {
                    val moved = meetings.appendNextMeetingPage()
                    if (meetingFailure == "missing") meetings.listContainer.children.clear()
                    moved
                }
                d.onClick(meetings.screen, meetings.meetingNodes.getValue(meetingName)) { push(detail.screen) }
                return d to CommandIntent.GetMeetingInfo("2026-11-05")
            }
            else -> error("unsupported synthetic case")
        }
    }

    private fun pagedGroups(pages:List<List<String>>, drift:Boolean=false, returnMode:String="normal", bindDetails:Boolean=true, expectedForwardScrolls:Int?=null):Pair<cn.worktool.open.feature.executor.runtime.ExecutionReport,RecordingStructuredSink> {
        val home=HomeFixture(listOf("synthetic-home"))
        val contacts=ContactsFixture(withNewFriendsEntry=false,withGroupChatEntry=true)
        val list=GroupListFixture(listOf(pages.first()),itemClickable=true)
        val fake=FakeUiDriver();var page=0
        fun bindPage() { if(!bindDetails)return
            list.listContainer.children.forEach { item ->
            val detail=GroupDetailFixture(groupName=item.text!!,owner="owner-page-$page")
            fake.onClick(list.screen,item) { push(detail.screen) }
        } }
        fake.show(home.screen)
        fake.onClick(home.screen,home.contactsTab!!) { push(contacts.screen) }
        fake.onClick(contacts.screen,contacts.groupChatEntry!!) { push(list.screen) }
        bindPage()
        fake.onScrollResult(list.screen,list.listContainer) {
            if(page+1>=pages.size) false else {
                page++;list.listContainer.children.toList().forEach { it.detachFromParent() }
                pages[page].forEach { list.listContainer.add(fakeNode(text=it,resId="com.tencent.wework:id/group_list_item_name",cls=TEXT_VIEW,clickable=true)) }
                bindPage();true
            }
        }
        val observed=Observed(fake)
        if(drift)observed.afterBack={ list.listContainer.add(fakeNode(text="unexpected",resId="com.tencent.wework:id/group_list_item_name",cls=TEXT_VIEW,clickable=true)) }
        if(returnMode!="normal")observed.afterBack={
            val existing=list.listContainer.children.toList()
            existing.forEach { it.detachFromParent() }
            val restored=if(returnMode=="reorder")existing.reversed() else existing.map {
                fakeNode(text=it.text,resId=it.viewIdResourceName,cls=it.className!!,clickable=it.isClickable)
            }
            restored.forEach { list.listContainer.add(it) };bindPage()
        }
        val sink=RecordingStructuredSink()
        val report=CommandRunner(observed,FakePauseGate()).execute(CommandIntent.GetAllGroupInfo(1),ExecutorRegistry.defaultFullBatch(testBindings(structured=sink)))
        assertTrue("no hidden Back retry",fake.actionLog.count { it=="back" } <= sink.results.count { it.second["succeeded"] == null })
        expectedForwardScrolls?.let { expected ->
            assertEquals(expected,fake.actionLog.count { it.startsWith("scroll(") && it.endsWith("FORWARD)") })
        }
        return report to sink
    }
    @Test fun groupTotalObservationBudgetStopsDistinctAndRepeatedTwentyFirstPageWithoutIllegalIndex() {
        val firstTwenty=(0 until 20).map { page -> List(500){"duplicate-page-$page"} }
        for(pages in listOf(firstTwenty,firstTwenty+listOf(List(500){"duplicate-page-20"}),firstTwenty+listOf(firstTwenty.last()))) {
            val (report,sink)=pagedGroups(pages,bindDetails=false,expectedForwardScrolls=19)
            assertEquals(ExecutionStatus.FAILED,report.status)
            assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
            assertEquals(10000,sink.results.size)
            assertEquals((0 until 10000).toList(),sink.results.map { it.second["resultItemIndex"].toString().toInt() })
            assertTrue(sink.results.all { it.second["succeeded"].toString()=="false" })
        }
    }
    @Test fun groupReturnCloneObjectsWithSameObservablePageAreAcceptedWithoutIdentityClaim() {
        val (report,sink)=pagedGroups(listOf(listOf("first","second")),returnMode="clone")
        assertEquals(ExecutionStatus.SUCCEEDED,report.status);assertEquals(2,sink.results.size)
    }
    @Test fun groupReturnSameNameSetWithChangedOrderIsRejected() {
        val (report,sink)=pagedGroups(listOf(listOf("first","second")),returnMode="reorder")
        assertEquals(ExecutionStatus.FAILED,report.status);assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
        assertEquals(1,sink.results.size)
    }
    @Test fun groupSignatureRejectsHugeFieldAndTotalCharactersBeforeAnyDetailOutput() {
        for(names in listOf(listOf("x".repeat(8193)),(1..300).map { "group-$it-"+"x".repeat(1000) })) {
            val (report,sink)=pagedGroups(listOf(names))
            assertEquals(ExecutionStatus.FAILED,report.status);assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
            assertTrue(sink.results.isEmpty())
        }
    }
    @Test fun groupNonemptyPageFollowedByEmptyRegionNeverBecomesSuccessfulCompletion() {
        val (report,sink)=pagedGroups(listOf(listOf("first"),emptyList()))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
        assertEquals(1,sink.results.size)
    }
    @Test fun groupReplacementPagesAreReadInPlaceBeforeOldPageDisappears() {
        val (report,sink)=pagedGroups(listOf(listOf("first"),listOf("second")))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(listOf("first","second"),sink.results.map { it.second["groupName"].toString().trim('"') })
        assertEquals(listOf("owner-page-0","owner-page-1"),sink.results.map { it.second["groupOwner"].toString().trim('"') })
        assertEquals(listOf("0","1"),sink.results.map { it.second["resultItemIndex"].toString() })
    }
    @Test fun groupDuplicateNamesWithinPageAndAcrossReplacementPagesAreNotChosenAgain() {
        val (samePage,duplicates)=pagedGroups(listOf(listOf("same","same")))
        assertEquals(ExecutionStatus.FAILED,samePage.status);assertEquals(2,duplicates.results.size)
        assertTrue(duplicates.results.all { it.second["succeeded"].toString()=="false" })
        val (crossPage,observed)=pagedGroups(listOf(listOf("same"),listOf("same","new")))
        assertEquals(ExecutionStatus.FAILED,crossPage.status);assertEquals(3,observed.results.size)
        assertEquals("false",observed.results[1].second["succeeded"].toString())
        assertEquals("\"owner-page-1\"",observed.results.last().second["groupOwner"].toString())
    }
    @Test fun groupReturnListDriftStopsBeforeChoosingNextVisibleName() {
        val (report,sink)=pagedGroups(listOf(listOf("first","second")),drift=true)
        assertEquals(ExecutionStatus.FAILED,report.status);assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
        assertEquals(1,sink.results.size);assertEquals("\"first\"",sink.results.single().second["groupName"].toString())
    }
    @Test fun groupIdenticalPageAfterAcceptedScrollDoesNotProveAdvanceOrLastPage() {
        val (report,sink)=pagedGroups(listOf(listOf("same"),listOf("same")))
        assertEquals(ExecutionStatus.FAILED,report.status);assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
        assertEquals(2,sink.results.size);assertEquals("false",sink.results.last().second["succeeded"].toString())
    }

    @Test fun group508ProductionRunnerSpacesEveryActionIncludingScrollAndBack() {
        val (fake,intent)=world(508)
        val actionTimes=mutableListOf<Long>()
        fake.onAfterAction={ actionTimes+=fake.nowMillis() }
        val report=CommandRunner(Observed(fake),FakePauseGate()).execute(intent,
            ExecutorRegistry.defaultFullBatch(testBindings(structured=RecordingStructuredSink())))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertTrue(actionTimes.size>=6)
        assertTrue(actionTimes.zipWithNext().all { (before,after)->after-before>=800L })
        assertEquals(2,fake.actionLog.count { it=="back" }) // exactly one Back per read group
    }

    @Test fun allSixActualExecutorsCompleteThroughWindowGuard() {
        for (type in listOf(502, 503, 506, 507, 508, 511)) {
            val (fake, intent) = world(type); val observed = Observed(fake)
            val raw = RecordingQuerySink(); val structured = RecordingStructuredSink()
            val report = CommandRunner(observed, FakePauseGate()).execute(intent,
                ExecutorRegistry.defaultFullBatch(testBindings(querySink = raw, structured = structured)))
            assertEquals("type=$type step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
            assertEquals(if (type == 508) 2 else 1, raw.results.size + structured.results.size)
            assertTrue(observed.observations > 0)
            assertTrue("Synthetic observation count is bounded, not an Android timing claim", observed.observations < 50000)
        }
    }

    @Test fun allSixStopAfterFirstActionLosesTrustedWindow() {
        for (type in listOf(502, 503, 506, 507, 508, 511)) {
            val (fake, intent) = world(type); val observed = Observed(fake)
            var actions = 0; fake.onAfterAction = { actions++; observed.trusted = false }
            val raw = RecordingQuerySink(); val structured = RecordingStructuredSink()
            val report = CommandRunner(observed, FakePauseGate()).execute(intent,
                ExecutorRegistry.defaultFullBatch(testBindings(querySink = raw, structured = structured)))
            assertEquals("type=$type", ExecutionStatus.FAILED, report.status)
            assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
            assertEquals(1, actions); assertTrue(raw.results.isEmpty()); assertTrue(structured.results.isEmpty())
        }
    }

    @Test fun groupImmediateResultIsNotRetractedButLaterWorkStops() {
        val (fake, intent) = world(508); val observed = Observed(fake)
        val structured = RecordingStructuredSink()
        // The existing 508 contract publishes each group before its back action.
        fake.onAfterAction = { if (structured.results.isNotEmpty()) observed.trusted = false }
        val report = CommandRunner(observed, FakePauseGate()).execute(intent,
            ExecutorRegistry.defaultFullBatch(testBindings(structured = structured)))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(1, structured.results.size)
        assertEquals("synthetic-a", structured.results.single().second["groupName"].toString().trim('"'))
    }
    private fun assertMeetingFailureRedacted(mode: String) {
        val (fake, intent) = world(511, mode)
        val observed = Observed(fake, if (mode == "click") "PRIVATE-MEETING-SENTINEL" else null)
        val sink = RecordingStructuredSink()
        val report = CommandRunner(observed, FakePauseGate()).execute(intent,
            ExecutorRegistry.defaultFullBatch(testBindings(structured = sink)))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("read-meeting-details", report.errorStepId)
        assertEquals(if (mode == "click") ExecutorErrorCodes.ACTION_REJECTED else ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertTrue(sink.results.isEmpty())
        assertFalse("Meeting title must not enter failure reason", report.errorReason!!.contains("PRIVATE-MEETING-SENTINEL"))
    }
    @Test fun meetingMissingFailureIsRedacted() = assertMeetingFailureRedacted("missing")
    @Test fun meetingClickFailureIsRedacted() = assertMeetingFailureRedacted("click")
    @Test fun meetingDetailFailureIsRedacted() = assertMeetingFailureRedacted("detail")

}
