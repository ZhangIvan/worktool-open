package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic JVM checks: neither timing nor terminal UI evidence is device calibrated. */
class PaginationProgressTest {
    private fun reader() = PaginatedListReader(WeworkScreenRules(), WeworkSelectorIds.CONTACTS_LIST_CONTAINER, WeworkSelectorIds.CONTACT_LIST_ITEM, "synthetic")
    private fun root(vararg names: String) = fakeNode(cls=VIEW_GROUP) {
        add(fakeNode(resId="com.tencent.wework:id/l_8", cls=VIEW_GROUP, scrollable=true) {
            names.forEach { add(fakeNode(text=it, resId="com.tencent.wework:id/hlo")) }
        })
    }
    private class Driver(val pages: List<UiNode>, val accepted: Boolean=true): UiDriver by FakeUiDriver() {
        var reads=0; var scrolls=0
        val sleeps=mutableListOf<Long>()
        override fun currentRoot(): UiNode = pages[minOf(reads++,pages.lastIndex)]
        override fun scroll(node: UiNode, direction: ScrollDirection): Boolean { scrolls++; return accepted }
        override fun sleep(ms: Long) { sleeps.add(ms) }
        override fun nowMillis(): Long = 0 // A stalled clock must not create a loop.
    }
    @Test fun real502TraversesRepeatedNamesAndPreservesTrimmedObservations() {
        val w=FriendListWorld(friendPages=listOf(listOf(" same ","same"),listOf("same"),listOf("later","same")))
        val sink=RecordingQuerySink()
        val report=CommandRunner(w.driver,w.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(listOf("same", "same") + listOf("same", "same", "same") + listOf("same", "same", "same", "later", "same"),
            (sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(3,w.driver.actionLog.count { it.startsWith("scroll(") })
    }
    @Test fun repeatedNamesUseAllBudgetAndNeverPublishPartialOutput() {
        val w=FriendListWorld(friendPages=List(5) { listOf("same") })
        val sink=RecordingQuerySink()
        val report=CommandRunner(w.driver,w.gate).execute(CommandIntent.GetFriendList(maxPages=3),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertEquals("verify-converged",report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
        assertTrue(sink.results.isEmpty())
        assertEquals(3,w.driver.actionLog.count { it.startsWith("scroll(") })
    }
    @Test fun repeatedNamesCanReachExistingFalseStop() {
        val w=FriendListWorld(friendPages=List(3) { listOf("same") })
        val sink=RecordingQuerySink()
        val report=CommandRunner(w.driver,w.gate).execute(CommandIntent.GetFriendList(maxPages=3),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(List(6) { "same" },(sink.results.single().second as QueryResult.FriendList).friends)
        assertEquals(3,w.driver.actionLog.count { it.startsWith("scroll(") })
    }
    @Test fun eachStepScrollsAtMostOnceWithBoundedPacingEvenWhenClockStalls() {
        // 前进中的页（观察持续变化）逐步滚动一次+有界节拍；停滞页不再烧预算（另测）。
        val r=reader(); val d=Driver(listOf(root("a"),root("a","b"),root("a","b","c")))
        val steps=r.pageSteps(3,"scan")
        steps.take(3).forEachIndexed { i, step ->
            assertEquals(StepOutcome.Success,step.action(d))
            assertEquals(i+1,d.scrolls)
            assertEquals(i+1,d.reads)
            assertEquals(i+1,d.sleeps.size)
            assertTrue(d.sleeps.last() in 1L..250L)
            assertFalse(r.converged)
        }
        assertTrue(steps.last().action(d) is StepOutcome.Failure)
        // 本 reader 默认显示名聚合：重复观察去重（502/507 preserveRepeatedNames 另测）。
        assertEquals(listOf("a","b","c"),r.collected.toList())
    }
    @Test fun falseStopCompatibilityHasNoSleepOrFurtherActions() {
        val r=reader(); val d=Driver(listOf(root("same")),false)
        r.pageSteps(3,"scan").forEach { assertEquals(StepOutcome.Success,it.action(d)) }
        assertTrue(r.converged)
        assertEquals(1,d.scrolls); assertEquals(1,d.reads); assertTrue(d.sleeps.isEmpty())
    }
    @Test fun emptyCompatibilityStillHasNoScroll() {
        val r=reader(); val d=Driver(listOf(root()))
        r.pageSteps(3,"scan").forEach { assertEquals(StepOutcome.Success,it.action(d)) }
        assertEquals(0,d.scrolls); assertTrue(d.sleeps.isEmpty()); assertTrue(r.collected.isEmpty())
    }
    @Test fun pauseAfterAcceptedScrollPreventsNextPageActionAndOutput() {
        val w=FriendListWorld(friendPages=List(5) { listOf("same") }); val sink=RecordingQuerySink()
        var scrolls=0
        val d=object: UiDriver by w.driver {
            override fun scroll(node: UiNode,direction: ScrollDirection): Boolean {
                scrolls++; val accepted=w.driver.scroll(node,direction); w.gate.paused=true; return accepted
            }
        }
        val report=CommandRunner(d,w.gate).execute(CommandIntent.GetFriendList(),ExecutorRegistry.of(GetFriendListExecutor(sink)))
        assertEquals(ExecutionStatus.PAUSED,report.status); assertEquals(1,scrolls); assertTrue(sink.results.isEmpty())
    }
}
