package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Real plans and runner; synthetic UI only. No device, transport, or retry scheduler. */
@RunWith(Parameterized::class)
class BatchTargetIsolationTest(private val type: Int) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "command={0}")
        fun commands() = listOf(arrayOf(229), arrayOf(238))
    }

    private val sink = RecordingBatchSink()
    private val gate = FakePauseGate()
    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val registry get() = ExecutorRegistry.of(
        SendMultiMessageExecutor(sink, timeouts = timeouts),
        SendBatchTextExecutor(sink, timeouts = timeouts),
    )
    private fun intent(targets: List<String>): CommandIntent = if (type == 229)
        CommandIntent.SendMultiMessage(
            listOf("t1", "t2").map { CommandIntent.OutboundMessage(textType = 1, content = it) }, targets,
        ) else CommandIntent.SendBatchText(targets, listOf("t1", "t2"))

    private fun world(names: List<String>): Pair<FakeUiDriver, Map<String, ChatFixture>> {
        val home = HomeFixture(conversations = names)
        val chats = names.associateWith { ChatFixture(title = it) }
        val driver = FakeUiDriver().apply {
            show(home.screen)
            names.forEach { name ->
                onClick(home.screen, home.conversationNodes.getValue(name)) { push(chats.getValue(name).screen) }
                onClick(chats.getValue(name).screen, chats.getValue(name).sendNode!!) {
                    chats.getValue(name).commitInputAsMessage()
                }
            }
        }
        return driver to chats
    }

    private fun assertMatrix(targets: List<String>, success: List<Boolean>) {
        val (actualType, cells) = sink.batches.single()
        assertEquals(type, actualType)
        assertEquals(targets.flatMap { listOf(it, it) }, cells.map { it.target })
        assertEquals(targets.flatMap { listOf("1", "2") }, cells.map { it.cell })
        assertEquals(success.flatMap { listOf(it, it) }, cells.map { it.succeeded })
    }

    @Test fun firstNavigationFailureDoesNotSkipSecondTarget() {
        val (driver, chats) = world(listOf("B"))
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertMatrix(listOf("A", "B"), listOf(false, true))
        assertEquals(listOf("t1", "t2"), chats.getValue("B").messageTexts())
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, sink.batches.single().second.first().errorCode)
    }

    @Test fun allNavigationFailuresKeepTheirOwnTargetNames() {
        val (driver, _) = world(emptyList())
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B", "C")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertMatrix(listOf("A", "B", "C"), listOf(false, false, false))
        assertTrue(driver.actionLog.none { it.startsWith("input(") })
    }

    @Test fun failureBetweenSuccessfulTargetsDoesNotPoisonLaterTarget() {
        val (driver, chats) = world(listOf("A", "C"))
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B", "C")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertMatrix(listOf("A", "B", "C"), listOf(true, false, true))
        chats.values.forEach { assertEquals(listOf("t1", "t2"), it.messageTexts()) }
    }

    @Test fun allSuccessPreservesExactCellCounts() {
        val (driver, chats) = world(listOf("A", "B"))
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertMatrix(listOf("A", "B"), listOf(true, true))
        chats.values.forEach { assertEquals(listOf("t1", "t2"), it.messageTexts()) }
    }

    @Test fun exceptionAfterSendStopsWithoutRetryOrLaterTarget() {
        val (fake, chats) = world(listOf("A", "B"))
        var sendAttempts = 0
        val driver = object : UiDriver by fake {
            override fun click(node: UiNode): Boolean {
                if (node === chats.getValue("A").sendNode) {
                    sendAttempts++
                    fake.click(node) // Side effect happened, but its outcome is now uncertain.
                    throw IllegalStateException("synthetic post-click failure")
                }
                return fake.click(node)
            }
        }
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR, report.errorCode)
        assertEquals("send-1-A", report.errorStepId)
        assertEquals(1, sendAttempts)
        assertEquals(listOf("t1"), chats.getValue("A").messageTexts())
        assertTrue(chats.getValue("B").messageTexts().isEmpty())
        assertTrue(sink.batches.isEmpty())
    }

    @Test fun chatReadinessFailureDoesNotSkipNextTarget() {
        val (driver, chats) = world(listOf("A", "B"))
        chats.getValue("A").inputNode.detachFromParent()
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertMatrix(listOf("A", "B"), listOf(false, true))
        assertTrue(chats.getValue("A").messageTexts().isEmpty())
        assertEquals(listOf("t1", "t2"), chats.getValue("B").messageTexts())
    }

    @Test fun rejectedCellDoesNotPoisonNextCellOrTarget() {
        val (fake, chats) = world(listOf("A", "B"))
        var attempts = 0
        val driver = object : UiDriver by fake {
            override fun click(node: UiNode): Boolean {
                if (node === chats.getValue("A").sendNode && ++attempts == 1) return false
                return fake.click(node)
            }
        }
        val report = CommandRunner(driver, gate).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        val cells = sink.batches.single().second
        assertEquals(listOf("A", "A", "B", "B"), cells.map { it.target })
        assertEquals(listOf("1", "2", "1", "2"), cells.map { it.cell })
        assertEquals(listOf(false, true, true, true), cells.map { it.succeeded })
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, cells.first().errorCode)
        assertEquals(2, attempts) // One call per distinct cell, no retry of t1.
        assertEquals(listOf("t2"), chats.getValue("A").messageTexts())
        assertEquals(listOf("t1", "t2"), chats.getValue("B").messageTexts())
    }

    @Test fun pauseAfterFailedTargetBlocksNextOpenWithoutErasingExecutedSteps() {
        val (driver, chats) = world(listOf("A", "B"))
        chats.getValue("A").inputNode.detachFromParent()
        val pauseAfterTimeout = object : PauseManager by gate {
            override fun isPaused(): Boolean = driver.actionLog.any { it.startsWith("sleep(") }
        }
        val report = CommandRunner(driver, pauseAfterTimeout).execute(intent(listOf("A", "B")), registry)
        assertEquals(ExecutionStatus.PAUSED, report.status)
        // 2026-11-29 进页校准后：open 步自己会等输入框（捷径进页校验），会话页没有输入框时等待里的 sleep 先触发暂停门——
        // open-A 记为已执行、整单 PAUSED、await-chat 不再到达；已执行步骤仍保留、open-B 仍被暂停门挡住。
        assertEquals(listOf("open-A"), report.executedSteps.map { it.id })
        assertNull(report.errorStepId)
        assertTrue("open-B" in report.skippedStepIds)
        assertTrue(chats.values.all { it.messageTexts().isEmpty() })
        assertTrue(sink.batches.isEmpty())
    }
    @Test fun pausedAndDryRunNeverNavigateOrEmit() {
        val (driver, _) = world(listOf("B"))
        val runner = CommandRunner(driver, gate)
        runner.dryRun(intent(listOf("A", "B")), registry)
        gate.paused = true
        assertEquals(ExecutionStatus.PAUSED, runner.execute(intent(listOf("A", "B")), registry).status)
        assertTrue(driver.actionLog.isEmpty())
        assertTrue(sink.batches.isEmpty())
    }
}
