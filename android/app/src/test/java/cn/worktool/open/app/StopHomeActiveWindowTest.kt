package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.core.task.PauseManager
import cn.worktool.open.feature.executor.commands.StopAndGoHomeExecutor
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic window model, real manager/hub/runner/201/consumer. No Android/session startup. */
class StopHomeActiveWindowTest {
    private class Node(override val text: String?, override val windowId: Int) : UiNode {
        override val packageName = "com.tencent.wework"
        override val viewIdResourceName: String? = null
        override val className = "android.widget.TextView"
        override val contentDescription: String? = null
        override val isClickable = false
        override val isEditable = false
        override val isScrollable = false
        override val bounds = NodeRect(0, 0, 100, 100)
        override val parent: UiNode? = null
        override val childCount = 0
        override fun childAt(index: Int): UiNode? = null
        override fun performAction(action: Int, textArgument: String?) = false
    }

    /** G5 校准 2026-11-12：主界面证据=底栏容器 ibe 内的「通讯录」Tab 标签。 */
    private class Bar(private val tab: Node, override val windowId: Int) : UiNode {
        override val packageName = "com.tencent.wework"
        override val viewIdResourceName = "com.tencent.wework:id/ibe"
        override val className = "android.widget.LinearLayout"
        override val text: String? = null
        override val contentDescription: String? = null
        override val isClickable = false
        override val isEditable = false
        override val isScrollable = false
        override val bounds = NodeRect(0, 2201, 1080, 2356)
        override val parent: UiNode? = null
        override val childCount = 1
        override fun childAt(index: Int): UiNode? = if (index == 0) tab else null
        override fun performAction(action: Int, textArgument: String?) = false
    }
    private class Driver : UiDriver, QueryWindowDriverFactory {
        val trace = mutableListOf<String>()
        var ownership = "target"
        var opens = 0
        var beforeOpen: (Int) -> Unit = {}
        var id = 10
        var backs = 0
        var homeAt = 1
        var time = 0L
        var accepted = true
        var throwBack = false
        var afterRead: () -> Unit = {}
        var afterBack: () -> Unit = {}
        var afterSleep: () -> Unit = {}
        fun node(): UiNode {
            val windowId = id
            return if (backs >= homeAt) Bar(Node("通讯录", windowId), windowId) else Node("synthetic-chat", windowId)
        }
        override fun currentRoot(): UiNode {
            trace += "fallback-read:$ownership:$id"
            val root = node(); afterRead(); return root
        }
        override fun openQueryWindowDriver(): QueryWindowGuard {
            opens++; trace += "open:$opens"; beforeOpen(opens)
            return QueryWindowGuard(this, {
            trace += "active-read:$ownership:$id"
            if (ownership == "throw") error("synthetic observation failure")
            val root = if (ownership == "target") QueryWindowObservation(node(), id) else null
            afterRead(); root
        }, { error("201 must not submit BACK through query guard") })
        }
        override fun ensureTargetForeground() = true
        override fun click(node: UiNode) = error("unexpected click")
        override fun inputText(node: UiNode, text: String) = error("unexpected input")
        override fun scroll(node: UiNode, direction: ScrollDirection) = error("unexpected scroll")
        override fun goBack(): Boolean {
            trace += "BACK:$ownership:$id"; backs++; afterBack()
            if (throwBack) error("synthetic BACK failure")
            return accepted
        }
        override fun sleep(ms: Long) { trace += "sleep"; time += ms; afterSleep() }
        override fun nowMillis() = time
    }
    private val d = Driver()
    private val pause = PauseManager(d::nowMillis)
    private val hub = RuntimePortHub(pause, d::nowMillis, homeNavigationActive = { true })
    private fun run(driver: UiDriver = d): ExecutionReport {
        val report = CommandRunner(driver, TaskEnginePauseGate(pause)).execute(
            CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(hub)))
        println("WINDOW trace=${d.trace} status=${report.status} progress=${report.stopHomeProgress}")
        return report
    }
    private fun held(report: ExecutionReport, attempts: Int) {
        assertEquals(ExecutionStatus.PAUSED, report.status)
        val p = report.stopHomeProgress!!
        assertTrue(p.pauseAcquired); assertFalse(p.homeVerified)
        assertEquals(attempts, p.backAttempts); assertNull(p.resumeState)
        assertEquals(attempts > 0, p.effectUnknown)
        assertTrue(pause.isPaused)
        var deferred = false
        consumePausedCommand(report, { started, outcome -> assertTrue(started); assertEquals("", outcome) }, { deferred = true })
        assertFalse(deferred)
    }
    @Test fun foreignInitialRootNeverBacks() { d.ownership = "foreign"; held(run(), 0); assertEquals(0, d.backs) }
    @Test fun missingInitialRootNeverBacks() { d.ownership = "missing"; held(run(), 0) }
    @Test fun ambiguousInitialRootNeverBacks() { d.ownership = "ambiguous"; held(run(), 0) }
    @Test fun backgroundContactsCannotClaimHome() { d.ownership = "foreign"; d.homeAt = 0; held(run(), 0) }
    @Test fun foreignAfterBackStopsAtOne() { d.homeAt = 3; d.afterBack = { d.ownership = "foreign" }; held(run(), 1); assertEquals(1, d.backs) }
    @Test fun missingAfterBackStopsAtOne() { d.homeAt = 3; d.afterBack = { d.ownership = "missing" }; held(run(), 1) }
    @Test fun ambiguityAfterBackStopsAtOne() { d.afterBack = { d.ownership = "ambiguous" }; held(run(), 1) }
    @Test fun foreignAfterReadCannotBack() { d.afterRead = { d.ownership = "foreign" }; held(run(), 0) }
    @Test fun thrownObservationHolds() { d.ownership = "throw"; held(run(), 0) }
    @Test fun unknownBackRetainsAttempt() { d.throwBack = true; val result = run(); held(result, 1); assertEquals(0, result.stopHomeProgress!!.backsAccepted) }
    @Test fun sameAppParentWindowMayChangeId() { d.homeAt = 2; d.afterBack = { d.id++ }; assertEquals(ExecutionStatus.SUCCEEDED, run().status); assertEquals(2, d.backs) }
    @Test fun alreadyHomeHasNoBack() { d.homeAt = 0; assertEquals(ExecutionStatus.SUCCEEDED, run().status); assertEquals(0, d.backs) }
    @Test fun humanPauseAndWindowRemainSeparate() { d.homeAt = 3; d.afterBack = { pause.pause(actor = "human") }; held(run(), 1); assertEquals("human", pause.pauseSource()) }
    @Test fun unsupportedCapabilityHolds() { val ordinary = object : UiDriver by d {}; held(run(ordinary), 0) }
    @Test fun foreignImmediatelyBeforeBackHasZeroAttempts() {
        d.beforeOpen = { if (it == 2) d.ownership = "foreign" }
        held(run(), 0); assertEquals(0, d.backs)
    }
    @Test fun lostOwnershipAfterRejectedBackIsHeld() {
        d.accepted = false; d.afterBack = { d.ownership = "foreign" }
        val result = run(); held(result, 1); assertEquals(0, result.stopHomeProgress!!.backsAccepted)
    }
    @Test fun acceptedBackBeforeLossRetainsAcceptance() {
        d.afterBack = { d.ownership = "foreign" }
        val result = run(); held(result, 1); assertEquals(1, result.stopHomeProgress!!.backsAccepted)
    }
    @Test fun windowChangesDuringEvidenceReadIsHeld() {
        d.homeAt = 0; d.afterRead = { d.id++ }
        held(run(), 0)
    }
    @Test fun foreignAtAwaitCannotSucceed() {
        d.beforeOpen = { if (it == 5) d.ownership = "foreign" }
        held(run(), 1)
    }
    @Test fun foreignAtFinalVerificationCannotSucceed() {
        d.beforeOpen = { if (it == 6) d.ownership = "foreign" }
        held(run(), 1)
    }
    @Test fun foreignBeforeSleepStopsWithoutSleeping() {
        d.beforeOpen = { if (it == 5) d.homeAt = 100; if (it == 6) d.ownership = "foreign" }
        held(run(), 1); assertFalse(d.trace.contains("sleep"))
    }
    @Test fun foreignDuringSleepStopsWithoutMoreBack() {
        d.beforeOpen = { if (it == 5) d.homeAt = 100 }
        d.afterSleep = { d.ownership = "foreign" }
        held(run(), 1); assertTrue(d.trace.contains("sleep")); assertEquals(1, d.backs)
    }
    @Test fun factoryThrowIsHeldWithoutBack() {
        d.beforeOpen = { error("synthetic factory failure") }
        held(run(), 0)
    }
}
