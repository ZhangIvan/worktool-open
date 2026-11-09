package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fixture.SendTextWorld
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.Assert.*
import org.junit.Test

/** Current production contract: explicitly unavailable, never a synthetic success. */
class SendTextExecutorTest {
    private val registry = ExecutorRegistry.of(SendTextExecutor())
    private fun intent(w: SendTextWorld, at: List<String> = emptyList()) =
        CommandIntent.SendText(w.targetRoom, w.content, at)

    @Test fun `all untrusted page configurations refuse before any UI action`() {
        val worlds = listOf(SendTextWorld(), SendTextWorld(conversationPresent = false),
            SendTextWorld(chatOpens = false), SendTextWorld(withSendButton = false),
            SendTextWorld(sendClickable = false))
        for (world in worlds) {
            val report = CommandRunner(world.driver, world.gate).execute(intent(world), registry)
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, report.errorCode)
            assertEquals(SendTextExecutor.BLOCKED_REASON, report.errorReason)
            assertEquals(SendTextExecutor.BLOCKED_STEP_ID, report.errorStepId)
            assertEquals(RiskLevel.L0, report.riskLevel)
            assertEquals(listOf(SendTextExecutor.BLOCKED_STEP_ID), report.executedSteps.map { it.id })
            assertTrue(world.driver.actionLog.isEmpty())
            assertNull(world.chat.inputNode.textValue)
            assertTrue(world.chat.messageTexts().isEmpty())
        }
    }

    @Test fun `mentions do not create an alternate sending path or leak names`() {
        val world = SendTextWorld()
        val report = CommandRunner(world.driver, world.gate).execute(intent(world, listOf("private-mention")), registry)
        assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, report.errorCode)
        assertFalse(report.toString().contains("private-mention"))
        assertTrue(world.driver.actionLog.isEmpty())
    }

    @Test fun `pause still prevents plan execution`() {
        val world = SendTextWorld()
        world.gate.paused = true
        world.gate.source = "synthetic-takeover"
        val report = CommandRunner(world.driver, world.gate).execute(intent(world), registry)
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals("synthetic-takeover", report.pausedBySource)
        assertTrue(report.executedSteps.isEmpty())
        assertEquals(listOf(SendTextExecutor.BLOCKED_STEP_ID), report.skippedStepIds)
        assertTrue(world.driver.actionLog.isEmpty())
    }

    @Test fun `dry run discloses unavailable capability without reading UI`() {
        val world = SendTextWorld()
        val unreadable = object : UiDriver by world.driver {
            override fun currentRoot(): Nothing = error("dry run must not read UI")
            override fun ensureTargetForeground(): Nothing = error("dry run must not inspect foreground")
        }
        val dry = CommandRunner(unreadable, world.gate).dryRun(intent(world), registry)
        assertEquals(world.targetRoom, dry.target)
        assertEquals(1, dry.plannedSteps.size)
        assertTrue(dry.plannedSteps.single().contains(SendTextExecutor.BLOCKED_REASON))
        assertTrue(dry.paramsSummary.contains("send=NOT_ATTEMPTED"))
        assertFalse(dry.paramsSummary.contains(world.content))
        assertTrue(world.driver.actionLog.isEmpty())
    }

    @Test fun `direct plan invocation also refuses without reading UI`() {
        val world = SendTextWorld()
        val unreadable = object : UiDriver by world.driver {
            override fun currentRoot(): Nothing = error("blocked plan must not read UI")
        }
        val plan = SendTextExecutor().buildPlan(intent(world))
        assertEquals(1, plan.steps.size)
        assertEquals(StepOutcome.Failure(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED,
            SendTextExecutor.BLOCKED_REASON), plan.steps.single().action(unreadable))
        assertTrue(world.driver.actionLog.isEmpty())
    }

    @Test fun `every shipped registry exposes the same blocked 203 plan`() {
        val bindings = cn.worktool.open.feature.executor.fake.testBindings()
        val registries = listOf(ExecutorRegistry.defaultP0(),
            ExecutorRegistry.defaultFirstBatch(bindings.querySink, bindings.files),
            ExecutorRegistry.defaultFullBatch(bindings))
        for (registered in registries) {
            val world = SendTextWorld()
            assertTrue(registered.executorFor(203) is SendTextExecutor)
            val report = CommandRunner(world.driver, world.gate).execute(intent(world), registered)
            assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, report.errorCode)
            assertEquals(SendTextExecutor.BLOCKED_REASON, report.errorReason)
            assertTrue(world.driver.actionLog.isEmpty())
        }
    }
}
