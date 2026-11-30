/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingBatchSink
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MessageMenuFixture
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.fixture.RichChatFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 204 REPLY_MESSAGE 执行器场景（docs/10 B2）：
 * 成功（引用回复上屏）/ 引用目标缺失（部分成功矩阵）/ 暂停拦截 / 干跑。
 */
class ReplyMessageExecutorTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val sink = RecordingBatchSink()
    private val clock = FakeClock()
    private val gate = FakePauseGate()

    private val registry = ExecutorRegistry.of(ReplyMessageExecutor(sink, timeouts = timeouts))

    /** 世界：会话「测试群A」含 张三 发的「你好」。 */
    private fun world(
        conversations: List<String> = listOf("测试群A", "其他群"),
        bubbles: List<Pair<String, String>> = listOf("张三" to "你好"),
        menuItems: Set<String> = setOf("引用", "转发", "撤回", "多选"),
        replyLabel: String = "引用",
    ): Triple<FakeUiDriver, RichChatFixture, HomeFixture> {
        val home = HomeFixture(conversations = conversations)
        val chat = RichChatFixture(title = "测试群A", bubbles = bubbles)
        // 2026-11-30 真机（企微 5.0.13）：入向消息长按菜单项叫「引用」；旧版叫「回复」
        val menu = MessageMenuFixture(items = menuItems)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            home.conversationNodes["测试群A"]?.let { node ->
                onClick(home.screen, node) { push(chat.screen) }
            }
            chat.bubbleNodes.forEach { bubble ->
                onClick(chat.screen, bubble) { push(menu.screen) }
            }
            menu.itemNodes[replyLabel]?.let { reply ->
                onClick(menu.screen, reply) { pop() }
            }
            onClick(chat.screen, chat.sendNode) { chat.commitInputAsMessage() }
        }
        return Triple(driver, chat, home)
    }

    private fun intent(targets: List<String> = listOf("测试群A")) = CommandIntent.ReplyMessage(
        targets = targets,
        quotedSender = "张三",
        quotedContent = "你好",
        quotedTextType = 1,
        content = "收到，明天处理",
    )

    @Test
    fun `成功-定位引用消息并回复上屏`() {
        val (driver, chat, _) = world()
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        assertTrue("回复应上屏", chat.bubbleContents().contains("收到，明天处理"))
        val outcomes = sink.batches.single().second
        assertEquals(1, outcomes.size)
        assertTrue(outcomes.single().succeeded)
        assertTrue(driver.actionLog.any { it.startsWith("longclick(") })
    }

    @Test
    fun `旧版菜单项「回复」兜底命中-同样成功`() {
        val (driver, _, _) = world(menuItems = setOf("回复", "转发"), replyLabel = "回复")
        val report = CommandRunner(driver, FakePauseGate()).execute(intent(), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
    }

    @Test
    fun `被引用消息在可视区外-向更早翻页后命中并回复`() {
        // 2026-11-30 真机：进页停在最新，被引用的 11-26 消息要翻 3 页；旧实现只看可视区 → 必失败
        val (driver, chat, _) = world()
        val bubble = chat.bubbleNodes.single()
        var row: FakeExecutorNode = bubble
        while (row.parent !== chat.messageList) row = row.parent as FakeExecutorNode
        chat.messageList.children.remove(row) // 初始不可见（在可视区外）
        driver.onScroll(chat.screen, chat.messageList) { chat.messageList.children.add(row) }
        val report = CommandRunner(driver, FakePauseGate()).execute(intent(), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals("恰好翻一页", 1, driver.actionLog.count { it.startsWith("scroll(") && it.endsWith("BACKWARD)") })
    }

    @Test
    fun `翻到顶仍找不到被引用消息-如实失败且不发送`() {
        val (driver, chat, _) = world()
        val bubble = chat.bubbleNodes.single()
        var row: FakeExecutorNode = bubble
        while (row.parent !== chat.messageList) row = row.parent as FakeExecutorNode
        chat.messageList.children.remove(row)
        // 容器滚动被拒（到顶）：只滚一次即停（审计二轮：此前靠 24 次上限收敛，注释与事实不符）
        driver.onScrollResult(chat.screen, chat.messageList) { false }
        val report = CommandRunner(driver, FakePauseGate()).execute(intent(), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("滚动被拒即停：恰好一次", 1, driver.actionLog.count { it.startsWith("scroll(") })
        assertTrue("不得发送", driver.actionLog.none { it.startsWith("click(") && it.contains("发送") })
        assertTrue("不得长按任何气泡", driver.actionLog.none { it.startsWith("longClick(") || it.startsWith("long_click(") })
    }

    @Test
    fun `翻页后消息晚一拍渲染-短等待内命中`() {
        // 真机：滚动动画后列表才渲染；翻页等待是 1s 级的短等待，不是 5s
        val (driver, chat, _) = world()
        val bubble = chat.bubbleNodes.single()
        var row: FakeExecutorNode = bubble
        while (row.parent !== chat.messageList) row = row.parent as FakeExecutorNode
        chat.messageList.children.remove(row)
        var polls = 0
        driver.onScrollResult(chat.screen, chat.messageList) { polls += 1; if (polls >= 2) chat.messageList.children.add(row); true }
        val report = CommandRunner(driver, FakePauseGate()).execute(intent(), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
    }

    @Test
    fun `翻页查找被中断-报中断而不是未找到`() {
        val (driver, chat, _) = world()
        val bubble = chat.bubbleNodes.single()
        var row: FakeExecutorNode = bubble
        while (row.parent !== chat.messageList) row = row.parent as FakeExecutorNode
        chat.messageList.children.remove(row)
        driver.onAfterAction = { if (driver.actionLog.last().startsWith("scroll(")) Thread.currentThread().interrupt() }
        val report = CommandRunner(driver, FakePauseGate()).execute(intent(), registry)
        Thread.interrupted().let { } // 清标志，避免污染后续用例
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertNotEquals("中断不得伪装成未找到", ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
    }

    @Test
    fun `引用目标缺失-该目标记败且不中断后续目标`() {
        // 会话存在但气泡发送人不匹配（李四发的）
        val (driver, chat, _) = world(bubbles = listOf("李四" to "你好"))
        val report = CommandRunner(driver, gate).execute(intent(targets = listOf("测试群A", "测试群A")), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcomes = sink.batches.single().second
        assertEquals("两目标各记一败（矩阵不压平）", 2, outcomes.size)
        assertTrue(outcomes.all { !it.succeeded })
        assertTrue("零输入动作", chat.inputNode?.textValue == null)
    }

    @Test
    fun `会话缺失-进房级失败记败不中断`() {
        val (driver, _, _) = world(conversations = listOf("其他群"))
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertEquals("测试群A", outcome.target)
        assertTrue(!outcome.succeeded)
    }

    @Test
    fun `暂停拦截-执行前已暂停则零副作用`() {
        val (driver, chat, _) = world()
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(intent(), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
        assertEquals("零矩阵外发", 0, sink.batches.size)
        assertTrue("回复未上屏", chat.bubbleContents().none { it?.contains("收到") == true })
    }

    @Test
    fun `干跑-产出计划且零界面动作零矩阵`() {
        val (driver, _, _) = world()
        val dry = CommandRunner(driver, gate).dryRun(intent(), registry)

        assertEquals(CommandIntent.ReplyMessage(listOf("x"), "a", "b", 1, "c").commandType, dry.commandType)
        assertEquals("每目标 7 步 + 末步 1 = 8", 8, dry.plannedSteps.size)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, sink.batches.size)
    }
}
