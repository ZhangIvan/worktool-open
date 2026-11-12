package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.core.task.PauseManager
import cn.worktool.open.feature.executor.commands.StopAndGoHomeExecutor
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** No session start, transport, crypto, real UI, or application construction. */
class StopHomeSharedPauseTest {
    private class Node(override val text: String?) : UiNode {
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
    private class Bar(private val tab: Node) : UiNode {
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
        override fun openQueryWindowDriver(): QueryWindowGuard {
            val snapshot = currentRoot()
            return QueryWindowGuard(this, { QueryWindowObservation(snapshot, 1) },
                { error("read-only 201 guard") })
        }
        var backs = 0
        var time = 0L
        var beforeForeground: () -> Unit = {}
        override fun ensureTargetForeground(): Boolean { beforeForeground(); return true }
        var afterBack: () -> Unit = {}
        var afterRead: () -> Unit = {}
        var afterSleep: () -> Unit = {}
        var homeAt = 1
        var throwBack = false
        var acceptBack = true
        override fun currentRoot(): UiNode {
            val node: UiNode = if (backs >= homeAt) Bar(Node("通讯录")) else Node("synthetic-chat")
            afterRead()
            return node
        }
        override fun click(node: UiNode) = error("unexpected click")
        override fun inputText(node: UiNode, text: String) = error("unexpected input")
        override fun scroll(node: UiNode, direction: ScrollDirection) = error("unexpected scroll")
        override fun goBack(): Boolean {
            backs++; afterBack()
            if (throwBack) error("synthetic failure")
            return acceptBack
        }
        override fun sleep(ms: Long) { time += ms; afterSleep() }
        override fun nowMillis() = time
    }
    private val driver = Driver()
    private val manager = PauseManager(driver::nowMillis)
    private val hub = RuntimePortHub(manager, driver::nowMillis, homeNavigationActive = { true })
    private val registry = ExecutorRegistry.of(StopAndGoHomeExecutor(hub))
    private val runner = CommandRunner(driver, TaskEnginePauseGate(manager))

    @Test fun sharedManagerMustStopAndReachHome() {
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        println("shared-201 status=${result.status} steps=${result.executedSteps.map { it.id }} skipped=${result.skippedStepIds} backs=${driver.backs} state=${manager.state} audit=${manager.auditTrail()}")
        assertTrue(manager.isPaused)
        assertEquals("201 must finish navigation while leaving business paused", ExecutionStatus.SUCCEEDED, result.status)
        assertEquals(1, driver.backs)
    }

    @Test fun preexistingHumanPauseHasNoEffects() {
        manager.pause(actor = "human")
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertTrue(result.executedSteps.isEmpty())
        assertEquals(0, driver.backs)
        assertEquals("human", manager.pauseSource())
        assertEquals(1, manager.auditTrail().size)
    }

    @Test fun dryRunDoesNotPauseOrNavigate() {
        assertEquals(1, runner.dryRun(CommandIntent.StopAndGoHome(), registry).plannedSteps.size)
        assertFalse(manager.isPaused)
        assertEquals(0, driver.backs)
        assertTrue(manager.auditTrail().isEmpty())
    }

    @Test fun hubRejectsPreexistingHumanPause() {
        manager.pause(actor = "human")
        assertFalse(hub.requestTakeoverPause("cloud-201"))
        assertEquals("human", manager.pauseSource())
        assertEquals(1, manager.auditTrail().size)
    }

    private fun assertInterrupted(result: ExecutionReport, attempts: Int) {
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertTrue(result.executedSteps.isEmpty())
        assertEquals(listOf("stop-and-go-home"), result.skippedStepIds)
        val progress = result.stopHomeProgress!!
        assertTrue(progress.pauseAcquired)
        assertEquals(attempts, progress.backAttempts)
        assertEquals(attempts > 0, progress.effectUnknown)
        assertNull(progress.resumeState)
        assertEquals(listOf("go-home", "await-home-ready"), progress.remainingStepIds)
        assertTrue(manager.isPaused)
        var ledger: Pair<Boolean, String>? = null
        var deferred = 0
        consumePausedCommand(result, { started, outcome -> ledger = started to outcome }, { deferred++ })
        assertEquals(true to "", ledger)
        assertEquals(0, deferred)
    }

    @Test fun newHumanPauseAfterFirstBackStopsFurtherNavigation() {
        driver.homeAt = 3
        driver.afterBack = { manager.pause(actor = "human") }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 1)
        assertEquals(1, driver.backs)
    }

    @Test fun sameActorRepeatedPauseAlsoRevokesNavigation() {
        driver.homeAt = 3
        driver.afterBack = { manager.pause(actor = "cloud-201") }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 1)
    }

    @Test fun pauseDuringObservationCannotBecomeSuccess() {
        driver.homeAt = 0
        driver.afterRead = { manager.pause(actor = "human") }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 0)
    }

    @Test fun thrownBackIsUnresolvedWithoutReplay() {
        driver.throwBack = true
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 1)
    }

    @Test fun ordinaryPreexecutionPauseStillDefers() {
        manager.pause(actor = "human")
        val report = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertNull(report.stopHomeProgress)
        var deferred = 0
        var started: Boolean? = null
        consumePausedCommand(report, { value, _ -> started = value }, { deferred++ })
        assertEquals(false, started)
        assertEquals(1, deferred)
    }

    @Test fun alreadyHomeNeedsNoBackAndSecondCommandCannotAcquire() {
        driver.homeAt = 0
        val first = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.SUCCEEDED, first.status)
        assertTrue(first.stopHomeProgress!!.homeVerified)
        assertEquals(0, driver.backs)
        assertEquals(ExecutionStatus.PAUSED, runner.execute(CommandIntent.StopAndGoHome(), registry).status)
        assertEquals(1, manager.auditTrail().size)
    }

    @Test fun stoppedLifecycleRevokesPermitWithoutResumingBusiness() {
        var active = true
        val lifecycleHub = RuntimePortHub(manager, driver::nowMillis, homeNavigationActive = { active })
        val bound = ExecutorRegistry.of(StopAndGoHomeExecutor(lifecycleHub))
        driver.homeAt = 3
        driver.afterBack = { active = false }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), bound), 1)
        assertEquals(1, driver.backs)
    }

    @Test fun missingLifecycleSupportRefusesWithoutPausing() {
        val unbound = RuntimePortHub(manager, driver::nowMillis)
        assertNull(unbound.pauseForHomeNavigation("cloud-201"))
        assertFalse(manager.isPaused)
    }

    @Test fun interruptedThreadStopsBeforeBack() {
        driver.afterRead = { Thread.currentThread().interrupt() }
        try { assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 0) }
        finally { Thread.interrupted() }
    }

    @Test fun rejectedBackFailsHonestlyAndStaysPaused() {
        driver.acceptBack = false
        driver.homeAt = 3
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.FAILED, result.status)
        assertEquals(1, result.stopHomeProgress!!.backAttempts)
        assertEquals(0, result.stopHomeProgress!!.backsAccepted)
        assertTrue(manager.isPaused)
    }

    @Test fun pauseDuringAwaitStopsWithoutAdditionalBack() {
        var reads = 0
        driver.afterRead = { if (driver.backs == 1) { reads++; if (reads == 2) driver.homeAt = 100 } }
        driver.afterSleep = { manager.pause(actor = "human") }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 1)
        assertEquals(1, driver.backs)
        assertTrue(driver.time > 0)
    }

    @Test fun finalHomeReadPauseCannotReportSuccess() {
        driver.homeAt = 0
        var reads = 0
        driver.afterRead = { reads++; if (reads == 2) manager.pause(actor = "human") }
        assertInterrupted(runner.execute(CommandIntent.StopAndGoHome(), registry), 0)
    }

    @Test fun unreachableHomeHasBoundedBacksAndNoRecovery() {
        driver.homeAt = 100
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.FAILED, result.status)
        assertEquals(8, driver.backs)
        assertTrue(manager.isPaused)
        assertNull(result.stopHomeProgress!!.resumeState)
    }

    @Test fun resumePendingIsPreexecutionPause() {
        manager.pause(actor = "human"); manager.requestResume()
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertNull(result.stopHomeProgress)
        assertEquals(0, driver.backs)
    }

    @Test fun cleanupExceptionPreservesInterruptedOutcomeAndNeverSucceeds() {
        val faulty = object : cn.worktool.open.feature.executor.ports.SessionControlPort {
            override fun requestTakeoverPause(source: String) = false
            override fun pauseForHomeNavigation(source: String): cn.worktool.open.feature.executor.ports.HomeNavigationPermit {
                manager.pause(actor = source)
                return object : cn.worktool.open.feature.executor.ports.HomeNavigationPermit {
                    override fun isValid() = true
                    override fun close() { error("synthetic cleanup error") }
                }
            }
        }
        driver.throwBack = true
        val result = runner.execute(CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(faulty)))
        assertInterrupted(result, 1)
        assertTrue(result.errorReason!!.contains("could not be verified"))
    }

    @Test fun cleanupFailureAfterHomeDoesNotReportSuccess() {
        val faulty = object : cn.worktool.open.feature.executor.ports.SessionControlPort {
            override fun requestTakeoverPause(source: String) = false
            override fun pauseForHomeNavigation(source: String): cn.worktool.open.feature.executor.ports.HomeNavigationPermit {
                manager.pause(actor = source)
                return object : cn.worktool.open.feature.executor.ports.HomeNavigationPermit {
                    override fun isValid() = true
                    override fun close() { error("synthetic cleanup error") }
                }
            }
        }
        val result = runner.execute(CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(faulty)))
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertTrue(result.stopHomeProgress!!.homeVerified)
        assertTrue(result.stopHomeProgress!!.remainingStepIds.isEmpty())
        assertTrue(manager.isPaused)
    }

    @Test fun auditFailureAfterPauseRetainsAcquiredEvidence() {
        val auditManager = PauseManager(driver::nowMillis, { error("synthetic private audit error") })
        val auditHub = RuntimePortHub(auditManager, driver::nowMillis, homeNavigationActive = { true })
        val result = CommandRunner(driver, TaskEnginePauseGate(auditManager)).execute(
            CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(auditHub)))
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertTrue(auditManager.isPaused)
        assertTrue(result.stopHomeProgress!!.pauseAcquired)
        assertFalse(result.stopHomeProgress!!.pauseAcquisitionUnknown)
        assertEquals(0, driver.backs)
        var recorded: Boolean? = null
        consumePausedCommand(result, { started, _ -> recorded = started }, { fail("must not defer") })
        assertEquals(true, recorded)
        assertFalse(result.errorReason!!.contains("private"))
    }

    @Test fun acquisitionClockFailureIsUnknownNotFalselyAcquired() {
        val broken = RuntimePortHub(manager, { error("synthetic private clock error") }, homeNavigationActive = { true })
        val result = runner.execute(CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(broken)))
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertFalse(manager.isPaused)
        assertFalse(result.stopHomeProgress!!.pauseAcquired)
        assertTrue(result.stopHomeProgress!!.pauseAcquisitionUnknown)
        assertTrue(result.stopHomeProgress!!.effectUnknown)
        var recorded: Boolean? = null
        consumePausedCommand(result, { started, _ -> recorded = started }, { fail("must not defer") })
        assertEquals(true, recorded)
        assertEquals(0, driver.backs)
        assertFalse(result.errorReason!!.contains("private"))
    }

    @Test fun explicitExternalRecoveryRevokesWithoutCommandRepausing() {
        driver.homeAt = 3
        driver.afterBack = { manager.requestResume(); manager.confirmResume() }
        val result = runner.execute(CommandIntent.StopAndGoHome(), registry)
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertEquals(1, driver.backs)
        assertFalse(manager.isPaused)
        assertTrue(result.stopHomeProgress!!.effectUnknown)
    }

    private fun assertRefusedWithoutDeferral(bound: RuntimePortHub) {
        val result = runner.execute(CommandIntent.StopAndGoHome(), ExecutorRegistry.of(StopAndGoHomeExecutor(bound)))
        assertEquals(ExecutionStatus.PAUSED, result.status)
        assertFalse(manager.isPaused)
        assertNotNull(result.stopHomeProgress)
        assertFalse(result.stopHomeProgress!!.pauseAcquired)
        assertFalse(result.stopHomeProgress!!.pauseAcquisitionUnknown)
        assertFalse(result.stopHomeProgress!!.effectUnknown)
        assertNull(result.pausedBySource)
        assertEquals(0, driver.backs)
        var recorded: Pair<Boolean, String>? = null
        consumePausedCommand(result, { started, outcome -> recorded = started to outcome }, { fail("refused 201 must not defer") })
        assertEquals(false to "", recorded)
    }

    @Test fun defaultUnwiredHubThroughRunnerAndConsumerDoesNotDefer() {
        assertRefusedWithoutDeferral(RuntimePortHub(manager, driver::nowMillis))
    }

    @Test fun stopBeforeAcquisitionThroughRunnerAndConsumerDoesNotDefer() {
        var active = true
        driver.beforeForeground = { active = false }
        assertRefusedWithoutDeferral(RuntimePortHub(manager, driver::nowMillis, homeNavigationActive = { active }))
    }
}
