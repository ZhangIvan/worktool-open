package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.*
import cn.worktool.open.feature.executor.runtime.*
import cn.worktool.open.feature.executor.risk.RiskLevel
import org.junit.Assert.*
import org.junit.Test

class QueryStopDiagnosticsTest {
    private fun reader() = PaginatedListReader(WeworkScreenRules(),WeworkSelectorIds.CONTACTS_LIST_CONTAINER,WeworkSelectorIds.CONTACT_LIST_ITEM,"private-label")
    private fun region(vararg names:String) = fakeNode(resId="com.tencent.wework:id/l_8",cls=VIEW_GROUP,scrollable=true) {
        names.forEach { add(fakeNode(text=it,resId="com.tencent.wework:id/hlo")) }
    }
    private fun root(vararg names:String) = fakeNode(cls=VIEW_GROUP) { add(region(*names)) }
    private class Driver(val pages:List<UiNode?>,val accepted:Boolean=true):UiDriver by FakeUiDriver() {
        var reads=0
        override fun currentRoot():UiNode? = pages[minOf(reads++,pages.lastIndex)]
        override fun scroll(node:UiNode,direction:ScrollDirection)=accepted
        override fun sleep(ms:Long) {}
    }
    private fun registry(plan:ExecutionPlan) = ExecutorRegistry.of(object:CommandExecutor {
        override val commandType=502
        override fun riskLevel(intent:CommandIntent)=RiskLevel.L0
        override fun buildPlan(intent:CommandIntent)=plan
    })
    private fun plan(r:PaginatedListReader,n:Int=3,steps:List<PlanStep> = r.pageSteps(n,"read")) =
        ExecutionPlan(502,RiskLevel.L0,"private-target","private-params",steps,queryStopDiagnostics=r::stopDiagnostics)
    private fun execute(r:PaginatedListReader,d:UiDriver,n:Int=3) = CommandRunner(d,FakePauseGate()).execute(CommandIntent.GetFriendList(),registry(plan(r,n)))
    private fun assertDiagnostic(report:ExecutionReport,reason:QueryStopReason,count:Int,status:ExecutionStatus) {
        assertEquals(status,report.status);assertEquals(QueryStopDiagnostics(reason,count),report.queryStopDiagnostics)
    }
    @Test fun falseAndEmptyHaveDifferentReasonsAndActualReadsDespiteSameResult() {
        val a=reader();val b=reader()
        val first=execute(a,Driver(listOf(root("private-name")),false))
        val second=execute(b,Driver(listOf(root("private-name"),root())))
        assertEquals(a.collected,b.collected);assertEquals(first.executedSteps.size,second.executedSteps.size)
        assertDiagnostic(first,QueryStopReason.SCROLL_REJECTED,1,ExecutionStatus.SUCCEEDED)
        assertDiagnostic(second,QueryStopReason.EMPTY_REGION,2,ExecutionStatus.SUCCEEDED)
        assertFalse(first.queryStopDiagnostics.toString().contains("private"))
    }
    @Test fun stalledSamePageStopsWithNoProgressAndKeepsPartialList() {
        // 契约 §三.D：滚动被接纳但页面观察未变化=无滚动进展，单独建模；
        // 诚实停止并保留已观察名单（partial），不再烧尽预算失败作废。
        // 本 reader 默认按显示名聚合（linkedSet），重复观察按既有口径去重；
        // 502/507 真实执行器 preserveRepeatedNames=true 的逐行保留另测。
        val r=reader();val d=Driver(listOf(root("same")))
        val report=execute(r,d)
        assertDiagnostic(report,QueryStopReason.NO_SCROLL_PROGRESS,2,ExecutionStatus.SUCCEEDED)
        assertEquals(listOf("same"),r.collected.toList())
        assertEquals(2,d.reads)
    }
    @Test fun nonConsecutiveRepeatedPageStopsAsRepeatedPage() {
        // 重复页：页面观察与非连续先前页一致（A→B→A），区别于无进展（A→A）。
        val r=reader();val d=Driver(listOf(root("a"),root("b"),root("a")))
        val report=execute(r,d)
        assertDiagnostic(report,QueryStopReason.REPEATED_PAGE,3,ExecutionStatus.SUCCEEDED)
        assertEquals(listOf("a","b"),r.collected.toList())
    }
    @Test fun distinctChangingPagesStillFailBudgetAndDiscard() {
        val r=reader();val d=Driver(listOf(root("a"),root("b"),root("c")))
        val report=execute(r,d)
        assertDiagnostic(report,QueryStopReason.PAGE_BUDGET_EXHAUSTED,3,ExecutionStatus.FAILED)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode);assertEquals(3,d.reads)
    }
    @Test fun emptyFirstReadIsOneObservationNotAllSkippedSteps() {
        val r=reader();val d=Driver(listOf(root()))
        val report=execute(r,d)
        assertDiagnostic(report,QueryStopReason.EMPTY_REGION,1,ExecutionStatus.SUCCEEDED)
        assertEquals(4,report.executedSteps.size);assertEquals(1,d.reads)
    }
    @Test fun missingNullAndAmbiguousContainerKeepFailureAndZeroReads() {
        val ambiguous=fakeNode(cls=VIEW_GROUP) { add(region("a"));add(region("b")) }
        for (page in listOf(null,fakeNode(cls=VIEW_GROUP),ambiguous)) {
            val report=execute(reader(),Driver(listOf(page)))
            assertDiagnostic(report,QueryStopReason.NOT_REACHED,0,ExecutionStatus.FAILED)
            assertEquals(if(page===ambiguous) ExecutorErrorCodes.VERIFY_FAILED else ExecutorErrorCodes.NODE_NOT_FOUND,report.errorCode)
        }
    }
    @Test fun containerReadExceptionDoesNotCountAnObservation() {
        val bad=object:UiNode by region("x") { override fun childAt(index:Int):UiNode? = error("private-exception") }
        val d=object:UiDriver by FakeUiDriver() { override fun currentRoot():UiNode = bad }
        assertDiagnostic(execute(reader(),d),QueryStopReason.NOT_REACHED,0,ExecutionStatus.FAILED)
    }
    @Test fun scrollExceptionCountsCompletedReadButDoesNotInventStop() {
        val d=object:UiDriver by Driver(listOf(root("x"))) {
            override fun scroll(node:UiNode,direction:ScrollDirection):Boolean = error("private-exception")
        }
        assertDiagnostic(execute(reader(),d),QueryStopReason.NOT_REACHED,1,ExecutionStatus.FAILED)
    }
    @Test fun pauseBeforeAndAfterReadAndSnapshotDoesNotChange() {
        val gate=FakePauseGate().apply { paused=true };val r=reader();val p=plan(r)
        val d=object:UiDriver by Driver(listOf(root("x"))) {
            override fun scroll(node:UiNode,direction:ScrollDirection):Boolean {gate.paused=true;return true}
        }
        val runner=CommandRunner(d,gate)
        assertDiagnostic(runner.execute(CommandIntent.GetFriendList(),registry(p)),QueryStopReason.NOT_REACHED,0,ExecutionStatus.PAUSED)
        gate.paused=false
        val report=runner.execute(CommandIntent.GetFriendList(),registry(p))
        assertDiagnostic(report,QueryStopReason.NOT_REACHED,1,ExecutionStatus.PAUSED)
        p.steps[1].action(Driver(listOf(root())))
        assertEquals(QueryStopReason.EMPTY_REGION,r.stopDiagnostics().reason)
        assertDiagnostic(report,QueryStopReason.NOT_REACHED,1,ExecutionStatus.PAUSED)
    }
    @Test fun failureAfterObservedStopRetainsObservationButFailedStatus() {
        val r=reader();val p=plan(r,steps=r.pageSteps(2,"read")+PlanStep("later","later") { StepOutcome.Failure(201001,"private-error") })
        val report=CommandRunner(Driver(listOf(root())),FakePauseGate()).execute(CommandIntent.GetFriendList(),registry(p))
        assertDiagnostic(report,QueryStopReason.EMPTY_REGION,1,ExecutionStatus.FAILED)
    }
    @Test fun dryRunNeverReadsProviderAndProviderFailureNeverOverridesOutcome() {
        var calls=0
        fun p(fail:Boolean)=ExecutionPlan(502,RiskLevel.L0,"","",listOf(PlanStep("step","") { if(fail) StepOutcome.Failure(201001,"original") else StepOutcome.Success }),queryStopDiagnostics={calls++;throw AssertionError("private-provider")})
        val runner=CommandRunner(FakeUiDriver(),FakePauseGate())
        runner.dryRun(CommandIntent.GetFriendList(),registry(p(false)));assertEquals(0,calls)
        val ok=runner.execute(CommandIntent.GetFriendList(),registry(p(false)));assertEquals(ExecutionStatus.SUCCEEDED,ok.status);assertNull(ok.queryStopDiagnostics)
        val bad=runner.execute(CommandIntent.GetFriendList(),registry(p(true)));assertEquals(201001,bad.errorCode);assertEquals("original",bad.errorReason);assertNull(bad.queryStopDiagnostics)
    }
    @Test fun real502AttemptsBuildFreshReadersAndNavigationFailureIsNotReached() {
        val sink=RecordingQuerySink();val executor=GetFriendListExecutor(sink)
        fun run(pages:List<List<String>>,clearOnSecondScroll:Boolean=false):ExecutionReport {
            val w=FriendListWorld(friendPages=pages)
            var scrolls=0
            val driver=object:UiDriver by w.driver {
                override fun scroll(node:UiNode,direction:ScrollDirection):Boolean {
                    scrolls++
                    if(clearOnSecondScroll && scrolls==2) {w.contacts.friendList!!.children.removeAll { it.text != "企业通讯录" };return true}
                    return w.driver.scroll(node,direction)
                }
            }
            return CommandRunner(driver,w.gate).execute(CommandIntent.GetFriendList(maxPages=3),ExecutorRegistry.of(executor))
        }
        val first=run(listOf(listOf("same")))
        val second=run(listOf(listOf("same"),listOf("same")),clearOnSecondScroll=true)
        assertDiagnostic(first,QueryStopReason.SCROLL_REJECTED,1,ExecutionStatus.SUCCEEDED)
        assertDiagnostic(second,QueryStopReason.EMPTY_REGION,3,ExecutionStatus.SUCCEEDED)
        assertEquals(listOf("same", "same", "same"), (sink.results.last().second as QueryResult.FriendList).friends)
        assertDiagnostic(first,QueryStopReason.SCROLL_REJECTED,1,ExecutionStatus.SUCCEEDED)
        val failed=CommandRunner(FakeUiDriver(),FakePauseGate()).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(executor))
        assertDiagnostic(failed,QueryStopReason.NOT_REACHED,0,ExecutionStatus.FAILED)
    }
    @Test fun real507PublishesUnchangedPayloadAndLocalDiagnostics() {
        val home=HomeFixture(listOf("synthetic"));val contacts=ContactsFixture(withNewFriendsEntry=false)
        val customers=MyCustomersFixture(listOf("private-name"));contacts.screen.root.add(customers.entryNode!!)
        val driver=FakeUiDriver().apply {
            show(home.screen);onClick(home.screen,home.contactsTab!!) {push(contacts.screen)}
            onClick(contacts.screen,customers.entryNode!!) {push(customers.screen)}
            onScrollResult(customers.screen,customers.listContainer!!) {false}
        }
        val sink=RecordingStructuredSink()
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetAllFriendInfo(),ExecutorRegistry.of(GetAllFriendInfoExecutor(sink)))
        assertDiagnostic(report,QueryStopReason.SCROLL_REJECTED,1,ExecutionStatus.SUCCEEDED)
        assertEquals(setOf("nameList"),sink.results.single().second.keys)
        assertEquals("[\"private-name\"]",sink.results.single().second["nameList"].toString())
    }
    @Test fun invalidCountsAreDroppedWithoutChangingBusinessResult() {
        for(count in listOf(-1,2,Int.MAX_VALUE)) {
            val p=ExecutionPlan(502,RiskLevel.L0,"","",listOf(PlanStep("one","") {StepOutcome.Success}),
                queryStopDiagnostics={QueryStopDiagnostics(QueryStopReason.EMPTY_REGION,count)})
            val result=CommandRunner(FakeUiDriver(),FakePauseGate()).execute(CommandIntent.GetFriendList(),registry(p))
            assertEquals(ExecutionStatus.SUCCEEDED,result.status);assertNull(result.queryStopDiagnostics)
        }
    }
    @Test fun stoppedObservationCanStillPauseBeforeRemainingSteps() {
        val gate=FakePauseGate();val r=reader()
        val d=object:UiDriver by Driver(listOf(root("x"))) {
            override fun scroll(node:UiNode,direction:ScrollDirection):Boolean {gate.paused=true;return false}
        }
        val report=CommandRunner(d,gate).execute(CommandIntent.GetFriendList(),registry(plan(r)))
        assertDiagnostic(report,QueryStopReason.SCROLL_REJECTED,1,ExecutionStatus.PAUSED)
    }
    @Test fun guardFailureAfterReadPreservesObservationAndClosesScope() {
        var valid=true;val r=reader();val root=root()
        val base=FakeUiDriver();lateinit var guard:QueryWindowGuard
        val driver=object:UiDriver by base,QueryWindowDriverFactory {
            override fun openQueryWindowDriver():QueryWindowGuard = QueryWindowGuard(base,{if(valid) QueryWindowObservation(root,1) else null},{false}).also {guard=it}
        }
        val read=r.pageSteps(3,"read").first()
        val p=plan(r,steps=listOf(PlanStep("read","") { d->read.action(d).also {valid=false} }))
        val report=CommandRunner(driver,FakePauseGate()).execute(CommandIntent.GetFriendList(),registry(p))
        assertDiagnostic(report,QueryStopReason.EMPTY_REGION,1,ExecutionStatus.FAILED)
        assertEquals(ExecutorErrorCodes.STEP_ERROR,report.errorCode)
        assertTrue(runCatching {guard.currentRoot()}.isFailure)
    }
    @Test fun unrelated506508511DoNotAttachPaginationDiagnostics() {
        val registry=ExecutorRegistry.defaultFullBatch(testBindings())
        for(intent in listOf(CommandIntent.GetCorpList(),CommandIntent.GetAllGroupInfo(queryResultVersion = 1),CommandIntent.GetMeetingInfo("2026-11-05"))) {
            assertNull(registry.executorFor(intent.commandType)!!.buildPlan(intent).queryStopDiagnostics)
        }
    }

}
