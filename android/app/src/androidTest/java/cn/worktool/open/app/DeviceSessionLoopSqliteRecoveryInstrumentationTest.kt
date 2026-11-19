/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.android.SqliteJournalStore
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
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
import java.util.concurrent.atomic.AtomicInteger
import junit.framework.Assert.assertEquals
import junit.framework.Assert.assertTrue
import junit.framework.TestCase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 合成持久恢复测试包 · 回路级（2026-11-19 生产收敛 WF2）。
 *
 * **DoD = 编译通过即可；运行需连接设备/模拟器——本轮 NOT_RUN，如实标注**（运行
 * 步骤见交付包 RUN-STEPS.txt）。
 *
 * 与 JVM 级联回归（DeviceSessionLoopTest，InMemoryJournalStore）的差异：journal =
 * **生产 SqliteJournalStore（Android SQLiteOpenHelper 真实消费者）**，"关闭/重开"
 * = 丢弃实例后同库名新建实例（进程重启的最小可证形态——句柄重开≠进程重启，进程
 * 级重启须实机另行证明）。覆盖：未确认回执跨重开经 flushPending 重放（eventId 不
 * 变）；指令重投跨重开去重不重复副作用；旧 epoch 跨重开拒旧。**只使用合成独立
 * 数据库名 worktool_synthetic_journal_loop_*，绝不触碰真实账户库。**
 */
class DeviceSessionLoopSqliteRecoveryInstrumentationTest : TestCase() {

    private val context: Context
        get() = WtInstrumentationContext.installed?.targetContext
            ?: error("WtJunit3Runner 未安装——须经 adb instrument 以 runner 驱动")

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    /** 计数执行器（203）——同 DeviceSessionLoopTest：只证回路接线，UI 语义归 executor 车道。 */
    private class CountingSendTextExecutor(val clicks: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.SEND_MESSAGE
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L1
        override fun buildPlan(intent: CommandIntent): ExecutionPlan {
            val send = intent as CommandIntent.SendText
            return ExecutionPlan(
                commandType = commandType,
                riskLevel = cn.worktool.open.feature.executor.risk.RiskLevel.L1,
                target = send.targetRoom,
                paramsSummary = "content=${send.content.take(8)}…",
                steps = listOf(
                    PlanStep("noop-execute", "执行（计数）") { _ ->
                        clicks.incrementAndGet()
                        StepOutcome.success()
                    },
                ),
            )
        }
    }

    private class StubDriver : UiDriver {
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(
            node: cn.worktool.open.core.accessibility.tree.UiNode,
            direction: cn.worktool.open.core.accessibility.tree.ScrollDirection,
        ) = true
        override fun goBack() = true
        override fun sleep(ms: Long) = Unit
        override fun nowMillis(): Long = 0
    }

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        var rejectSends = false
        val sent = mutableListOf<String>()
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open || rejectSends) return false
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

    private val serverBuilder = FrameBuilder(
        codec = codec,
        deviceToken = { token },
        tokenVersion = { 1 },
        crypto = null,
        clock = { now },
        sequencer = SendSequencer().apply { next() },
    )

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "7e3b98e90a47796c8e86633fddac8d8f"
        val hmac = FrameAuth.hmacHex(token, "", eventId, 1, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, now, nonce, hmac, 1, eventId, "", 1)))
            },
        )
    }

    private fun commandFrame(commandId: String, epoch: Long): String =
        serverBuilder.build(
            socketType = MessageTypes.SOCKET_MESSAGE_LIST,
            commandId = commandId,
            apiSend = 1,
            list = listOf(
                WeworkMessageBean(
                    type = MessageTypes.SEND_MESSAGE,
                    roomType = 1,
                    extras = mapOf(
                        "targetRoom" to JsonPrimitive("外部群E2E测试群"),
                        "receivedContent" to JsonPrimitive("合成持久恢复"),
                        "epoch" to JsonPrimitive(epoch),
                    ),
                ),
            ),
        ).text

    private fun credentials() = DeviceCredentials(
        deviceId = "device-9f2c7b41",
        deviceTokenHex = tokenHex,
        tokenVersion = 1,
        wsPath = "/api/v2/device-sessions/5f0f6e58-7a9b-4c1d-8e2f-3a4b5c6d7e80",
    )

    private fun newLoop(dbName: String, transport: FakeTransport, clicks: AtomicInteger): DeviceSessionLoop =
        DeviceSessionLoop(
            credentials = credentials(),
            baseUrl = "wss://synthetic.invalid",
            sessionCrypto = null,
            journal = SqliteJournalStore(context, dbName),
            scheduler = ImmediateScheduler(),
            clock = { now },
            registry = ExecutorRegistry.of(CountingSendTextExecutor(clicks)),
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )

    /**
     * 场景①：loop A 执行指令但回执发送被拒（断连形态，journal 落 PENDING）→ 丢弃
     * loop A 与 store 实例（模拟关闭）→ 同库名新 store + 新 loop B → hello_ack 建
     * 会话 → flushPending 以原 eventId 重放回执（服务端幂等前提），不重复执行。
     */
    fun testUnconfirmedReceiptReplaysAfterCloseAndReopen() {
        val db = "worktool_synthetic_journal_loop_${System.nanoTime()}"
        val clicks = AtomicInteger()
        val transportA = FakeTransport()
        val loopA = newLoop(db, transportA, clicks)
        transportA.rejectSends = true // 连接建立但发送被拒：journal 落盘后保持未确认
        loopA.start()
        transportA.serverMessage(helloAckText())
        transportA.serverMessage(commandFrame("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", epoch = 1))
        assertEquals("指令真实执行一次", 1, clicks.get())
        assertEquals("发送被拒期无出向帧", 0, transportA.sent.size)
        loopA.stop()
        // 重开：新 store 实例（同库名=同一 SQLite 文件）+ 新 loop + 新传输。
        val transportB = FakeTransport()
        val loopB = newLoop(db, transportB, clicks)
        loopB.start()
        transportB.serverMessage(helloAckText())
        val confirmFrames = transportB.sent.filter {
            Json.parseToJsonElement(it).jsonObject["socketType"]?.jsonPrimitive?.content == "3"
        }
        assertTrue("重开后须经 flushPending 重放未确认回执", confirmFrames.isNotEmpty())
        assertEquals("重放不重新执行指令", 1, clicks.get())
        val replayed = Json.parseToJsonElement(confirmFrames.first()).jsonObject
        assertEquals(
            "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
            replayed["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content,
        )
        loopB.stop()
        context.deleteDatabase(db)
    }

    /**
     * 场景②：loop A 执行指令（回执未获服务端确认）→ 重开 loop B 重投同 commandId
     * （新信封）→ 入向门禁跨重开去重：不重复执行，幂等回执重建一帧。
     */
    fun testCommandRedeliveryAfterReopenDoesNotReexecute() {
        val db = "worktool_synthetic_journal_loop_${System.nanoTime()}"
        val clicks = AtomicInteger()
        val transportA = FakeTransport()
        val loopA = newLoop(db, transportA, clicks)
        loopA.start()
        transportA.serverMessage(helloAckText())
        transportA.serverMessage(commandFrame("b2c3d4e5-f6a7-4b8c-9d0e-1f2a3b4c5d6e", epoch = 1))
        assertEquals(1, clicks.get())
        loopA.stop()
        val transportB = FakeTransport()
        val loopB = newLoop(db, transportB, clicks)
        loopB.start()
        transportB.serverMessage(helloAckText())
        val beforeRedelivery = transportB.sent.size
        // 服务端补投形态：同 commandId、新信封（epoch 推进）。
        transportB.serverMessage(commandFrame("b2c3d4e5-f6a7-4b8c-9d0e-1f2a3b4c5d6e", epoch = 2))
        assertEquals("跨重开重投不得重复执行", 1, clicks.get())
        assertEquals("幂等回执重建恰一帧", beforeRedelivery + 1, transportB.sent.size)
        val rebuilt = Json.parseToJsonElement(transportB.sent.last()).jsonObject
        assertEquals("3", rebuilt["socketType"]!!.jsonPrimitive.content)
        loopB.stop()
        context.deleteDatabase(db)
    }

    /**
     * 场景③：epoch 水位跨重开保持——loop A 应用水位 5 → 重开 loop B 后旧 epoch=3
     * 补投不执行（拒旧为持久语义，非进程内状态）。
     */
    fun testOldEpochRejectedAfterReopen() {
        val db = "worktool_synthetic_journal_loop_${System.nanoTime()}"
        val clicks = AtomicInteger()
        val transportA = FakeTransport()
        val loopA = newLoop(db, transportA, clicks)
        loopA.start()
        transportA.serverMessage(helloAckText())
        transportA.serverMessage(commandFrame("c3d4e5f6-a7b8-4c9d-0e1f-2a3b4c5d6e7f", epoch = 5))
        assertEquals(1, clicks.get())
        loopA.stop()
        val transportB = FakeTransport()
        val loopB = newLoop(db, transportB, clicks)
        loopB.start()
        transportB.serverMessage(helloAckText())
        transportB.serverMessage(commandFrame("d4e5f6a7-b8c9-4d0e-1f2a-3b4c5d6e7f8a", epoch = 3))
        assertEquals("旧 epoch 跨重开不得执行", 1, clicks.get())
        loopB.stop()
        context.deleteDatabase(db)
    }
}
