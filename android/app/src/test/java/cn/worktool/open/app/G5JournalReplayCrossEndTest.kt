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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * G5 cross-end consumer: the exact signed frame bytes exported by the Go
 * production v2 session (TestG5ExportJournalReplayControlFrame) drive the real
 * Kotlin session entry (transport.onMessage -> FrameVerifier -> handleControlPayload)
 * — hello_ack establishes the session, the real dispatch executes into the ledger,
 * and the real 904 journal_replay request returns the synthetic ledger as a
 * socketType=2 report. Negatives cover tampering, idempotent replay, seq gap and
 * pre-handshake injection; UI must stay untouched by the control frame itself.
 *
 * 帧字节由编排脚本从本次 Go 导出目录读出并经 env 注入（WT_G5_HELLO_ACK /
 * WT_G5_DISPATCH / WT_G5_CONTROL / WT_G5_META_JSON / WT_G5_TOKEN_HEX /
 * WT_G5_DEVICE_ID）；任一未设即跳过（assumeNotNull）。内容与导出文件逐字节一致，
 * 来源闭合由编排脚本的 hash 校验承担。
 */
class G5JournalReplayCrossEndTest {
    private val codec = EnvelopeCodec()

    /** 计数执行器（503）：无界面成功路径——台账来源，UI 语义归 feature:executor 车道测试。 */
    private class CountingGetMyInfoExecutor(val clicks: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.GET_MY_INFO
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType,
            riskLevel = cn.worktool.open.feature.executor.risk.RiskLevel.L0,
            target = "synthetic-self",
            paramsSummary = "g5-ledger-source",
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

    /** env 门控的导出件视图（本次 Go 会话的真实帧字节，纯字符串注入）。 */
    private class Fixtures private constructor(
        val tokenHex: String,
        val deviceId: String,
        val helloAck: String,
        val dispatch: String,
        val control: String,
        val clockTs: Long,
        val commandId: String,
        val epoch: Long,
        val hmac: String,
    ) {
        companion object {
            fun load(): Fixtures? {
                val helloAck = System.getenv("WT_G5_HELLO_ACK") ?: return null
                val dispatch = System.getenv("WT_G5_DISPATCH") ?: return null
                val control = System.getenv("WT_G5_CONTROL") ?: return null
                val meta = Json.parseToJsonElement(System.getenv("WT_G5_META_JSON") ?: return null).jsonObject
                val hello = meta["helloAck"]!!.jsonObject
                val dispatchMeta = meta["dispatch"]!!.jsonObject
                return Fixtures(
                    tokenHex = (System.getenv("WT_G5_TOKEN_HEX") ?: return null).trim(),
                    deviceId = (System.getenv("WT_G5_DEVICE_ID") ?: return null).trim(),
                    helloAck = helloAck,
                    dispatch = dispatch,
                    control = control,
                    clockTs = hello["ts"]!!.jsonPrimitive.content.toLong(),
                    commandId = dispatchMeta["commandId"]!!.jsonPrimitive.content,
                    epoch = dispatchMeta["epoch"]!!.jsonPrimitive.content.toLong(),
                    hmac = Json.parseToJsonElement(control).jsonObject["meta"]!!.jsonObject["hmac"]!!.jsonPrimitive.content,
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
            wsPath = "/api/v2/device-sessions/g5-synthetic",
        ),
        baseUrl = "wss://synthetic.invalid",
        sessionCrypto = null,
        journal = InMemoryJournalStore(),
        scheduler = ImmediateScheduler(),
        clock = { f.clockTs },
        registry = ExecutorRegistry.of(CountingGetMyInfoExecutor(clicks)),
        driverProvider = { StubDriver() },
        pauseManager = NeverPausedPauseManager(),
        transportFactory = FakeTransport.Factory(transport),
        onEvent = { events.add(it) },
        executionQueueFactory = { DirectCommandExecutionQueue() },
    )

    private fun replayReports(transport: FakeTransport): List<kotlinx.serialization.json.JsonObject> =
        transport.sent.mapNotNull { text ->
            val obj = Json.parseToJsonElement(text).jsonObject
            obj.takeIf {
                it["socketType"]?.jsonPrimitive?.content == "2" &&
                    codec.beans(it["list"]!!).singleOrNull()?.type == MessageTypes.JOURNAL_REPLAY
            }
        }

    /** 正例：真实 Go hello_ack/dispatch/904 三帧经实际会话入口，dispatch 落台账，904 回补报。 */
    @Test
    fun goProductionFramesDriveLedgerReplyThroughRealSessionEntry() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f!!, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.helloAck)
        transport.serverMessage(f.dispatch)
        val clicksAfterDispatch = clicks.get()
        assertEquals("真实 Go dispatch 被执行一次", 1, clicksAfterDispatch)
        val sentBeforeControl = transport.sent.size
        transport.serverMessage(f.control)
        assertTrue("904 补报事件缺失: $events", events.any { it.contains("904 补报已入队") })
        assertEquals("控制帧不产生 UI 动作", clicksAfterDispatch, clicks.get())
        val reports = replayReports(transport)
        assertEquals("恰好一次 904 回报", 1, reports.size)
        val entries = codec.beans(reports[0]["list"]!!).single().extras["entries"] as kotlinx.serialization.json.JsonArray
        assertEquals("补报条目数 = 台账", 1, entries.size)
        val entry = entries.first().jsonObject
        assertEquals(f.commandId, entry["commandId"]!!.jsonPrimitive.content)
        // durable503 语义：本地执行成功 ≠ 服务端确认——台账停在待确认（outcome=""
        // started=true），直到服务端持久确认；904 不虚报 success。
        assertEquals("", entry["outcome"]!!.jsonPrimitive.content)
        assertEquals("local", entry["source"]!!.jsonPrimitive.content)
        assertEquals(f.epoch, entry["epoch"]!!.jsonPrimitive.content.toLong())
        assertEquals(sentBeforeControl + 1, transport.sent.size)
        loop.stop()
    }

    /** 负例①：篡改 hmac → FrameVerifier 4401 拒收，无补报、无 UI 动作。 */
    @Test
    fun tamperedSignatureIsRejectedWithoutSideEffects() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val flipped = (if (f!!.hmac[0] == '0') '1' else '0') + f.hmac.substring(1)
        val tampered = f.control.replace("\"hmac\":\"${f.hmac}\"", "\"hmac\":\"$flipped\"")
        assertTrue("篡改未生效", tampered != f.control)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.helloAck)
        transport.serverMessage(f.dispatch)
        val clicksAfterDispatch = clicks.get()
        transport.serverMessage(tampered)
        assertTrue("应留下 hmac 拒帧证据: $events", events.any { it.contains("hmac_mismatch") })
        assertEquals("篡改帧不触发补报", 0, replayReports(transport).size)
        assertEquals("篡改帧不产生 UI 动作", clicksAfterDispatch, clicks.get())
        loop.stop()
    }

    /** 负例②：同帧重放 → 拒收（nonce 窗口 4402 先于幂等分支），不重复补报、无 UI 动作。 */
    @Test
    fun replayedFrameIsIdempotentWithoutSecondReply() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f!!, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.helloAck)
        transport.serverMessage(f.dispatch)
        transport.serverMessage(f.control)
        val reportsAfterFirst = replayReports(transport).size
        val clicksAfterFirst = clicks.get()
        transport.serverMessage(f.control)
        assertEquals("重放不产生第二次补报", reportsAfterFirst, replayReports(transport).size)
        assertEquals("重放不产生 UI 动作", clicksAfterFirst, clicks.get())
        loop.stop()
    }

    /** 负例③：跳过 dispatch(seq=2) 直喂 904(seq=3) → seq_gap 拒收，无补报、无执行。 */
    @Test
    fun seqGapIsRejectedBeforeControlConsumer() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f!!, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.helloAck)
        transport.serverMessage(f.control)
        assertTrue("应留下 seq_gap 拒帧证据: $events", events.any { it.contains("seq_gap") })
        assertEquals("越界帧不触发补报", 0, replayReports(transport).size)
        assertEquals("越界帧不执行命令", 0, clicks.get())
        loop.stop()
    }

    /** 负例④：会话未建立（hello_ack 前）直喂 904 → seq_gap 拒收，无任何消费。 */
    @Test
    fun controlFrameBeforeHandshakeIsRejected() {
        val f = Fixtures.load()
        assumeNotNull(f)
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = newLoop(f!!, transport, clicks, events)
        loop.start()
        transport.serverMessage(f.control)
        assertTrue("应留下 seq_gap 拒帧证据: $events", events.any { it.contains("seq_gap") })
        assertEquals("未握手帧不触发补报", 0, replayReports(transport).size)
        assertEquals("未握手帧不执行命令", 0, clicks.get())
        loop.stop()
    }
}
