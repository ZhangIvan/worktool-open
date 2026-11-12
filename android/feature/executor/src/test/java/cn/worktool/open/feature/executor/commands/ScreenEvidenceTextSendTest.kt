/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.SearchPageFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G5 全功能交付（用户裁决）：203 屏证据适配器（ScreenEvidenceTextSend）JVM 行为矩阵
 * （夹具样式对齐 RelayMessageExecutor/RecallMessageExecutor 车道）：
 *
 * ① 无适配器 = 101004 阻断（既有语义，SendTextExecutor 零行为变化）；
 * ② 可见文本不是可信新消息证据，保持 UNKNOWN / FAILED（回执语义仍只证本地，不承诺送达）；
 * ③ 有适配器 + 列表无消息 = VERIFY_FAILED（原「冒充成功」模式已不可能）；
 * ④ 会话不在列表 → CommonSteps.openConversation 搜索兜底路径；
 * 另：无 durable claim 拒绝（零动作）、claim 后权限过期如实 UNKNOWN、@提及不辟旁路、
 * 一次性（one-shot）不重发。
 */
class ScreenEvidenceTextSendTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val gate = FakePauseGate()

    /** 可编排的 durable-claim 授权假件：claim 一次性；act 按阶段预算模拟会话权限过期。 */
    private class FakeClaimAuthority(
        var allowClaim: Boolean = true,
        /** 允许执行的 act 阶段数（导航=1，聚焦=2，输入=3，发送=4，后验=5）；越界=null（权限过期）。 */
        var phaseBudget: Int = Int.MAX_VALUE,
    ) : ClaimedSendAuthority {
        var claims = 0
        var acts = 0
        var lastClaimedIntent: CommandIntent.SendText? = null
        override fun claim(intent: CommandIntent.SendText): Boolean {
            claims++
            lastClaimedIntent = intent
            return allowClaim
        }
        override fun <T : Any> act(action: () -> T): T? {
            if (acts >= phaseBudget) return null
            acts++
            return action()
        }
    }

    private fun intent(target: String = "外部群测试群", content: String = "您好，WorkTool-Open 协议测试消息") =
        CommandIntent.SendText(target, content, emptyList())

    private fun registry(sender: TextSendEvidence?, observed: (TextSendResult) -> Unit = {}) =
        ExecutorRegistry.of(SendTextExecutor(timeouts = timeouts, trustedSend = sender, observed = observed))

    /** 标准世界：会话在列表 + 聊天页 + 发送生效（输入落为上屏 TextView 并清草稿）。 */
    private fun world(
        conversationInList: Boolean = true,
        commitSend: Boolean = true,
        target: String = "外部群测试群",
    ): Triple<FakeUiDriver, ChatFixture, FakeClaimAuthority> {
        val clock = FakeClock()
        val home = HomeFixture(
            conversations = if (conversationInList) listOf(target, "工作群") else listOf("工作群"),
            withSearchEntry = !conversationInList,
        )
        val chat = ChatFixture(title = target)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            home.conversationNodes[target]?.let { node ->
                onClick(home.screen, node) { push(chat.screen) }
            }
            chat.sendNode?.let { send ->
                onClick(chat.screen, send) { if (commitSend) chat.commitInputAsMessage() }
            }
        }
        return Triple(driver, chat, FakeClaimAuthority())
    }

    // ---- ① 无适配器 = 101004 阻断（既有语义锚定）----

    @Test
    fun `①无适配器-默认阻断101004零动作`() {
        val (driver, chat, _) = world()
        val report = CommandRunner(driver, gate).execute(intent(), registry(sender = null))

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, report.errorCode)
        assertEquals(SendTextExecutor.BLOCKED_REASON, report.errorReason)
        assertEquals(SendTextExecutor.BLOCKED_STEP_ID, report.errorStepId)
        assertEquals(RiskLevel.L0, report.riskLevel)
        assertTrue(driver.actionLog.isEmpty())
        assertNull(chat.inputNode.textValue)
        assertTrue(chat.messageTexts().isEmpty())
    }

    // ---- ② 可见文本不是可信新消息证据，保持 UNKNOWN / FAILED ----

    @Test
    fun `②适配器可见文本仍UNKNOWN不冒充新消息`() {
        val (driver, chat, authority) = world()
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(intent(), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(SendObservation.UNKNOWN, observed?.observation)
        assertTrue("回执语义如实：recipient delivery unknown", observed?.reason.orEmpty().contains("recipient delivery unknown"))
        assertEquals("消息应上屏", listOf(intent().content), chat.messageTexts())
        assertTrue("发送应经输入框+发送按钮", driver.actionLog.any { it.startsWith("input(") })
        assertEquals("durable claim 恰好一次", 1, authority.claims)
    }

    // ---- ③ 有适配器 + 列表无消息 = VERIFY_FAILED（原冒充成功模式已不可能）----

    @Test
    fun `③适配器上屏失败-VERIFY_FAILED不称发送`() {
        val (driver, chat, authority) = world(commitSend = false) // 发送点击被接受但消息永不上屏（草稿滞留输入框）
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(intent(), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(SendObservation.UNKNOWN, observed?.observation)
        assertTrue("原因如实含上屏后验语境", observed?.reason.orEmpty().contains("post-send screen verification failed"))
        assertTrue("原因如实不承诺送达", observed?.reason.orEmpty().contains("recipient delivery unknown"))
        assertTrue("无消息上屏", chat.messageTexts().isEmpty())
        assertEquals("草稿如实滞留（不虚构清空）", intent().content, chat.inputNode.textValue)
    }

    // ---- ④ 会话不在列表 → 搜索兜底路径 ----

    @Test
    fun `④会话不在列表-经搜索兜底定位后发送LOCAL_SENT`() {
        val target = "远端群(3)"
        val clock = FakeClock()
        val home = HomeFixture(conversations = listOf("会话甲", "会话乙"), withSearchEntry = true)
        val search = SearchPageFixture(results = listOf(target))
        val chat = ChatFixture(title = target)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            home.searchEntryNode?.let { entry -> onClick(home.screen, entry) { push(search.screen) } }
            onClick(search.screen, search.inputNode) {
                search.resultList.add(search.resultNodes.values.firstOrNull() ?: return@onClick)
            }
            search.resultNodes.values.forEach { node ->
                onClick(search.screen, node) { push(chat.screen) }
            }
            chat.sendNode?.let { send -> onClick(chat.screen, send) { chat.commitInputAsMessage() } }
        }
        val authority = FakeClaimAuthority()
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(intent(target), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(SendObservation.UNKNOWN, observed?.observation)
        assertTrue("应经搜索入口兜底", driver.actionLog.any { it.startsWith("click(com.tencent.wework:id/o7a") })
        assertTrue("应在搜索框输入会话名", driver.actionLog.any { it.startsWith("input(") && it.contains("m0f") })
        assertEquals(listOf(intent(target).content), chat.messageTexts())
    }

    // ---- 授权边界（durable claim 语义）----

    @Test
    fun `无durable-claim拒绝且零动作`() {
        val (driver, _, _) = world()
        val authority = FakeClaimAuthority(allowClaim = false)
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(intent(), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(SendObservation.NOT_ATTEMPTED, observed?.observation)
        assertTrue(observed?.reason.orEmpty().contains("no fresh durable execution authority"))
        assertTrue(driver.actionLog.isEmpty())
    }

    @Test
    fun `claim后输入完成前权限过期-如实UNKNOWN草稿保留不重试`() {
        val (driver, chat, _) = world()
        val authority = FakeClaimAuthority(phaseBudget = 3) // 导航+聚焦+输入可执行；发送阶段 act=null（权限过期）
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(intent(), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(SendObservation.UNKNOWN, observed?.observation)
        assertTrue(observed?.reason.orEmpty().contains("draft preserved"))
        assertEquals("草稿保留", intent().content, chat.inputNode.textValue)
        assertTrue("发送按钮未被点击", driver.actionLog.none { it.contains("com.tencent.wework:id/ith") })
        assertTrue("无消息上屏（不称发送）", chat.messageTexts().isEmpty())
    }

    @Test
    fun `提及与空目标不辟旁路-claim前拒绝`() {
        val (driver, _, authority) = world()
        var observed: TextSendResult? = null
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val report = CommandRunner(driver, gate).execute(
            intent().copy(atList = listOf("someone")), registry(sender) { observed = it })

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(SendObservation.NOT_ATTEMPTED, observed?.observation)
        assertTrue(observed?.reason.orEmpty().contains("unsupported"))
        assertEquals("claim 前拒绝", 0, authority.claims)
        assertTrue(driver.actionLog.isEmpty())
    }

    @Test
    fun `一次性-one-shot后二次执行拒绝`() {
        val (driver, _, authority) = world()
        val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
        val first = sender.execute(intent())
        assertEquals(SendObservation.UNKNOWN, first.observation)
        val second = sender.execute(intent())
        assertEquals(SendObservation.NOT_ATTEMPTED, second.observation)
        assertTrue(second.reason.contains("one-shot"))
    }
    @Test
    fun `historical same text cannot prove a new outgoing send`() {
        val (driver,chat,authority)=world(commitSend=false)
        chat.messageList.add(cn.worktool.open.feature.executor.fake.fakeNode(
            text=intent().content,cls="android.widget.TextView"))
        val sender=ScreenEvidenceTextSend(driver,authority,timeouts=timeouts)
        val result=sender.execute(intent())
        assertEquals(SendObservation.UNKNOWN,result.observation)
        assertTrue(result.reason.contains("no retry"))
        assertEquals(listOf(intent().content),chat.messageTexts())
        val actions=driver.actionLog.size
        assertEquals(SendObservation.NOT_ATTEMPTED,sender.execute(intent()).observation)
        assertEquals(actions,driver.actionLog.size)
    }

    @Test
    fun `input side effect before Exception or Error remains unknown and one shot`() {
        for (error in listOf(false, true)) {
            val (driver, chat, _) = world()
            var phases = 0
            val authority = object : ClaimedSendAuthority {
                override fun claim(intent: CommandIntent.SendText) = true
                override fun <T : Any> act(action: () -> T): T? {
                    phases++
                    val result = action()
                    if (phases == 3) {
                        if (error) throw AssertionError("synthetic")
                        throw IllegalStateException("synthetic")
                    }
                    return result
                }
            }
            val sender = ScreenEvidenceTextSend(driver, authority, timeouts = timeouts)
            assertEquals(SendObservation.UNKNOWN, sender.execute(intent()).observation)
            assertEquals(intent().content, chat.inputNode.textValue)
            assertTrue(chat.messageTexts().isEmpty())
            assertEquals(3, phases)
            assertEquals(SendObservation.NOT_ATTEMPTED, sender.execute(intent()).observation)
            assertEquals(3, phases)
        }
    }

}
