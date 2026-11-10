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
    private class Observed(val fake: FakeUiDriver, val rejectedLabel: String? = null) : UiDriver by fake, QueryWindowDriverFactory {
        var trusted = true
        var observations = 0
        private val windows = mutableMapOf<String, Int>()
        private fun window() = windows.getOrPut(fake.current!!.name) { windows.size + 1 }
        private inner class ApiNode(val node: UiNode) : UiNode by node {
            override val packageName = "com.tencent.wework"
            override val windowId get() = window()
            override val isVisibleToUser = true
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
        }, { fake.goBack() })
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
                val calendar = FakeScreen("calendar", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "5日", clickable = true)) })
                val meetingName = if (meetingFailure == null) "synthetic-meeting" else "PRIVATE-MEETING-SENTINEL"
                val meetings = CalendarMeetingFixture(meetings = listOf(meetingName))
                val detail = MeetingDetailFixture(scheduledTime = "2026-11-05 14:00", actualTime = "", organizer = "synthetic-org", withScheduled = meetingFailure != "detail")
                d.onClick(home.screen, workbench.workbenchTab) { push(workbench.screen) }
                d.onClick(workbench.screen, workbench.calendarEntry!!) { push(calendar) }
                d.onClick(calendar, calendar.root.children.first()) { push(meetings.screen) }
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
