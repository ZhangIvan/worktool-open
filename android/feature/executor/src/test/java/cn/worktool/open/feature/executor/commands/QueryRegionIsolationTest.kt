package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic region regressions. Assertions express expected behavior, not characterization. */
class QueryRegionIsolationTest {
    private val timeouts = StepTimeouts(awaitNodeMs=300, pollMs=100)
    private fun reader() = PaginatedListReader(WeworkScreenRules(), WeworkSelectorIds.CONTACTS_LIST_CONTAINER, WeworkSelectorIds.CONTACT_LIST_ITEM, "synthetic contacts")
    private fun container(vararg names: String) = fakeNode(resId="com.tencent.wework:id/l_8", cls=VIEW_GROUP, scrollable=true) {
        names.forEach { add(fakeNode(text=it,resId="com.tencent.wework:id/hlo")) }
    }
    private fun root(vararg nodes: FakeExecutorNode) = fakeNode(cls=VIEW_GROUP) { nodes.forEach { add(it) } }
    private fun step(reader: PaginatedListReader, root: FakeExecutorNode?): Pair<StepOutcome, FakeUiDriver> {
        val driver=FakeUiDriver().apply { if(root!=null) show(FakeScreen("page",root)) }
        return reader.pageSteps(2,"read").first().action(driver) to driver
    }
    @Test fun nullRootFailsBeforeEmptyConvergence() {
        val reader=reader(); val (out,driver)=step(reader,null)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND,(out as? StepOutcome.Failure)?.errorCode)
        assertTrue(out is StepOutcome.Failure); assertFalse(reader.converged)
        assertTrue(reader.collected.isEmpty()); assertTrue(driver.actionLog.isEmpty())
    }
    @Test fun missingContainerFailsBeforeEmptyConvergence() {
        val reader=reader(); val (out,driver)=step(reader,root())
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND,(out as? StepOutcome.Failure)?.errorCode)
        assertTrue(out is StepOutcome.Failure); assertFalse(reader.converged)
        assertTrue(reader.collected.isEmpty()); assertTrue(driver.actionLog.isEmpty())
    }
    @Test fun ambiguousEmptyContainersFailBeforeConvergence() {
        val reader=reader(); val (out,driver)=step(reader,root(container(),container()))
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED,(out as? StepOutcome.Failure)?.errorCode)
        assertTrue(out is StepOutcome.Failure); assertFalse(reader.converged)
        assertTrue(reader.collected.isEmpty()); assertTrue(driver.actionLog.isEmpty())
    }
    @Test fun ambiguousPopulatedContainersFailWithoutCollectionOrScroll() {
        val reader=reader(); val (out,driver)=step(reader,root(container("a"),container("b")))
        assertTrue(out is StepOutcome.Failure); assertTrue(reader.collected.isEmpty())
        assertTrue(driver.actionLog.isEmpty())
    }
    @Test fun validEmptyContainerSucceedsWithoutScroll() {
        val reader=reader(); val (out,driver)=step(reader,root(container()))
        assertEquals(StepOutcome.Success,out); assertTrue(reader.converged)
        assertTrue(reader.collected.isEmpty()); assertTrue(driver.actionLog.isEmpty())
    }
    @Test fun onlyScopedItemsAreCollectedAndDeduplicated() {
        val reader=reader()
        val page=root(container(" allowed ","allowed",""),fakeNode(text="outside",resId="com.tencent.wework:id/hlo"))
        val (out,_) = step(reader,page)
        assertEquals(StepOutcome.Success,out); assertEquals(listOf("allowed"),reader.collected.toList())
    }
    @Test fun scrollUsesContainerFromSameRootObservation() {
        val reader=reader(); val first=container("first"); val second=container("second")
        val base=FakeUiDriver(); var roots=0; var scrolled:UiNode?=null
        val driver=object:UiDriver by base {
            override fun currentRoot():UiNode { roots++;return if(roots==1) root(first) else root(second) }
            override fun scroll(node:UiNode,direction:ScrollDirection):Boolean {scrolled=node;return false}
        }
        assertEquals(StepOutcome.Success,reader.pageSteps(2,"read").first().action(driver))
        assertEquals(1,roots); assertSame(first,scrolled);assertEquals(listOf("first"),reader.collected.toList())
    }
    @Test fun nextPageMissingContainerFailsWithoutTreatingPartialAsComplete() {
        val reader=reader(); val driver=FakeUiDriver(); val list=container("first")
        val screen=FakeScreen("page",root(list));driver.show(screen)
        driver.onScroll(screen,list) { list.detachFromParent() }
        val steps=reader.pageSteps(3,"read")
        assertEquals(StepOutcome.Success,steps[0].action(driver))
        assertTrue(steps[1].action(driver) is StepOutcome.Failure)
        assertFalse(reader.converged)
    }
    @Test fun friend502ExcludesOutsideItem() {
        val world=FriendListWorld(friendPages=listOf(listOf("allowed")))
        world.contacts.screen.root.add(fakeNode(text="outside",resId="com.tencent.wework:id/hlo"))
        val sink=RecordingQuerySink()
        val report=CommandRunner(world.driver,world.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(listOf("allowed"),(sink.results.single().second as QueryResult.FriendList).friends)
    }
    @Test fun friend502MissingRegionFailsWithNoResult() {
        val world=FriendListWorld(friendPages=listOf(emptyList()))
        world.contacts.friendList!!.detachFromParent();val sink=RecordingQuerySink()
        val report=CommandRunner(world.driver,world.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.FAILED,report.status);assertTrue(sink.results.isEmpty())
    }
    private fun customerRun(empty:Boolean=false, missing:Boolean=false):Pair<ExecutionReport,RecordingStructuredSink> {
        val home=HomeFixture(listOf("synthetic"));val contacts=ContactsFixture(withNewFriendsEntry=false)
        val customers=MyCustomersFixture(if(empty) emptyList() else listOf("allowed"))
        contacts.screen.root.add(customers.entryNode!!)
        if(missing) customers.listContainer!!.detachFromParent()
        else customers.screen.root.add(fakeNode(text="outside",resId="com.tencent.wework:id/my_customer_item"))
        val driver=FakeUiDriver().apply {
            show(home.screen);onClick(home.screen,home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen,customers.entryNode!!) { push(customers.screen) }
            customers.listContainer?.let { onScrollResult(customers.screen,it) { customers.appendNextPage() } }
        }
        val sink=RecordingStructuredSink()
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetAllFriendInfo(),ExecutorRegistry.of(GetAllFriendInfoExecutor(sink,timeouts=timeouts)))
        return report to sink
    }
    @Test fun customer507ExcludesOutsideItem() {
        val (report,sink)=customerRun();assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals("[\"allowed\"]",sink.results.single().second["nameList"].toString())
    }
    @Test fun customer507EmptyRegionRemainsValid() {
        val (report,sink)=customerRun(empty=true);assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals("[]",sink.results.single().second["nameList"].toString())
    }
    @Test fun customer507MissingRegionFails() {
        val (report,sink)=customerRun(empty=true,missing=true);assertEquals(ExecutionStatus.FAILED,report.status);assertTrue(sink.results.isEmpty())
    }
    @Test fun group508OutsideGroupIsNotReadOrReported() {
        val home=HomeFixture(listOf("synthetic"));val contacts=ContactsFixture(withNewFriendsEntry=false,withGroupChatEntry=true)
        val groups=GroupListFixture(listOf(listOf("allowed")),itemClickable=true)
        groups.screen.root.add(fakeNode(text="outside",resId="com.tencent.wework:id/group_list_item_name",clickable=true))
        val detail=GroupDetailFixture(groupName="allowed")
        val driver=FakeUiDriver().apply {
            show(home.screen);onClick(home.screen,home.contactsTab!!) {push(contacts.screen)}
            onClick(contacts.screen,contacts.groupChatEntry!!) {push(groups.screen)}
            onScrollResult(groups.screen,groups.listContainer) { groups.appendNextPage() }
            onClick(groups.screen,groups.listContainer.children.single()) {push(detail.screen)}
        }
        val sink=RecordingStructuredSink()
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetAllGroupInfo(queryResultVersion = 1),ExecutorRegistry.of(GetAllGroupInfoExecutor(sink,timeouts=timeouts)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status);assertEquals(1,sink.results.size)
        assertEquals("\"allowed\"",sink.results.single().second["groupName"].toString())
        assertFalse(driver.actionLog.any { it.contains("outside") })
    }
    private fun meetingRun(missing:Boolean=false, decoy:Boolean=false):Pair<ExecutionReport,RecordingStructuredSink> {
        val home=HomeFixture(listOf("synthetic"));val wb=WorkbenchFixture(withCalendar=true)
        home.screen.root.children.last().add(wb.workbenchTab)
        val calendar=CalendarPageFixture(month=11,day=2,screenName="calendar")
        val meetings=CalendarMeetingFixture(emptyList(), emptyHint = true)
        if(missing) meetings.listContainer.detachFromParent()
        if(decoy) meetings.screen.root.add(fakeNode(text="outside",resId="com.tencent.wework:id/n5g",clickable=true))
        val driver=FakeUiDriver().apply {
            show(home.screen);onClick(home.screen,wb.workbenchTab) {push(wb.screen)}
            onClick(wb.screen,wb.calendarEntryGroup!!) {push(calendar.screen)}
            onClick(calendar.screen,calendar.cell("5")!!) {push(meetings.screen)}
        }
        val sink=RecordingStructuredSink()
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetMeetingInfo("2026-11-05"),ExecutorRegistry.of(GetMeetingInfoExecutor(sink,timeouts=timeouts)))
        return report to sink
    }
    @Test fun meeting511EmptyRegionSucceedsWithoutPush() {
        val (report,sink)=meetingRun();assertEquals(ExecutionStatus.SUCCEEDED,report.status);assertTrue(sink.results.isEmpty())
    }
    @Test fun meeting511MissingRegionFailsWithoutPush() {
        val (report,sink)=meetingRun(missing=true);assertEquals(ExecutionStatus.FAILED,report.status);assertTrue(sink.results.isEmpty())
    }
    @Test fun meeting511OutsideDecoyCannotConvertEmptyRegionIntoMeeting() {
        val (report,sink)=meetingRun(decoy=true);assertEquals(ExecutionStatus.SUCCEEDED,report.status);assertTrue(sink.results.isEmpty())
    }
    private fun configuredReader(item:SelectorDef) = PaginatedListReader(
        WeworkScreenRules(RuleConfig(1,listOf(item))),WeworkSelectorIds.CONTACTS_LIST_CONTAINER,
        WeworkSelectorIds.CONTACT_LIST_ITEM,"configured synthetic contacts")
    @Test fun configuredSiblingCannotEscapeContainer() {
        val reader=configuredReader(SelectorDef(WeworkSelectorIds.CONTACT_LIST_ITEM,
            MatchSpec(resourceId="com.tencent.wework:id/l_8"),listOf(ChainStep(ChainRelation.SIBLING,offset=1))))
        val (out,_) = step(reader,root(container(),fakeNode(text="outside")))
        assertEquals(StepOutcome.Success,out);assertTrue(reader.collected.isEmpty());assertTrue(reader.converged)
    }
    @Test fun configuredSiblingThenChildCannotEscapeContainer() {
        val reader=configuredReader(SelectorDef(WeworkSelectorIds.CONTACT_LIST_ITEM,
            MatchSpec(resourceId="com.tencent.wework:id/l_8"),listOf(ChainStep(ChainRelation.SIBLING,offset=1),ChainStep(ChainRelation.CHILD,index=0))))
        val (out,_) = step(reader,root(container(),root(fakeNode(text="outside-child"))))
        assertEquals(StepOutcome.Success,out);assertTrue(reader.collected.isEmpty())
    }
    @Test fun configuredInternalChildAndSiblingRemainSupported() {
        val reader=configuredReader(SelectorDef(WeworkSelectorIds.CONTACT_LIST_ITEM,
            MatchSpec(resourceId="com.tencent.wework:id/l_8"),listOf(ChainStep(ChainRelation.CHILD,index=0),ChainStep(ChainRelation.SIBLING,offset=1))))
        val (out,_) = step(reader,root(container("label","allowed"),fakeNode(text="outside")))
        assertEquals(StepOutcome.Success,out);assertEquals(listOf("allowed"),reader.collected.toList())
    }
    @Test fun configuredContainerSelfMatchUsesInclusiveRegion() {
        val reader=configuredReader(SelectorDef(WeworkSelectorIds.CONTACT_LIST_ITEM,MatchSpec(resourceId="com.tencent.wework:id/l_8")))
        val list=container();list.textValue="region-summary"
        val (out,_) = step(reader,root(list,fakeNode(text="outside")))
        assertEquals(StepOutcome.Success,out);assertEquals(listOf("region-summary"),reader.collected.toList())
    }

}
