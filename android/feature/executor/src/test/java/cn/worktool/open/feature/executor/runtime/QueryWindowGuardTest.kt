package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.feature.executor.commands.GetFriendListExecutor
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.query.*
import cn.worktool.open.feature.executor.risk.RiskLevel
import org.junit.Assert.*
import org.junit.Test

/** Deterministic tree/OS-observation substitutes. Android metadata policy is tested separately. */
class QueryWindowGuardTest {
    private class Node(var label: String? = null, val id: String? = null, override val className: String = "android.view.ViewGroup") : UiNode {
        val children = mutableListOf<Node>()
        var actions = 0
        var effect: (Int) -> Boolean = { true }
        override val text get() = label
        override val packageName = "com.tencent.wework"
        override val isVisibleToUser = true
        override val isEnabled = true
        override val windowId = 1
        override val contentDescription: String? = null
        override val viewIdResourceName get() = id
        override var isClickable = true
        override val isScrollable = true
        override val isEditable = true
        override val childCount get() = children.size
        override val bounds = NodeRect(0, 0, 100, 100)
        override val parent: UiNode? = null
        override fun childAt(index: Int) = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean { actions++; return effect(action) }
    }
    private class World {
        var root = Node("root")
        var window = 1
        var trusted = true
        var observes = 0
        var backs = 0
        val timing = FakeUiDriver()
        var onSleep: (Long) -> Unit = {}
        var backEffect: () -> Boolean = { true }
        val driver = QueryWindowGuard(object : UiDriver by timing {
            override fun sleep(ms: Long) { timing.sleep(ms); onSleep(ms) }
        }, {
            observes++
            if (trusted) QueryWindowObservation(root, window) else null
        }, { backs++; backEffect() })
    }
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (e: QueryWindowRejected) {
            assertEquals("Query active window or node is no longer trusted", e.message)
        }
    }

    @Test fun foreignWrapperCannotBorrowOwnedClickableParent() {
        val w=World();val owned=w.driver.currentRoot()
        val foreign=object:UiNode by Node("foreign") {
            override val isClickable=false
            override val parent=owned
        }
        rejected { w.driver.click(foreign) };assertEquals(0,w.root.actions)
        val other=World();other.root.isClickable=false
        val current=World()
        rejected { current.driver.click(other.driver.currentRoot()) }
        assertEquals(0,current.root.actions);assertEquals(0,other.root.actions)
    }

    @Test fun nonClickableLabelResolvesAncestorBeforeOnlyAction() {
        val w=World(); val label=Node("label");label.isClickable=false
        w.root.children+=label
        assertTrue(w.driver.click(w.driver.currentRoot().childAt(0)!!))
        assertEquals(0,label.actions);assertEquals(1,w.root.actions)
    }
    @Test fun failedClickableChildNeverClicksParent() {
        val w=World();val child=Node("child");child.effect={false};w.root.children+=child
        assertFalse(w.driver.click(w.driver.currentRoot().childAt(0)!!))
        assertEquals(1,child.actions);assertEquals(0,w.root.actions)
    }
    @Test fun noClickableAncestorPerformsNoAction() {
        val w=World();w.root.isClickable=false
        assertFalse(w.driver.click(w.driver.currentRoot()));assertEquals(0,w.root.actions)
    }

    @Test fun paced508RechecksWindowAfterDelayWithoutSecondActionOrBackRetry() {
        val w=World();w.driver.prepareMinimumActionSpacing()
        assertTrue(w.driver.click(w.driver.currentRoot()))
        w.onSleep={ w.trusted=false }
        rejected { w.driver.goBack() }
        assertEquals(1,w.root.actions);assertEquals(0,w.backs)
    }
    @Test fun paced508RefusedBackIsSingleAttemptAndNextActionStillWaits() {
        val w=World();w.driver.prepareMinimumActionSpacing();w.backEffect={false}
        assertFalse(w.driver.goBack());assertEquals(1,w.backs)
        val before=w.timing.nowMillis()
        assertTrue(w.driver.click(w.driver.currentRoot()))
        assertTrue(w.timing.nowMillis()-before>=QueryWindowGuard.NAVIGATION_SETTLE_MS);assertEquals(1,w.backs)
    }

    @Test fun readAndEveryActionRejectAfterForegroundLossAndLatch() {
        for (action in 0..4) {
            val w = World(); val n = w.driver.currentRoot(); w.trusted = false
            rejected { when (action) {
                0 -> n.text
                1 -> w.driver.click(n)
                2 -> w.driver.scroll(n, ScrollDirection.FORWARD)
                3 -> w.driver.inputText(n, "synthetic")
                else -> w.driver.goBack()
            } }
            w.trusted = true
            rejected { w.driver.currentRoot() }
            assertEquals(0, w.root.actions); assertEquals(0, w.backs)
        }
    }

    @Test fun actionsReacquireCurrentNodeNotOldNodeAndNoFallback() {
        val w = World(); val old = w.root; val n = w.driver.currentRoot()
        val replacement = Node("root"); replacement.effect = { false }; w.root = replacement
        assertFalse(w.driver.click(n)); assertEquals(0, old.actions); assertEquals(1, replacement.actions)
        assertFalse(w.driver.inputText(n, "synthetic")); assertEquals(2, replacement.actions)
        assertFalse(w.driver.scroll(n, ScrollDirection.FORWARD)); assertEquals(3, replacement.actions)
    }

    @Test fun changedAncestorAndForeignRawNodeAndOtherScopeAreRejected() {
        val w = World(); w.root.children += Node("child")
        val child = w.driver.currentRoot().childAt(0)!!
        w.root.label = "changed"
        rejected { w.driver.click(child) }; assertEquals(0, w.root.children[0].actions)
        val raw = World(); rejected { raw.driver.click(raw.root) }
        val a = World(); val b = World(); rejected { b.driver.click(a.driver.currentRoot()) }
    }

    @Test fun parentAndSiblingPathsRemainGuarded() {
        val w = World(); w.root.children += Node("first"); w.root.children += Node("second")
        val parent = w.driver.currentRoot().childAt(0)!!.parent!!
        assertEquals("second", parent.childAt(1)!!.text)
        assertTrue(w.driver.click(parent)); assertEquals(1, w.root.actions)
        w.trusted = false; rejected { parent.childAt(1) }
    }

    @Test fun configuredSiblingSelectorRetainsGuardedParentChain() {
        val w = World(); w.root.children += Node("anchor"); w.root.children += Node("target")
        val rules = WeworkScreenRules(RuleConfig(1, listOf(SelectorDef("synthetic-chain",
            MatchSpec(text = "anchor"), listOf(ChainStep(ChainRelation.SIBLING, offset = 1))))))
        val result = rules.find(w.driver.currentRoot(), "synthetic-chain")!!
        assertEquals("target", result.text)
        assertTrue(w.driver.click(result)); assertEquals(1, w.root.children[1].actions)
        w.trusted = false; rejected { rules.find(w.driver.currentRoot(), "synthetic-chain") }
    }

    @Test fun navigationAllowsNewTrustedWindowButScrollAndReadDoNot() {
        val click = World(); click.root.effect = { click.window = 2; click.root = Node("next"); true }
        assertTrue(click.driver.click(click.driver.currentRoot()))
        assertEquals("next", click.driver.currentRoot().text)
        val read = World(); read.driver.currentRoot(); read.window = 2
        rejected { read.driver.currentRoot() }
        val scroll = World(); scroll.root.effect = { scroll.window = 2; true }
        rejected { scroll.driver.scroll(scroll.driver.currentRoot(), ScrollDirection.FORWARD) }
    }

    @Test fun oldNodeCannotCrossKnownWindowEvenWhenShapeIsIdentical() {
        val w = World(); val oldNode = w.driver.currentRoot()
        w.root.effect = { w.window = 2; w.root = Node("root"); true }
        assertTrue(w.driver.click(oldNode))
        rejected { w.driver.click(oldNode) }
        assertEquals(0, w.root.actions)
    }

    @Test fun frameworkExceptionsAreRedactedAndLatched() {
        for (inChild in listOf(true, false)) {
            val w = World(); val original = w.root; var broken = false
            val throwing = object : UiNode by original {
                override fun childAt(index: Int): UiNode? =
                    if (broken && inChild) throw IllegalStateException("PRIVATE-SENTINEL") else original.childAt(index)
                override val isVisibleToUser: Boolean get() =
                    if (broken && !inChild) throw IllegalStateException("PRIVATE-SENTINEL") else true
            }
            val guard = QueryWindowGuard(w.timing, { QueryWindowObservation(throwing, 1) }, { true })
            val node = guard.currentRoot(); broken = true
            rejected { if (inChild) node.childAt(0) else guard.click(node) }
            broken = false
            rejected { guard.currentRoot() }
        }
    }

    @Test fun postActionForeignLossThrowsInsteadOfFalseListEnd() {
        val w = World(); w.root.effect = { w.trusted = false; false }
        rejected { w.driver.scroll(w.driver.currentRoot(), ScrollDirection.FORWARD) }
        assertEquals(1, w.root.actions)
    }

    @Test fun closedScopeRejectsLateNodesAndWindowChecks() {
        val w = World(); val n = w.driver.currentRoot(); w.driver.close()
        rejected { n.performAction(NodeAction.CLICK) }; rejected { w.driver.verifyWindow() }
        assertEquals(0, w.root.actions)
    }

    @Test fun sameShapedSameWindowRemainsObservationNotSemanticIdentityProof() {
        val w = World(); val n = w.driver.currentRoot(); val otherSemanticPage = Node("root")
        w.root = otherSemanticPage
        assertTrue(w.driver.click(n)) // Explicit remaining boundary, not an authenticated page claim.
        assertEquals(1, otherSemanticPage.actions)
    }

    @Test fun propertyRechecksHaveBoundedCountsAndNoPolling() {
        val w = World(); repeat(100) { w.root.children += Node("synthetic-$it") }
        val root = w.driver.currentRoot()
        repeat(100) { assertNotNull(root.childAt(it)!!.text) }
        assertEquals(201, w.observes) // One observation per child access and one per text access.
        assertTrue(w.timing.actionLog.isEmpty())
    }

    @Test fun actualReaderFiniteFalseAndBoundedEmptyStillComplete() {
        for (empty in listOf(false, true)) {
            val w = World()
            val list = Node(id = "com.tencent.wework:id/l_8")
            if (!empty) list.children += Node("synthetic", "com.tencent.wework:id/hlo", "android.widget.TextView")
            list.effect = { false }; w.root.children += list
            val sink = RecordingQuerySink()
            val reader = PaginatedListReader(WeworkScreenRules(), WeworkSelectorIds.CONTACTS_LIST_CONTAINER,
                WeworkSelectorIds.CONTACT_LIST_ITEM, "synthetic")
            reader.pageSteps(2, "read").forEach { assertEquals(StepOutcome.Success, it.action(w.driver)) }
            assertEquals(if (empty) emptyList<String>() else listOf("synthetic"), reader.collected.toList())
            assertEquals(if (empty) 0 else 1, list.actions)
            assertTrue(sink.results.isEmpty())
        }
    }

    private class FactoryDriver(val w: World) : UiDriver by w.timing, QueryWindowDriverFactory {
        var opens = 0
        override fun openQueryWindowDriver(): QueryWindowGuard { opens++; return w.driver }
    }
    private fun run(type: Int, driver: UiDriver, body: (UiDriver) -> StepOutcome): ExecutionReport {
        val executor = object : CommandExecutor {
            override val commandType = type
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildPlan(intent: CommandIntent) = ExecutionPlan(type, RiskLevel.L0, "", "",
                listOf(PlanStep("synthetic-step", "synthetic", action = body)))
        }
        val intent = CommandIntent.UnimplementedCall(type)
        return CommandRunner(driver, FakePauseGate()).execute(intent, ExecutorRegistry.of(executor))
    }

    @Test fun actualRunnerBindsOnlySixTypesAndClosesTheirScope() {
        for (type in listOf(502, 503, 506, 507, 508, 511, 501, 229, 203)) {
            val w = World(); val d = FactoryDriver(w)
            val guarded = type in listOf(502, 503, 506, 507, 508, 511)
            val report = run(type, d) { assertEquals(guarded, it is QueryWindowGuard); StepOutcome.Success }
            assertEquals(ExecutionStatus.SUCCEEDED, report.status)
            assertEquals(if (guarded) 1 else 0, d.opens)
            if (guarded) rejected { w.driver.currentRoot() }
        }
    }

    @Test fun actualRunnerMapsLossToStaticFailureEvenIfStepCatchesIt() {
        val w = World(); val d = FactoryDriver(w)
        val report = run(502, d) {
            w.trusted = false
            try { it.currentRoot() } catch (_: QueryWindowRejected) { }
            StepOutcome.Success
        }
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertTrue(report.errorReason!!.contains("Query active window or node is no longer trusted"))
        assertFalse(report.errorReason!!.contains("root"))
    }

    @Test fun actualRunnerRejectsInvalidExecutionBeforeAnyWindowObservation() {
        val w = World()
        var steps = 0
        val executor = object : CommandExecutor {
            override val commandType = 503
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildPlan(intent: CommandIntent) = ExecutionPlan(503, RiskLevel.L0, "", "",
                listOf(PlanStep("must-not-run", "synthetic") { steps++; StepOutcome.Success }))
        }
        val report = CommandRunner(FactoryDriver(w), FakePauseGate(), executionValid = { false })
            .execute(CommandIntent.UnimplementedCall(503), ExecutorRegistry.of(executor))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED, report.errorCode)
        assertEquals("Query active window or node is no longer trusted [query_window_v1:EXECUTION_INVALID]", report.errorReason)
        assertEquals("ensure-target-foreground", report.errorStepId)
        assertEquals(0, w.observes)
        assertEquals(0, w.root.actions)
        assertEquals(0, w.backs)
        assertEquals(0, steps)
    }

    @Test fun actualRunnerRejectsInitialUntrustedObservation() {
        val w = World(); w.trusted = false
        val report = run(502, FactoryDriver(w)) { fail("Must not execute"); StepOutcome.Success }
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("ensure-target-foreground", report.errorStepId)
        assertEquals(0, w.root.actions)
    }

    @Test fun profileRunnerWaitsBeforeTheFirstPostClickObservation() {
        val w = World(); val original = w.root; val waits = mutableListOf<Long>()
        original.effect = { w.trusted = false; true }
        w.onSleep = { ms -> waits += ms; w.window = 2; w.root = Node("settled"); w.trusted = true }
        val report = run(503, FactoryDriver(w)) { d ->
            assertTrue(d.click(d.currentRoot()!!))
            assertEquals("settled", d.currentRoot()!!.text)
            StepOutcome.Success
        }
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(listOf(QueryWindowGuard.NAVIGATION_SETTLE_MS), waits); assertEquals(1, original.actions)
    }

    @Test fun calendarRunnerSettlesLongerAfterNavigationAndStillSeesTheSettledPage() {
        // 2026-12-02 真机：511 点日期格后头部/列表刷新长于默认 750ms；按执行放宽落定，其他查询不变。
        val w = World(); val original = w.root; val waits = mutableListOf<Long>()
        original.effect = { w.trusted = false; true }
        w.onSleep = { ms -> waits += ms; w.window = 2; w.root = Node("settled"); w.trusted = true }
        val report = run(511, FactoryDriver(w)) { d ->
            assertTrue(d.click(d.currentRoot()!!))
            assertEquals("settled", d.currentRoot()!!.text)
            StepOutcome.Success
        }
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(listOf(QueryWindowGuard.CALENDAR_NAVIGATION_SETTLE_MS), waits); assertEquals(1, original.actions)
        // 默认落定仍是 750：503 不受影响
        val other = World(); val otherWaits = mutableListOf<Long>()
        other.root.effect = { other.trusted = false; true }
        other.onSleep = { otherWaits += it; other.window = 2; other.root = Node("settled"); other.trusted = true }
        assertEquals(ExecutionStatus.SUCCEEDED, run(503, FactoryDriver(other)) { it.click(it.currentRoot()!!); StepOutcome.Success }.status)
        assertEquals(listOf(QueryWindowGuard.NAVIGATION_SETTLE_MS), otherWaits)
    }

    @Test fun profileBackWaitsOnceAndOtherQueriesKeepImmediateChecks() {
        val w = World(); val waits = mutableListOf<Long>()
        w.backEffect = { w.trusted = false; true }
        w.onSleep = { waits += it; w.window = 2; w.root = Node("home"); w.trusted = true }
        assertEquals(ExecutionStatus.SUCCEEDED, run(503, FactoryDriver(w)) {
            assertTrue(it.goBack()); StepOutcome.Success
        }.status)
        assertEquals(1, w.backs); assertEquals(listOf(QueryWindowGuard.NAVIGATION_SETTLE_MS), waits)
        // 502 也落定（2026-11-30 独立审计更正：真机 502 三发两败于同一 201099 家族；「不能开」只是测试把睡眠计数写死）
        val settled = World(); settled.onSleep = { waits += it; settled.window = 2; settled.root = Node("contacts"); settled.trusted = true }
        assertEquals(ExecutionStatus.SUCCEEDED, run(502, FactoryDriver(settled)) {
            it.click(it.currentRoot()!!); StepOutcome.Success
        }.status)
        assertEquals(listOf(QueryWindowGuard.NAVIGATION_SETTLE_MS), waits.drop(1))
    }

    @Test fun profileStillRejectsMissingOrForeignWindowAfterWaitWithoutRetry() {
        val w = World(); val original = w.root; var waits = 0
        original.effect = { w.trusted = false; true }
        w.onSleep = { waits++; assertEquals(QueryWindowGuard.NAVIGATION_SETTLE_MS, it) }
        assertEquals(ExecutionStatus.FAILED, run(503, FactoryDriver(w)) {
            it.click(it.currentRoot()!!); fail("must not continue"); StepOutcome.Success
        }.status)
        assertEquals(1, original.actions); assertEquals(1, waits)
        w.trusted = true; rejected { w.driver.currentRoot() }
    }

    @Test fun profileRejectedClickDoesNotWaitAndStaleNodeStillRejects() {
        val denied = World(); denied.root.effect = { false }
        denied.onSleep = { fail("rejected action must not wait/retry") }
        assertEquals(ExecutionStatus.SUCCEEDED, run(503, FactoryDriver(denied)) {
            assertFalse(it.click(it.currentRoot()!!)); StepOutcome.Success
        }.status)
        val w = World(); val original = w.root
        original.effect = { true }
        w.onSleep = { w.window = 2; w.root = Node("root") }
        assertEquals(ExecutionStatus.FAILED, run(503, FactoryDriver(w)) {
            val stale = it.currentRoot()!!; assertTrue(it.click(stale)); it.click(stale); StepOutcome.Success
        }.status)
        assertEquals(1, original.actions); assertEquals(0, w.root.actions)
    }

    @Test fun interruptedProfileWaitFailsClosedAndPauseStopsBeforeNextStep() {
        val w = World(); w.onSleep = { Thread.currentThread().interrupt() }
        try {
            assertEquals(ExecutionStatus.FAILED, run(503, FactoryDriver(w)) {
                it.click(it.currentRoot()!!); StepOutcome.Success
            }.status)
            assertEquals(1, w.root.actions)
        } finally { Thread.interrupted() }
        val p = World(); val pause = FakePauseGate(); p.onSleep = { pause.paused = true }
        val executor = object : CommandExecutor {
            override val commandType = 503
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildPlan(intent: CommandIntent) = ExecutionPlan(503, RiskLevel.L0, "", "", listOf(
                PlanStep("navigate", "navigation") { it.click(it.currentRoot()!!); StepOutcome.Success },
                PlanStep("read", "must not run") { fail("paused at boundary"); StepOutcome.Success }))
        }
        val report = CommandRunner(FactoryDriver(p), pause).execute(CommandIntent.UnimplementedCall(503), ExecutorRegistry.of(executor))
        assertEquals(ExecutionStatus.PAUSED, report.status); assertEquals(1, p.root.actions)
    }

    @Test fun profileWaitExceptionOrClosureRejectsAndRedactsClickAndBack() {
        for (back in listOf(true, false)) for (close in listOf(true, false)) {
            val w = World()
            w.onSleep = { if (close) w.driver.close() else throw IllegalStateException("PRIVATE-SENTINEL") }
            val report = run(503, FactoryDriver(w)) {
                if (back) it.goBack() else it.click(it.currentRoot()!!)
                StepOutcome.Success
            }
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertFalse(report.errorReason!!.contains("PRIVATE-SENTINEL"))
            assertEquals(if (back) 1 else 0, w.backs)
            assertEquals(if (back) 0 else 1, w.root.actions)
            rejected { w.driver.currentRoot() }
        }
    }

    @Test fun profilePreActionTrustStillRejectsWithoutWaitingAndOtherActionsNeverWait() {
        val invalid = World(); var waits = 0; invalid.onSleep = { waits++ }
        assertEquals(ExecutionStatus.FAILED, run(503, FactoryDriver(invalid)) {
            val stale = it.currentRoot()!!; invalid.root.label = "changed"
            it.click(stale); StepOutcome.Success
        }.status)
        assertEquals(0, invalid.root.actions); assertEquals(0, waits)
        val w = World(); w.onSleep = { fail("no delay for scroll, input, or rejected Back") }
        w.backEffect = { false }
        assertEquals(ExecutionStatus.SUCCEEDED, run(503, FactoryDriver(w)) {
            assertTrue(it.scroll(it.currentRoot()!!, ScrollDirection.FORWARD))
            assertTrue(it.inputText(it.currentRoot()!!, "synthetic"))
            assertFalse(it.goBack()); StepOutcome.Success
        }.status)
        assertEquals(1, w.backs); assertEquals(2, w.root.actions)
    }
    @Test fun invalidatedExecutionCannotUsePreviouslyObservedNode() {
        val world = World()
        var valid = true
        world.driver.bindExecutionValidity { valid }
        val node = world.driver.currentRoot()
        valid = false
        try { world.driver.click(node); fail("invalid scope accepted an action") }
        catch (_: QueryWindowRejected) { }
        assertEquals(0, world.root.actions)
    }

    @Test fun runnerStopsBeforeNextStepAfterScopeRevocation() {
        var valid = true
        var later = 0
        val executor = object : CommandExecutor {
            override val commandType = 503
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildPlan(intent: CommandIntent) = ExecutionPlan(503, RiskLevel.L0, "synthetic", "scope",
                listOf(PlanStep("revoke", "revoke") { valid = false; StepOutcome.Success },
                    PlanStep("later", "later") { later++; StepOutcome.Success }))
        }
        val report = CommandRunner(FakeUiDriver(), NeverPausedPauseManager(), executionValid = { valid })
            .execute(CommandIntent.GetMyInfo(), ExecutorRegistry.of(executor))
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(0, later)
    }

}
