/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.transport.Cancellable
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.feature.executor.exec.CommandExecutor
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * W2E（终态尾丢缺口）端到端接线回归（方向 b：重连同 eventId 幂等补发 + 回执 echo 停发）：
 * - 故障注入：终态回执（socketType=3）ws.send 返回 true（journal DONE）后连接即断
 *   ——发送缓冲未 flush 到对端，服务端永远收不到终态（ACK 死线后 execution_unknown
 *   的根因场景）；
 * - 重连 hello_ack 后：同 eventId + 同载荷 + 新 nonce/ts/seq 幂等补发（幂等键
 *   spec §5.4.3：服务端 eventId 去重回原确认/按新结果处理），零 UI 重跑；
 * - 服务端回执 echo（rememberReceipt 面：socketType=3 同 commandId 重签回写）被
 *   DeviceSessionLoop 回执消费分支观测 → 确认 → 后续重连不再补发；
 * - echo 先到（同连接内正常回执）→ 断连重连后同样不补发。
 */
class W2ETerminalTailLossResendTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    private class ManualScheduler : Scheduler {
        private val lock = Any()
        private val tasks = java.util.PriorityQueue<Pair<Long, Int>>(compareBy { it.first })
        private val bodies = HashMap<Int, () -> Unit>()
        private val cancelled = HashSet<Int>()
        private var seq = 0
        var virtualNow = 0L

        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable {
            synchronized(lock) {
                val id = ++seq
                bodies[id] = task
                tasks.add(virtualNow + delayMillis.coerceAtLeast(0) to id)
                return object : Cancellable {
                    override fun cancel() {
                        synchronized(lock) { cancelled.add(id) }
                    }
                }
            }
        }

        fun advance(millis: Long) {
            val target = virtualNow + millis
            while (true) {
                val due = synchronized(lock) {
                    val head = tasks.peek() ?: return
                    if (head.first > target) return
                    tasks.poll()
                    virtualNow = head.first
                    if (head.second in cancelled) null else bodies.remove(head.second)
                } ?: continue
                due()
            }
            virtualNow = target
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            if (open) {
                open = false
                listener?.onClosed(code, reason)
            }
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private class StubDriver : UiDriver {
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) {}
        override fun nowMillis(): Long = 0L
    }

    /** 普通指令执行器（203，非 503——终态走 sendExecResult/lastResults 面）。 */
    private class ImmediateExecutor(val executions: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.SEND_MESSAGE
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType, riskLevel = riskLevel(intent), target = "t", paramsSummary = "synthetic",
            steps = listOf(PlanStep("run", "执行") { _ ->
                executions.incrementAndGet()
                StepOutcome.success()
            }),
        )
    }

    // 出向服务端 seq 连续递增（设备 lastReceivedSeq 逐帧推进 → 重连 resetForReconnect 预置）
    private val serverSequencer = SendSequencer()
    private var helloAckCount = 0

    private fun serverFrame(build: FrameBuilder.() -> String): String =
        build(FrameBuilder(codec, { token }, { 1 }, null, { now }, serverSequencer))

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() })
        val seq = serverSequencer.next()
        val hmac = FrameAuth.hmacHex(token, "", eventId, seq, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", seq)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, now, nonce, hmac, seq, eventId, "", 1)))
            },
        )
    }

    private fun commandFrame(commandId: String, epoch: Long): String = serverFrame {
        build(
            socketType = MessageTypes.SOCKET_MESSAGE_LIST,
            commandId = commandId, apiSend = 1,
            list = listOf(
                WeworkMessageBean(
                    type = MessageTypes.SEND_MESSAGE,
                    roomType = 1,
                    extras = mapOf(
                        "targetRoom" to JsonPrimitive("W2E回归"),
                        "receivedContent" to JsonPrimitive("synthetic"),
                        "epoch" to JsonPrimitive(epoch),
                    ),
                ),
            ),
        ).text
    }

    /**
     * 服务端回执 echo（rememberReceipt 面：结果持久处理后以同 commandId 重签回写
     * socketType=3 帧，载荷=原结果 list）。无 queryReceipt/captureReceipt marker →
     * DeviceSessionLoop 回执消费（fallback）分支 → W2E 确认口。
     */
    private fun receiptEchoFrame(commandId: String): String = serverFrame {
        build(
            socketType = MessageTypes.SOCKET_RAW_CONFIRM,
            commandId = commandId, apiSend = 0,
            list = listOf(WeworkMessageBean(type = MessageTypes.SEND_MESSAGE, errorCode = 0)),
        ).text
    }

    private fun newLoop(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        executions: AtomicInteger,
        scheduler: ManualScheduler,
        events: MutableList<String>,
    ): DeviceSessionLoop = DeviceSessionLoop(
        credentials = DeviceCredentials(
            deviceId = "device-w2e", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/w2e",
        ),
        baseUrl = "wss://example.com",
        sessionCrypto = null,
        journal = journal,
        scheduler = scheduler,
        clock = { now },
        registry = ExecutorRegistry.of(ImmediateExecutor(executions)),
        driverProvider = { StubDriver() },
        pauseManager = NeverPausedPauseManager(),
        transportFactory = FakeTransport.Factory(transport),
        executionQueueFactory = { DirectCommandExecutionQueue() },
        onEvent = { events.add(it) },
    )

    private fun frames(t: FakeTransport): List<kotlinx.serialization.json.JsonObject> =
        synchronized(t.sent) { t.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

    private fun resultFrames(t: FakeTransport, commandId: String) = frames(t).filter {
        it["socketType"]?.jsonPrimitive?.content == MessageTypes.SOCKET_RAW_CONFIRM.toString() &&
            it["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == commandId
    }

    /** 驱动一轮成功执行（hello_ack → 203 指令 → 终态回执上网）。 */
    private fun driveExecution(transport: FakeTransport, commandId: String, executions: AtomicInteger) {
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame(commandId, epoch = 1))
        assertEquals("UI 执行一次", 1, executions.get())
        assertEquals("终态回执恰好一帧", 1, resultFrames(transport, commandId).size)
    }

    // ---- ① 尾丢主路径：send=true DONE → 断开 → 重连幂等补发 → echo 确认 → 不再补发 ----

    @Test
    fun `终态尾丢-重连同eventId幂等补发-echo确认后停发`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val executions = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(transport, journal, executions, scheduler, events)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-0000000000e1"
        driveExecution(transport, commandId, executions)
        val original = resultFrames(transport, commandId).single()

        // 故障注入：连接即断——终态帧尾丢（对端未收），journal 已 DONE 不再重放
        transport.close(1006, "tail-loss")
        now += 6_000
        scheduler.advance(6_000) // 退避重连 → 新连接 hello
        transport.serverMessage(helloAckText()) // 会话建立 → W2E 补发

        val afterResend = resultFrames(transport, commandId)
        assertEquals("尾丢终态重连补发恰好一帧", 2, afterResend.size)
        val resent = afterResend[1]
        assertEquals(
            "补发帧 eventId 与原帧一致（§5.4.3 幂等键：服务端同 ID 同 digest 幂等）",
            original["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content,
            resent["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content,
        )
        assertEquals("载荷逐值一致（同 payloadDigest）", original["list"]!!, resent["list"]!!)
        assertEquals("零 UI 重跑（补发≠重执行）", 1, executions.get())

        // 服务端回执 echo 到达（rememberReceipt 重签回写）→ 回执消费分支 → W2E 确认
        transport.serverMessage(receiptEchoFrame(commandId))
        assertTrue("回执消费分支留痕", events.any { it.contains("回执帧已消费") && it.contains(commandId) })

        // 再次断连重连：echo 已观测 → 不再补发
        transport.close(1006, "normal-break")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())
        assertEquals("echo 确认后不再补发", 2, resultFrames(transport, commandId).size)
        assertEquals("全程 UI 仅执行一次", 1, executions.get())
        loop.stop()
    }

    // ---- ② 同连接内 echo 先到（正常回执路径）→ 断连重连后不补发 ----

    @Test
    fun `同连接回执echo先到-重连后不补发`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val executions = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(transport, journal, executions, scheduler, events)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-0000000000e2"
        driveExecution(transport, commandId, executions)

        // 正常路径：同连接内服务端回执 echo 已到 → 终态确认
        transport.serverMessage(receiptEchoFrame(commandId))

        transport.close(1006, "normal-break")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())
        assertEquals("echo 已观测 → 重连不补发（无补发风暴）", 1, resultFrames(transport, commandId).size)
        assertEquals(1, executions.get())
        loop.stop()
    }
}
