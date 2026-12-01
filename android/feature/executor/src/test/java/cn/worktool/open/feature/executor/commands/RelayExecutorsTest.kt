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
import cn.worktool.open.feature.executor.fixture.ForwardPickerFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MessageMenuFixture
import cn.worktool.open.feature.executor.fixture.MultiSelectFixture
import cn.worktool.open.feature.executor.fixture.RichChatFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 205/227/228 转发族执行器场景（docs/10 B2，L1）：
 * 成功 / 接收人不可见（failList）/ 模式按钮分流（逐条 vs 合并）/ 暂停拦截 / 干跑。
 */
class RelayExecutorsTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val sink = RecordingBatchSink()
    private val clock = FakeClock()
    private val gate = FakePauseGate()

    private val quotedSender = "甲仑"
    private val quotedContent = "美团"

    /** 205 世界：源群含甲仑发的「美团」；转发面板含接收人「仑哥」。
     *  confirmedDelivered=true：确认后进入接收人会话且转发消息已上屏（正例）；
     *  false：确认后进入接收人会话但消息未上屏（批 B 反例：发送≠上屏）。 */
    private fun relayWorld(receivers: List<String> = listOf("仑哥"), confirmedDelivered: Boolean = true, remainInSource: Boolean = false): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("美团小程序转发群", "其他群"))
        val chat = RichChatFixture(title = "美团小程序转发群", bubbles = listOf(quotedSender to quotedContent))
        val menu = MessageMenuFixture(items = setOf("转发"))
        val picker = ForwardPickerFixture(receivers = receivers)
        return FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("美团小程序转发群")) { push(chat.screen) }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["转发"]?.let { relay -> onClick(menu.screen, relay) { push(picker.screen) } }
            picker.receiverNodes.values.forEach { r ->
                onClick(picker.screen, r) { /* 勾选接收人（停留面板） */ }
            }
            // 确认转发后进入接收人会话（企微转发确认后的常见落位；JVM 逐接收人
            // 独立流建模=单接收人场景）；上屏与否由 confirmedDelivered 控制批 B 正反例。
            val receiverChat = RichChatFixture(
                title = receivers.firstOrNull() ?: "仑哥",
                bubbles = if (confirmedDelivered) listOf(quotedSender to quotedContent) else emptyList(),
            )
            onClick(picker.screen, picker.confirmNode!!) { push(if (remainInSource) chat.screen else receiverChat.screen) }
        }
    }

    private fun relayIntent(receivers: List<String> = listOf("仑哥")) = CommandIntent.RelayMessage(
        sourceRooms = listOf("美团小程序转发群"),
        quotedSender = quotedSender,
        quotedContent = quotedContent,
        quotedTextType = 7,
        receivers = receivers,
        extraText = "附加留言",
    )

    @Test
    fun `205成功-长按转发选择接收人确认`() {
        val driver = relayWorld()
        val registry = dormantSendActionsRegistry(RelayMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(relayIntent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        val outcome = sink.batches.single().second.single()
        assertEquals("美团小程序转发群→仑哥", outcome.target)
        assertTrue(!outcome.succeeded)
    }

    @Test
    fun `205负例-接收人不可见记败`() {
        val driver = relayWorld(receivers = emptyList())
        val registry = dormantSendActionsRegistry(RelayMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(relayIntent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, outcome.errorCode)
    }

    /** C1 批 B 反例：确认后接收会话未见转发正文 → VERIFY_FAILED（旧代码止于 confirm 冒充成功）。 */
    @Test
    fun `205负例-确认后未上屏记败`() {
        val driver = relayWorld(confirmedDelivered = false)
        val registry = dormantSendActionsRegistry(RelayMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(relayIntent(), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        val outcome = sink.batches.single().second.single()
        assertTrue("发送后列表无该消息必须失败", !outcome.succeeded)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, outcome.errorCode)
        assertTrue("失败原因=发送后未见上屏", outcome.reason.orEmpty().contains("转发结果未知"))
        assertTrue("确认动作确实发生过（失败归因于后验，不是未执行）",
            driver.actionLog.any { it.startsWith("click") && it.contains("relay_picker_confirm") })
    }

    @Test
    fun `205暂停拦截-零副作用`() {
        val driver = relayWorld()
        val registry = dormantSendActionsRegistry(RelayMessageExecutor(sink, timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(relayIntent(), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, sink.batches.size)
    }

    @Test
    fun `205干跑-零动作零矩阵`() {
        val driver = relayWorld()
        val registry = dormantSendActionsRegistry(RelayMessageExecutor(sink, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(relayIntent(), registry)
        assertEquals(CommandIntent.RelayMessage(listOf("a"), "s", "c", 1, listOf("r")).commandType, dry.commandType)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, sink.batches.size)
    }

    // ---- 227/228 ----

    private val relayMessages = listOf(
        CommandIntent.RelayItem("第一条", 1),
        CommandIntent.RelayItem("第二条", 1),
    )

    /** 227/228 世界：源群 2 条消息；多选面板 + 模式按钮 + 转发面板。 */
    private fun relayBatchWorld(pagesBeforeTarget: Int = 0): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("源群A", "其他群"))
        val chat = RichChatFixture(
            title = "源群A",
            bubbles = listOf("张三" to "第一条", "李四" to "第二条"),
        )
        val menu = MessageMenuFixture(items = setOf("多选"))
        val multi = MultiSelectFixture(messages = listOf("第一条", "第二条"))
        val picker = ForwardPickerFixture(receivers = listOf("仑哥"))
        val pages = List(pagesBeforeTarget) { RichChatFixture("源群A", listOf("张三" to "其他消息")) } + chat
        return FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("源群A")) { push(pages.first().screen) }
            pages.zipWithNext().forEach { (page, older) ->
                onScroll(page.screen, page.messageList) { push(older.screen) }
            }
            onScrollResult(chat.screen, chat.messageList) { false }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["多选"]?.let { item -> onClick(menu.screen, item) { push(multi.screen) } }
            multi.messageNodes.values.forEach { m -> onClick(multi.screen, m) { /* 勾选 */ } }
            multi.modeNodes.values.forEach { mode ->
                onClick(multi.screen, mode) { push(picker.screen) }
            }
            picker.receiverNodes.values.forEach { r -> onClick(picker.screen, r) { } }
            onClick(picker.screen, picker.confirmNode!!) { pop() }
        }
    }

    @Test
    fun `227校准闸-进多选点模式按钮后-点接收人之前 fail-closed`() {
        // 2026-12-01 审计四轮：转发面板点接收人是否即发未取证——校准前不点接收人
        val driver = relayBatchWorld()
        val registry = dormantSendActionsRegistry(RelayMultiMessageExecutor(sink, timeouts = timeouts))
        val intent = CommandIntent.RelayMultiMessage(
            sourceRooms = listOf("源群A"),
            messages = relayMessages,
            receivers = listOf("仑哥"),
        )
        val report = CommandRunner(driver, gate).execute(intent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(RiskLevel.L1, report.riskLevel)
        assertTrue("止于闸", report.errorReason.orEmpty().contains("转发面板点接收人是否即发未取证"))
        assertTrue("模式按钮已点（面板页已到达）", report.executedSteps.any { it.id.startsWith("mode-") })
        assertTrue("不得点接收人", driver.actionLog.none { it.contains("仑哥") && it.startsWith("click(") })
        assertTrue(!sink.batches.single().second.single().succeeded)
    }

    @Test
    fun `228校准闸-合并转发同样止于点接收人之前（模式按钮分流已到达）`() {
        val driver = relayBatchWorld(pagesBeforeTarget = 3)
        val registry = dormantSendActionsRegistry(RelayMergeMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.RelayMergeMessage(listOf("源群A"), relayMessages, listOf("仑哥")),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(3, driver.actionLog.count { it.startsWith("scroll(") && "BACKWARD" in it })
        assertTrue(report.errorReason.orEmpty().contains("转发面板点接收人是否即发未取证"))
        assertTrue(report.executedSteps.any { it.id.startsWith("mode-") && it.id.contains("合并") })
        assertTrue(driver.actionLog.none { it.contains("仑哥") && it.startsWith("click(") })
        assertTrue(!sink.batches.single().second.single().succeeded)
    }

    @Test
    fun `227翻到最早页仍找不到首条则停止`() {
        val driver = relayBatchWorld(pagesBeforeTarget = 1)
        val registry = dormantSendActionsRegistry(RelayMultiMessageExecutor(sink, timeouts = timeouts))
        val intent = CommandIntent.RelayMultiMessage(
            listOf("源群A"), listOf(CommandIntent.RelayItem("未出现", 1)), listOf("仑哥"),
        )
        val report = CommandRunner(driver, gate).execute(intent, registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertTrue(report.errorReason.orEmpty().contains("首条待转发消息未找到"))
        assertEquals(2, driver.actionLog.count { it.startsWith("scroll(") && "BACKWARD" in it })
        assertTrue(driver.actionLog.none { it.startsWith("longclick(") || "仑哥" in it })
    }

    @Test
    fun `227负例-模式按钮缺失记败`() {
        val home = HomeFixture(conversations = listOf("源群A"))
        val chat = RichChatFixture(title = "源群A", bubbles = listOf("张三" to "第一条", "李四" to "第二条"))
        val menu = MessageMenuFixture(items = setOf("多选"))
        // 多选面板缺模式按钮
        val multi = MultiSelectFixture(messages = listOf("第一条", "第二条"), modes = emptySet())
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("源群A")) { push(chat.screen) }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["多选"]?.let { item -> onClick(menu.screen, item) { push(multi.screen) } }
            multi.messageNodes.values.forEach { m -> onClick(multi.screen, m) { } }
            onClick(multi.screen, multi.confirmNode) { pop() }
        }
        val registry = dormantSendActionsRegistry(RelayMultiMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.RelayMultiMessage(listOf("源群A"), relayMessages, listOf("仑哥")),
            registry,
        )

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertTrue(!sink.batches.single().second.single().succeeded)
    }

    @Test
    fun `227暂停拦截-零副作用`() {
        val driver = relayBatchWorld()
        val registry = dormantSendActionsRegistry(RelayMultiMessageExecutor(sink, timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.RelayMultiMessage(listOf("源群A"), relayMessages, listOf("仑哥")),
            registry,
        )
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
    }

    @Test
    fun `228负例-接收人不可见记败`() {
        val home = HomeFixture(conversations = listOf("源群A"))
        val chat = RichChatFixture(title = "源群A", bubbles = listOf("张三" to "第一条"))
        val menu = MessageMenuFixture(items = setOf("多选"))
        val multi = MultiSelectFixture(messages = listOf("第一条"))
        val picker = ForwardPickerFixture(receivers = emptyList())
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("源群A")) { push(chat.screen) }
            chat.bubbleNodes.forEach { bubble -> onClick(chat.screen, bubble) { push(menu.screen) } }
            menu.itemNodes["多选"]?.let { item -> onClick(menu.screen, item) { push(multi.screen) } }
            multi.messageNodes.values.forEach { m -> onClick(multi.screen, m) { } }
            multi.modeNodes.values.forEach { mode -> onClick(multi.screen, mode) { push(picker.screen) } }
        }
        val registry = dormantSendActionsRegistry(RelayMergeMessageExecutor(sink, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.RelayMergeMessage(listOf("源群A"), relayMessages, listOf("陌生人")),
            registry,
        )

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertTrue(!sink.batches.single().second.single().succeeded)
    }

    @Test
    fun `228干跑-零动作`() {
        val driver = relayBatchWorld()
        val registry = dormantSendActionsRegistry(RelayMergeMessageExecutor(sink, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(
            CommandIntent.RelayMergeMessage(listOf("源群A"), relayMessages, listOf("仑哥")),
            registry,
        )
        assertEquals(0, driver.actionLog.size)
        assertTrue(dry.plannedSteps.isNotEmpty())
    }
    @Test
    fun `205 original source text after confirmation must not prove recipient send`() {
        val driver=relayWorld(remainInSource=true)
        val report=CommandRunner(driver,gate).execute(relayIntent(),dormantSendActionsRegistry(RelayMessageExecutor(sink,timeouts=timeouts)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        val outcome=sink.batches.single().second.single()
        assertTrue(!outcome.succeeded)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED,outcome.errorCode)
        assertTrue(outcome.reason.orEmpty().contains("不得自动重试"))
    }

}
