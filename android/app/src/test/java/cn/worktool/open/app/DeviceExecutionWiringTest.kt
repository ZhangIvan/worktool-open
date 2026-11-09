/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.delivery.JournalStore
import cn.worktool.open.core.protocol.delivery.Query503Phase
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
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 装配接线回归（自查补漏轮）：
 * - 生产/Lab 默认装配（不注入 executionQueueFactory）= 真实串行有界队列——不能只在
 *   测试中实例化（SessionRuntime/LabPairingActivity 构造均不传工厂，依赖此默认）；
 * - journal 无 503 持久化能力（旧库/未升级存储）时，新协议 503 指令**明确失败**——
 *   不静默退回旧假成功路径、不发布正文、不上报本地成功观察。
 */
class DeviceExecutionWiringTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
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

    private class Structured503Executor(private val sink: StructuredResultSink, val executions: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.GET_MY_INFO
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType, riskLevel = riskLevel(intent), target = "我的信息", paramsSummary = "synthetic",
            steps = listOf(PlanStep("read", "读取") { _ ->
                executions.incrementAndGet()
                sink.onStructuredResult(commandType, buildJsonObject { put("name", "合成姓名") })
                StepOutcome.success()
            }),
        )
    }

    private val serverSequencer = SendSequencer()
    private var helloAckCount = 0

    private fun helloAckText(): String {
        val digest = cn.worktool.open.core.protocol.crypto.FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() })
        val seq = serverSequencer.next()
        val hmac = cn.worktool.open.core.protocol.crypto.FrameAuth.hmacHex(token, "", eventId, seq, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", seq)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(
                    cn.worktool.open.core.protocol.FrameMeta(2, now, nonce, hmac, seq, eventId, "", 1)))
            },
        )
    }

    private fun command503(commandId: String): String =
        FrameBuilder(codec, { token }, { 1 }, null, { now }, serverSequencer).build(
            socketType = MessageTypes.SOCKET_MESSAGE_LIST,
            commandId = commandId,
            apiSend = 1,
            list = listOf(WeworkMessageBean(
                type = MessageTypes.GET_MY_INFO,
                extras = mapOf("epoch" to JsonPrimitive(1), "queryReceiptVersion" to JsonPrimitive(1)),
            )),
        ).text

    private fun newLoop(
        transport: FakeTransport,
        journal: JournalStore,
        executions: AtomicInteger,
        queueFactory: (() -> CommandExecutionQueue)? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-wiring", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/wiring",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = ImmediateScheduler(),
            clock = { now },
            registry = ExecutorRegistry.of(Structured503Executor(object : StructuredResultSink {
                override fun onStructuredResult(commandType: Int, payload: JsonObject) = error("No query execution owner")
            }, executions)),
            queryRegistryFactory = { _, structured -> ExecutorRegistry.of(Structured503Executor(structured, executions)) },
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            executionQueueFactory = queueFactory,
        )
    }

    /** 无 503 持久化能力的存储（接口缺省实现 = 旧库/未升级装配形态）。 */
    private class NoDurable503JournalStore(inner: InMemoryJournalStore) : JournalStore by inner {
        override fun recordQuery503Receipt(entry: cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry): Boolean = false
    }

    // ---- ① 默认装配 = 真实串行队列（生产 SessionRuntime/Lab 均不注入工厂） ----

    @Test
    fun `默认装配为真实串行有界队列`() {
        val loop = newLoop(FakeTransport(), InMemoryJournalStore(), AtomicInteger())
        assertTrue(
            "不注入 executionQueueFactory 时必须默认 SerialCommandExecutionQueue（生产/Lab 装配路径）",
            loop.executionQueue is SerialCommandExecutionQueue,
        )
        loop.stop()
        val injected = newLoop(FakeTransport(), InMemoryJournalStore(), AtomicInteger()) {
            DirectCommandExecutionQueue()
        }
        assertTrue("注入工厂时使用注入实现（仅 JVM 测试确定性）", injected.executionQueue is DirectCommandExecutionQueue)
        injected.stop()
    }

    // ---- ② journal 无 503 持久化能力 → 新协议指令明确失败，不静默退回旧路径 ----

    @Test
    fun `无503持久化能力存储-新协议指令明确失败不静默`() {
        val transport = FakeTransport()
        val store = NoDurable503JournalStore(InMemoryJournalStore())
        val executions = AtomicInteger()
        val events = mutableListOf<String>()
        val credentials = DeviceCredentials(
            deviceId = "device-wiring", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/wiring",
        )
        val executionsRef = executions
        val loop = DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = store,
            scheduler = ImmediateScheduler(),
            clock = { now },
            registry = ExecutorRegistry.of(Structured503Executor(object : StructuredResultSink {
                override fun onStructuredResult(commandType: Int, payload: JsonObject) = error("No query execution owner")
            }, executionsRef)),
            queryRegistryFactory = { _, structured -> ExecutorRegistry.of(Structured503Executor(structured, executionsRef)) },
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onEvent = { events.add(it) },
        )
        loop.start()
        transport.serverMessage(helloAckText())
        val commandId = "33333333-aaaa-4bbb-8ccc-000000000001"
        transport.serverMessage(command503(commandId))

        assertEquals("UI 已执行（失败发生在发布/回执落盘，不在执行）", 1, executions.get())
        assertEquals("无能力存储不得发布正文（不静默退回旧正文通道）", 0,
            transport.sent.count { frame ->
                val obj = Json.parseToJsonElement(frame).jsonObject
                obj["socketType"]?.jsonPrimitive?.content == "2" &&
                    obj["list"]?.let { codec.beans(it) }?.singleOrNull()?.type == 503
            })
        assertNull("不得创建持久确认记录", store.query503Receipt(commandId, Query503Phase.BODY))
        assertTrue(
            "事件面必须明确失败留痕（非静默成功）",
            events.any { it.contains("持久确认记录失败") || it.contains("持久确认通道不可用") },
        )
        loop.stop()
    }
}
