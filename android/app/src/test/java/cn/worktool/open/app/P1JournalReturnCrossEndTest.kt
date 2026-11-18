package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * P1 返程链阶段2：真实 Kotlin 会话入口（transport.onMessage -> FrameVerifier ->
 * handleControlPayload）消费阶段1 Go 导出的原字节三帧（hello_ack/dispatch/904 请求），
 * dispatch 实际执行落台账，904 请求触发真实 sendJournalReplay——把 Kotlin 实际
 * 生成的 904 回报**原字节**（FakeTransport.sent 的原样字符串，不重排不重签）与
 * 其出向上下文（seq/eventId/commandId/epoch）导出到 WT_P1_REPORT_DIR，供阶段3
 * 经真实 Go 认证入口回放。负例（篡改/重放/seq gap/未握手）由 G5 跨端测试覆盖，
 * 本测试只承担返程证据生产。
 *
 * 上下文恢复说明：journal 仍为 InMemoryJournalStore（仓内唯一实现）——本链不
 * 声称覆盖 App 重启持久化；跨进程会话由阶段3 以同 token 新会话+心跳填充出向
 * seq 的方式重建（见 verify_p1_return_chain.py 阶段3 测试注释）。
 */
class P1JournalReturnCrossEndTest {
    private val codec = EnvelopeCodec()

    private class CountingGetMyInfoExecutor(val clicks: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.GET_MY_INFO
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType,
            riskLevel = cn.worktool.open.feature.executor.risk.RiskLevel.L0,
            target = "synthetic-self",
            paramsSummary = "p1-ledger-source",
            steps = listOf(PlanStep("noop-execute", "执行（计数）") { _ ->
                clicks.incrementAndGet()
                StepOutcome.success()
            }),
        )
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

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        val sent = mutableListOf<String>()
        @Volatile var open = false
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            open = false
            listener?.onClosed(code, reason)
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private class Fixtures private constructor(
        val tokenHex: String,
        val deviceId: String,
        val helloAck: String,
        val dispatch: String,
        val control: String,
        val clockTs: Long,
        val commandId: String,
        val epoch: Long,
    ) {
        companion object {
            fun load(): Fixtures? {
                val helloAck = System.getenv("WT_P1_HELLO_ACK") ?: return null
                val dispatch = System.getenv("WT_P1_DISPATCH") ?: return null
                val control = System.getenv("WT_P1_CONTROL") ?: return null
                val meta = Json.parseToJsonElement(System.getenv("WT_P1_META_JSON") ?: return null).jsonObject
                val hello = meta["helloAck"]!!.jsonObject
                val dispatchMeta = meta["dispatch"]!!.jsonObject
                return Fixtures(
                    tokenHex = (System.getenv("WT_P1_TOKEN_HEX") ?: return null).trim(),
                    deviceId = (System.getenv("WT_P1_DEVICE_ID") ?: return null).trim(),
                    helloAck = helloAck,
                    dispatch = dispatch,
                    control = control,
                    clockTs = hello["ts"]!!.jsonPrimitive.content.toLong(),
                    commandId = dispatchMeta["commandId"]!!.jsonPrimitive.content,
                    epoch = dispatchMeta["epoch"]!!.jsonPrimitive.content.toLong(),
                )
            }
        }
    }

    private fun newLoop(
        f: Fixtures,
        transport: FakeTransport,
        clicks: AtomicInteger,
        events: MutableList<String>,
    ): DeviceSessionLoop = DeviceSessionLoop(
        credentials = DeviceCredentials(
            deviceId = f.deviceId,
            deviceTokenHex = f.tokenHex,
            tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/p1-synthetic",
        ),
        baseUrl = "wss://synthetic.invalid",
        sessionCrypto = null,
        journal = InMemoryJournalStore(),
        scheduler = ImmediateScheduler(),
        // 真实时钟：入向帧 FrameVerifier ±30s 与阶段3 服务端 ±30s 都按真实时间
        // 运行（不注入受控时钟、不关闭校验）；帧龄由编排保证——02a gradle 预热
        // 缓存后，01 导出→02b 消费、02b 回报→03 回放的间隔均在窗口内。
        clock = { System.currentTimeMillis() },
        registry = ExecutorRegistry.of(CountingGetMyInfoExecutor(clicks)),
        driverProvider = { StubDriver() },
        pauseManager = NeverPausedPauseManager(),
        transportFactory = FakeTransport.Factory(transport),
        onEvent = { events.add(it) },
        executionQueueFactory = { DirectCommandExecutionQueue() },
    )

    private fun journalReplayReports(transport: FakeTransport): List<JsonObject> =
        transport.sent.mapNotNull { text ->
            val obj = Json.parseToJsonElement(text).jsonObject
            obj.takeIf {
                it["socketType"]?.jsonPrimitive?.content == "2" &&
                    codec.beans(it["list"]!!).singleOrNull()?.type == MessageTypes.JOURNAL_REPLAY
            }
        }

    /** 阶段2正例：真实三帧入口 -> 真实 904 回报原字节导出。 */
    @Test
    fun kotlinLedgerReplyOriginalBytesAreExported() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val reportDir = System.getenv("WT_P1_REPORT_DIR")
        assumeNotNull(reportDir)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f!!, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.helloAck)
        transport.serverMessage(f.dispatch)
        assertEquals("真实 Go dispatch 被执行一次", 1, clicks.get())
        transport.serverMessage(f.control)
        assertTrue("904 补报事件缺失: $events", events.any { it.contains("904 补报已入队") })
        val reports = journalReplayReports(transport)
        assertEquals("恰好一次 904 回报", 1, reports.size)
        val report = reports[0]
        val entries = codec.beans(report["list"]!!).single().extras["entries"] as kotlinx.serialization.json.JsonArray
        assertEquals(1, entries.size)
        val entry = entries.first().jsonObject
        assertEquals(f.commandId, entry["commandId"]!!.jsonPrimitive.content)
        assertEquals("", entry["outcome"]!!.jsonPrimitive.content)
        assertEquals("local", entry["source"]!!.jsonPrimitive.content)
        assertEquals(f.epoch, entry["epoch"]!!.jsonPrimitive.content.toLong())
        // 原字节导出：FakeTransport.send 收到的原样字符串（含 loop 分配的出向 meta
        // 与 HMAC），不重排、不重签、不拼接。
        val original = transport.sent.last { text ->
            Json.parseToJsonElement(text).jsonObject.let {
                it["socketType"]?.jsonPrimitive?.content == "2" &&
                    codec.beans(it["list"]!!).singleOrNull()?.type == MessageTypes.JOURNAL_REPLAY
            }
        }
        val meta = Json.parseToJsonElement(original).jsonObject["meta"]!!.jsonObject
        assertNotNull("回报帧缺 hmac", meta["hmac"])
        val dir = File(reportDir!!)
        check(dir.isDirectory) { "report dir missing: $reportDir" }
        fun export(name: String, content: String) {
            val file = File(dir, name)
            check(file.createNewFile()) { "refuse stale export overwrite: $name" }
            file.writeText(content, Charsets.UTF_8)
        }
        export("p1-kotlin-904-report.frame", original)
        export(
            "p1-kotlin-context.json",
            kotlinx.serialization.json.buildJsonObject {
                put("commandId", kotlinx.serialization.json.JsonPrimitive(f.commandId))
                put("epoch", kotlinx.serialization.json.JsonPrimitive(f.epoch))
                put("reportSeq", kotlinx.serialization.json.JsonPrimitive(meta["seq"]!!.jsonPrimitive.content.toLong()))
                put("reportEventId", kotlinx.serialization.json.JsonPrimitive(meta["eventId"]!!.jsonPrimitive.content))
                put("deviceId", kotlinx.serialization.json.JsonPrimitive(f.deviceId))
            }.toString(),
        )
        loop.stop()
    }
}
