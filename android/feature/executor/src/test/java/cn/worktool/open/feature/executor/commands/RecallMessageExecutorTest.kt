/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingBatchSink
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MessageMenuFixture
import cn.worktool.open.feature.executor.fixture.RichChatFixture
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 226 RECALL_MESSAGE 执行器场景（docs/10 B2，L1）：
 * 成功（撤回提示上屏）/ 消息不存在 / 超撤回窗（菜单无「撤回」项）/ 暂停拦截 / 干跑。
 */
class RecallMessageExecutorTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val sink = RecordingBatchSink()
    private val clock = FakeClock()
    private val gate = FakePauseGate()
    private val registry = ExecutorRegistry.of(RecallMessageExecutor(sink, timeouts = timeouts))

    /** [withRecallMenu]=false 模拟超撤回时间窗（长按菜单无「撤回」项）。 */
    private fun world(withMessage: Boolean = true, withRecallMenu: Boolean = true): Triple<FakeUiDriver, RichChatFixture, FakeExecutorNodeHolder> {
        val home = HomeFixture(conversations = listOf("测试群007", "其他群"))
        val chat = RichChatFixture(
            title = "测试群007",
            bubbles = if (withMessage) listOf("机器人" to "你好~") else emptyList(),
        )
        val menu = MessageMenuFixture(items = if (withRecallMenu) setOf("撤回") else emptySet())
        val recallNotice = fakeNode(text = "机器人撤回了一条消息", cls = TEXT_VIEW)
        val holder = FakeExecutorNodeHolder(recallNotice)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群007")) { push(chat.screen) }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["撤回"]?.let { recall ->
                onClick(menu.screen, recall) {
                    chat.screen.root.add(recallNotice)
                    pop()
                }
            }
        }
        return Triple(driver, chat, holder)
    }

    private class FakeExecutorNodeHolder(val node: cn.worktool.open.feature.executor.fake.FakeExecutorNode)

    private fun intent() = CommandIntent.RecallMessage(
        targets = listOf("测试群007"),
        originalContent = "你好~",
        textType = 1,
    )

    @Test
    fun `成功-长按撤回且提示上屏`() {
        val (driver, chat, holder) = world()
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L1, report.riskLevel)
        assertTrue("撤回提示上屏", holder.node.parent != null)
        assertTrue(sink.batches.single().second.single().succeeded)
    }

    @Test
    fun `负例-消息不存在记败`() {
        val (driver, _, _) = world(withMessage = false)
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, outcome.errorCode)
    }

    @Test
    fun `负例-超撤回窗菜单无撤回项`() {
        val (driver, _, _) = world(withRecallMenu = false)
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertTrue(outcome.reason.orEmpty().contains("撤回"))
    }

    @Test
    fun `暂停拦截-零副作用`() {
        val (driver, _, _) = world()
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, sink.batches.size)
    }

    @Test
    fun `干跑-零动作`() {
        val (driver, _, _) = world()
        val dry = CommandRunner(driver, gate).dryRun(intent(), registry)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, sink.batches.size)
        assertTrue(dry.plannedSteps.isNotEmpty())
    }

    // ---- 裁决 A-226 characterization（2026-11-12 冻结：originalContent=待撤回消息原文文本）----
    // 端侧零代码变更：以下用例锚定既有实现行为，防契约回漂。

    /** 锚定①：按**原文文本**定位气泡，非任何 ID——文档漂移形态的 messageId 值不命中。 */
    @Test
    fun `锚定-原文文本定位-messageId值不命中`() {
        val (driver, _, _) = world(withMessage = true) // 气泡原文「你好~」在屏
        val drifted = intent().copy(originalContent = "被撤回消息ID") // 文档漂移 example 原值（A-226 查证）
        val report = CommandRunner(driver, gate).execute(drifted, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, outcome.errorCode)
        assertEquals(0, driver.actionLog.count { it.startsWith("longclick") })
    }

    /** 锚定②：同原文多消息 → 定位**首个命中**气泡（既有行为，A-226 如实登记不改）。 */
    @Test
    fun `锚定-同原文多消息定位首个命中`() {
        val home = HomeFixture(conversations = listOf("测试群007", "其他群"))
        val chat = RichChatFixture(
            title = "测试群007",
            bubbles = listOf("机器人" to "你好~", "机器人" to "你好~"), // 同原文两条
        )
        // 撤回能力只挂在**首条**气泡上：第二条走「长按菜单无撤回项」分支（STEP_TIMEOUT）。
        val menuFirst = MessageMenuFixture(items = setOf("撤回"))
        val menuSecond = MessageMenuFixture(items = emptySet())
        val recallNotice = fakeNode(text = "机器人撤回了一条消息", cls = TEXT_VIEW)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群007")) { push(chat.screen) }
            onClick(chat.screen, chat.bubbleNodes[0]) { push(menuFirst.screen) }
            onClick(chat.screen, chat.bubbleNodes[1]) { push(menuSecond.screen) }
            menuFirst.itemNodes["撤回"]?.let { recall ->
                onClick(menuFirst.screen, recall) {
                    chat.screen.root.add(recallNotice)
                    pop()
                }
            }
        }

        val report = CommandRunner(driver, gate).execute(intent(), registry)

        // 命中首条 = 成功路径（若实现改取第二条，此处将因无撤回菜单而 FAILED——行为锚定）。
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertTrue("撤回提示上屏（首条气泡被撤回）", recallNotice.parent != null)
        assertTrue(sink.batches.single().second.single().succeeded)
        assertEquals("仅一次长按（单个目标单次定位撤回）", 1, driver.actionLog.count { it.startsWith("longclick") })
    }

    /** 锚定③：撤回点击后系统提示未上屏 → 后验失败 = VERIFY_FAILED 语义。 */
    @Test
    fun `锚定-撤回提示未上屏记VERIFY_FAILED`() {
        val home = HomeFixture(conversations = listOf("测试群007", "其他群"))
        val chat = RichChatFixture(
            title = "测试群007",
            bubbles = listOf("机器人" to "你好~"),
        )
        val menu = MessageMenuFixture(items = setOf("撤回"))
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群007")) { push(chat.screen) }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["撤回"]?.let { recall ->
                onClick(menu.screen, recall) { pop() } // 点击撤回成功但**系统提示永不上屏**
            }
        }

        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, outcome.errorCode)
        assertTrue(outcome.reason.orEmpty().contains("撤回提示"))
    }
}
