package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic UI/window APIs exercise the real defaultFullBatch -> 502 -> runner path. */
class FriendListEntryNavigationTest {
    private class Observed(val fake: FakeUiDriver) : UiDriver by fake, QueryWindowDriverFactory {
        var trusted = true
        var allowBack = true
        var deferBack = false
        var backAttempts = 0
        var fixedWindow = false
        var frozenClock = false
        var sleepCalls = 0
        var onSleep: (() -> Unit)? = null
        private val windows = mutableMapOf<String, Int>()
        private fun window() = if (fixedWindow) 1 else windows.getOrPut(fake.current!!.name) { windows.size + 1 }
        override fun nowMillis() = if (frozenClock) 0L else fake.nowMillis()
        override fun sleep(ms: Long) {
            // 守卫的导航落定（QueryWindowGuard.NAVIGATION_SETTLE_MS）不是 502 协议自己的睡眠，不计入 sleepCalls
            if (ms == QueryWindowGuard.NAVIGATION_SETTLE_MS) return // 既不计数也不记日志：它不是 502 协议的动作
            sleepCalls++
            if (frozenClock) fake.actionLog += "sleep($ms)" else fake.sleep(ms)
            onSleep?.invoke()
        }
        private inner class ApiNode(val node: UiNode) : UiNode by node {
            override val packageName = "com.tencent.wework"
            override val windowId get() = window()
            override val isVisibleToUser = true
            override val isEnabled = true
            override fun childAt(index: Int) = node.childAt(index)?.let(::ApiNode)
            override val parent get() = node.parent?.let(::ApiNode)
            override fun performAction(action: Int, textArgument: String?): Boolean = when (action) {
                NodeAction.CLICK -> fake.click(node)
                NodeAction.SCROLL_FORWARD -> fake.scroll(node, ScrollDirection.FORWARD)
                NodeAction.SCROLL_BACKWARD -> fake.scroll(node, ScrollDirection.BACKWARD)
                else -> error("Unexpected query action")
            }
        }
        override fun openQueryWindowDriver() = QueryWindowGuard(this, {
            if (!trusted) null else fake.currentRoot()?.let { QueryWindowObservation(ApiNode(it), window()) }
        }, {
            backAttempts++
            when {
                !allowBack -> false
                deferBack -> { fake.actionLog += "back"; true } // Accepted, completion is separate.
                else -> fake.goBack()
            }
        })
    }

    private class Scenario(depth: Int = 0, friendPages: List<List<String>> = listOf(listOf("synthetic-contact"))) {
        val world = FriendListWorld(friendPages = friendPages)
        val observed = Observed(world.driver)
        val sink = RecordingQuerySink()
        var rules: WeworkScreenRules? = null
        val intent = CommandIntent.GetFriendList()
        init { nested(depth) }
        fun nested(count: Int) {
            repeat(count) { n -> world.driver.push(FakeScreen("synthetic-detail-$n", fakeNode(cls = VIEW_GROUP))) }
        }
        fun registry() = ExecutorRegistry.defaultFullBatch(testBindings(querySink = sink), rules)
        fun run(caseName: String, driver: UiDriver = observed, gate: PauseManager = world.gate): ExecutionReport {
            val report = CommandRunner(driver, gate).execute(intent, registry())
            val errorStep = report.errorStepId?.let { "\"$it\"" } ?: "null"
            val remaining = report.skippedStepIds.joinToString(",", "[", "]") { "\"$it\"" }
            println("FRIEND_ENTRY_RESULT {\"case\":\"$caseName\",\"status\":\"${report.status}\"," +
                "\"errorCode\":${report.errorCode},\"errorStepId\":$errorStep," +
                "\"guardBackAttempts\":${observed.backAttempts},\"sleepCalls\":${observed.sleepCalls}," +
                "\"fakeTimeMs\":${observed.nowMillis()},\"queryResults\":${sink.results.size}," +
                "\"remainingStepIds\":$remaining}")
            return report
        }
        fun assertNoQueryActions() {
            assertTrue(sink.results.isEmpty())
            assertTrue(world.driver.actionLog.none { it.startsWith("click(") || it.startsWith("scroll(") || it.startsWith("input(") })
        }
        fun assertSuccess(report: ExecutionReport, backs: Int) {
            assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
            assertEquals(backs, observed.backAttempts)
            assertEquals(listOf("synthetic-contact"), (sink.results.single().second as QueryResult.FriendList).friends)
            assertEquals("emit-result", report.executedSteps.last().id)
        }
        fun assertTimedOut(report: ExecutionReport, backs: Int = 1) {
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(ExecutorErrorCodes.STEP_TIMEOUT, report.errorCode)
            assertEquals("await-contacts-tab", report.errorStepId)
            assertEquals(backs, observed.backAttempts)
            assertEquals(25, observed.sleepCalls)
            assertEquals("pace-after-back", report.skippedStepIds.first())
            assertNoQueryActions()
        }
    }

    private fun nestedContacts(s: Scenario, depth: Int = 2, wide: Boolean = false): FakeExecutorNode {
        val old = s.world.home.contactsTab!!
        val host = old.parent as FakeExecutorNode
        old.detachFromParent()
        var child = FakeExecutorNode(initialText = "通讯录", cls = TEXT_VIEW,
            bounds = NodeRect(864, 2300, 1080, 2337))
        repeat(depth) { level ->
            child = FakeExecutorNode(cls = "android.widget.RelativeLayout", isClickable = level == depth - 1,
                bounds = NodeRect(if (wide && level == depth - 1) 0 else 864, 2202, 1080, 2356)).add(child)
        }
        host.add(child)
        return child
    }

    @Test fun calibratedGrandparentIsClickedOnceWithoutProbingLabel() {
        val s = Scenario(1)
        val control = nestedContacts(s)
        s.world.driver.onClick(s.world.home.screen, control) { push(s.world.contacts.screen) }
        s.assertSuccess(s.run("calibrated-grandparent"), 1)
        assertEquals(1, s.world.driver.actionLog.count { it.startsWith("click(") })
        assertEquals(2, s.observed.sleepCalls) // after Back and after the one accepted click
    }

    @Test fun uncalibratedAncestorCannotBroadenNavigationScope() {
        for ((depth, wide) in listOf(3 to false, 2 to true)) {
            val s = Scenario(); nestedContacts(s, depth, wide)
            val result = s.run("uncalibrated-ancestor-$depth-$wide")
            assertEquals(ExecutionStatus.FAILED, result.status)
            assertEquals("open-contacts-tab", result.errorStepId)
            s.assertNoQueryActions()
        }
    }

    @Test fun rejectedAncestorClickIsNotRetried() {
        val s = Scenario(); val control = nestedContacts(s)
        s.world.driver.onClick(s.world.home.screen, control) { /* no transition */ }
        s.world.driver.onAfterAction = { s.observed.trusted = false }
        val result = s.run("ancestor-window-loss")
        assertEquals(ExecutionStatus.FAILED, result.status)
        assertEquals(1, s.world.driver.actionLog.count { it.startsWith("click(") })
        assertTrue(s.sink.results.isEmpty())
    }

    @Test fun chatStartReturnsHomeThroughRealRegistryAndRunner() {
        val s = Scenario(); s.world.driver.push(ChatFixture("synthetic-chat").screen)
        s.assertSuccess(s.run("chat-start"), 1)
    }

    @Test fun guardedBackContactsClickAndConsecutiveScrollsArePaced() {
        val s = Scenario(1, listOf(listOf("first"), listOf("second"), listOf("last")))
        val actions = mutableListOf<Pair<String, Long>>()
        s.world.driver.onAfterAction = {
            actions += s.world.driver.actionLog.last().substringBefore('(') to s.observed.nowMillis()
        }

        val report = s.run("paced-actions")

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, s.observed.backAttempts)
        assertEquals(listOf("back", "click", "scroll", "scroll", "scroll"), actions.map { it.first })
        actions.zipWithNext().forEach { (before, after) ->
            val elapsed = after.second - before.second
            assertTrue("${before.first} to ${after.first}: ${elapsed}ms", elapsed in 800L..850L)
        }
        assertEquals(listOf("first", "first", "second", "first", "second", "last"),
            (s.sink.results.single().second as QueryResult.FriendList).friends)
    }

    @Test fun interruptedPacingStopsBeforeTheNextActionAndDoesNotPublish() {
        val waits = listOf("pace-after-back", "pace-after-contacts-tab", "collect-page-1")
        waits.forEachIndexed { index, step ->
            val s = Scenario(1, listOf(listOf("first"), listOf("last")))
            s.observed.onSleep = {
                if (s.observed.sleepCalls == index + 1) Thread.currentThread().interrupt()
            }

            val report = try {
                s.run("interrupt-$step")
            } finally {
                Thread.interrupted()
            }

            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(step, report.errorStepId)
            assertEquals(1, s.observed.backAttempts)
            assertEquals(listOf("back", "click", "scroll").take(index + 1),
                s.world.driver.actionLog.filterNot { it.startsWith("sleep(") }.map { it.substringBefore('(') })
            assertTrue(s.sink.results.isEmpty())
        }
    }

    @Test fun existingMarkerNeedsNoBackWithOrWithoutGuard() {
        for (guarded in listOf(false, true)) {
            val s = Scenario()
            s.assertSuccess(s.run("existing-marker:$guarded", if (guarded) s.observed else s.world.driver), 0)
            assertFalse(s.world.driver.actionLog.contains("back"))
            assertEquals(if (guarded) 1 else 0, s.observed.sleepCalls)
        }
    }

    @Test fun deeperDetailIsRefusedAfterOneBackWithoutQueryOutput() {
        val s = Scenario(3)
        s.assertTimedOut(s.run("deep-detail"))
        assertEquals(5000L, s.observed.nowMillis())
    }

    @Test fun delayedSameWindowMarkerCanCompleteAfterOneBack() {
        val s = Scenario(1)
        s.observed.deferBack = true; s.observed.fixedWindow = true
        s.observed.onSleep = { if (s.observed.sleepCalls == 2) s.world.driver.pop() }
        s.assertSuccess(s.run("delayed-same-window"), 1)
        assertEquals(4, s.observed.sleepCalls)
    }

    @Test fun acceptedBackWithPersistentOldRootNeverSubmitsAnotherBack() {
        val s = Scenario(1); s.observed.deferBack = true
        s.assertTimedOut(s.run("accepted-persistent-old-root"))
        assertEquals(5000L, s.observed.nowMillis())
    }

    @Test fun frozenClockStillBoundsReadOnlyWaitWithoutSecondBack() {
        val s = Scenario(1); s.observed.deferBack = true; s.observed.frozenClock = true
        s.assertTimedOut(s.run("frozen-clock"))
        assertEquals(0L, s.observed.nowMillis())
    }

    @Test fun unguardedChatKeepsLegacyFailureWithoutAnyBack() {
        val s = Scenario(); s.world.driver.push(ChatFixture("synthetic-chat").screen)
        val report = s.run("unguarded-chat", s.world.driver)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-contacts-tab", report.errorStepId)
        assertTrue(s.world.driver.actionLog.isEmpty()); s.assertNoQueryActions()
    }

    @Test fun rejectedBackIsNotRetriedOrWaitedOn() {
        val s = Scenario(2); s.observed.allowBack = false
        val report = s.run("rejected-back")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("return-home-once", report.errorStepId)
        assertEquals(1, s.observed.backAttempts); assertEquals(0, s.observed.sleepCalls)
        s.assertNoQueryActions()
    }

    @Test fun initialRejectedWindowObservationStopsBeforeAnyAction() {
        // These labels exercise the null-observation contract, not real Android metadata.
        for (reason in listOf("foreign", "ambiguous", "missing-root")) {
            val s = Scenario(2); s.observed.trusted = false
            val report = s.run("initial-rejected:$reason")
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals("ensure-target-foreground", report.errorStepId)
            assertEquals(0, s.observed.backAttempts)
            assertTrue(s.world.driver.actionLog.isEmpty()); s.assertNoQueryActions()
        }
    }

    @Test fun windowLossAfterBackStopsWithoutFurtherBackOrOutput() {
        val s = Scenario(3); s.world.driver.onAfterAction = { s.observed.trusted = false }
        val report = s.run("post-back-window-loss")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertEquals(1, s.observed.backAttempts); assertEquals(0, s.observed.sleepCalls)
        assertEquals(listOf("back"), s.world.driver.actionLog); s.assertNoQueryActions()
    }

    @Test fun delayedWindowChangeIsRejectedRatherThanBroadeningTheGuard() {
        val s = Scenario(1); s.observed.deferBack = true
        s.observed.onSleep = { s.world.driver.pop() }
        val report = s.run("delayed-window-change")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertTrue(report.errorReason!!.contains("QueryWindowRejected"))
        assertEquals(1, s.observed.backAttempts); assertEquals(1, s.observed.sleepCalls)
        s.assertNoQueryActions()
    }

    @Test fun guardRejectionDuringReadOnlyWaitIsNotSwallowed() {
        val s = Scenario(1); s.observed.deferBack = true
        s.observed.onSleep = { s.observed.trusted = false }
        val report = s.run("wait-guard-rejection")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertEquals("await-contacts-tab", report.errorStepId)
        assertEquals(1, s.observed.backAttempts); assertEquals(1, s.observed.sleepCalls)
        s.assertNoQueryActions()
    }

    @Test fun ambiguousMarkerStopsBeforeBackWithoutClaimingPageIdentity() {
        val s = Scenario()
        // G5 校准 2026-11-12：Tab 观察域=底栏容器 ibe——歧义须发生在底栏内
        // （页面标题同文已不进入观察域，不构成歧义）。
        val bar = s.world.home.screen.root.children.first { it.viewIdResourceName == "com.tencent.wework:id/ibe" }
        (bar as FakeExecutorNode).add(fakeNode(text = s.world.home.contactsTab!!.text, clickable = true))
        val report = s.run("ambiguous-marker")
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(0, s.observed.backAttempts); assertEquals(0, s.observed.sleepCalls)
        assertTrue(s.world.driver.actionLog.isEmpty()); s.assertNoQueryActions()
    }

    @Test fun pauseBeforeExecutionLeavesAllStepsPendingAndNoActions() {
        val s = Scenario(2); s.world.gate.paused = true
        val report = s.run("initial-pause")
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertTrue(report.executedSteps.isEmpty())
        assertEquals(report.plannedStepIds, report.skippedStepIds)
        assertEquals(0, s.observed.backAttempts)
        assertTrue(s.world.driver.actionLog.isEmpty()); s.assertNoQueryActions()
    }

    @Test fun pauseAfterBackLeavesStableRemainingSuffixWithoutResume() {
        val s = Scenario(3)
        s.world.driver.onAfterAction = { s.world.gate.paused = true; s.world.gate.source = "synthetic-manual" }
        val report = s.run("post-back-pause")
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals("synthetic-manual", report.pausedBySource)
        assertEquals(listOf("return-home-once"), report.executedSteps.map { it.id })
        assertEquals(report.plannedStepIds.drop(1), report.skippedStepIds)
        assertEquals("await-contacts-tab", report.skippedStepIds.first())
        assertEquals(1, s.observed.backAttempts); assertEquals(0, s.observed.sleepCalls)
        assertEquals(listOf("back"), s.world.driver.actionLog); s.assertNoQueryActions()
        assertNull(report.stopHomeProgress) // No 201 progress or resume capability.
        s.world.gate.paused = false // This report is data, not a queued continuation.
        assertEquals(listOf("back"), s.world.driver.actionLog); s.assertNoQueryActions()
    }

    @Test fun pauseDuringWaitIsReportedBeforeContactsClickAfterMarkerAppears() {
        val s = Scenario(1); s.observed.deferBack = true; s.observed.fixedWindow = true
        s.observed.onSleep = {
            s.world.gate.paused = true
            if (s.observed.sleepCalls == 2) s.world.driver.pop()
        }
        val report = s.run("pause-during-wait")
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(listOf("return-home-once", "await-contacts-tab"), report.executedSteps.map { it.id })
        assertEquals("pace-after-back", report.skippedStepIds.first())
        assertEquals(1, s.observed.backAttempts); assertEquals(2, s.observed.sleepCalls)
        s.assertNoQueryActions()
    }

    @Test fun pauseDuringPersistentOldRootStillEndsBoundedlyWithoutMoreActions() {
        val s = Scenario(1); s.observed.deferBack = true
        s.observed.onSleep = { s.world.gate.paused = true }
        val report = s.run("pause-during-persistent-root")
        // The failed wait wins over a pause checked only at the next step. No next action runs.
        s.assertTimedOut(report)
        assertTrue(s.world.gate.paused)
        assertEquals(5000L, s.observed.nowMillis())
    }

    @Test fun markerDisappearingBeforeWaitNeverCausesALaterBack() {
        val s = Scenario(); s.observed.fixedWindow = true; var checks = 0
        val gate = object : PauseManager {
            override fun isPaused(): Boolean { if (++checks == 3) s.nested(1); return false }
            override fun pauseSource(): String? = null
        }
        s.assertTimedOut(s.run("marker-disappears", gate = gate), backs = 0)
    }

    @Test fun freshPlansHaveOnlyOneBackStepAndShareNoNavigationState() {
        val s = Scenario(); val registered = s.registry().executorFor(502)!!
        val first = registered.buildPlan(s.intent); val second = registered.buildPlan(s.intent)
        assertEquals(listOf("return-home-once", "await-contacts-tab", "pace-after-back", "open-contacts-tab"),
            second.steps.take(4).map { it.id })
        val firstGuard = s.observed.openQueryWindowDriver()
        assertEquals(StepOutcome.Success, first.steps.first().action(firstGuard)); firstGuard.close()
        s.nested(2)
        val secondGuard = s.observed.openQueryWindowDriver()
        assertEquals(StepOutcome.Success, second.steps.first().action(secondGuard))
        assertEquals(1, s.observed.backAttempts)
        assertTrue(second.steps[1].action(secondGuard) is StepOutcome.Failure)
        assertEquals(1, s.observed.backAttempts); secondGuard.close(); s.assertNoQueryActions()
    }

    @Test fun customMarkerRuleIsUsedByNavigationWaitAndOriginalContactStep() {
        val s = Scenario(1); s.world.home.contactsTab!!.textValue = "synthetic-custom-tab"
        s.rules = WeworkScreenRules(RuleConfig(1, listOf(SelectorDef(WeworkSelectorIds.CONTACTS_TAB,
            MatchSpec(text = "synthetic-custom-tab")))))
        s.assertSuccess(s.run("custom-marker-rule"), 1)
    }

    @Test fun dryRunDeclaresSingleBackAndReadOnlyWaitWithZeroActions() {
        val s = Scenario(3)
        val dry = CommandRunner(s.observed, s.world.gate).dryRun(s.intent, s.registry())
        val ids = dry.plannedSteps.map { it.substringBefore(':') }
        assertEquals(listOf("return-home-once", "await-contacts-tab", "pace-after-back", "open-contacts-tab", "pace-after-contacts-tab"),
            ids.take(5))
        assertEquals("emit-result", ids.last())
        assertEquals(0, s.observed.backAttempts); assertEquals(0, s.observed.sleepCalls)
        assertTrue(s.world.driver.actionLog.isEmpty()); s.assertNoQueryActions()
    }
}
