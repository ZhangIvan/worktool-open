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
        override val isClickable = true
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
        val driver = QueryWindowGuard(timing, {
            observes++
            if (trusted) QueryWindowObservation(root, window) else null
        }, { backs++; true })
    }
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (e: QueryWindowRejected) {
            assertEquals("Query active window or node is no longer trusted", e.message)
        }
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
                listOf(PlanStep("synthetic-step", "synthetic", body)))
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

    @Test fun actualRunnerRejectsInitialUntrustedObservation() {
        val w = World(); w.trusted = false
        val report = run(502, FactoryDriver(w)) { fail("Must not execute"); StepOutcome.Success }
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("ensure-target-foreground", report.errorStepId)
        assertEquals(0, w.root.actions)
    }
}
