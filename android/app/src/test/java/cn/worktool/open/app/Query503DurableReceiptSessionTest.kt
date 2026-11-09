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
import cn.worktool.open.core.protocol.delivery.JournalState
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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 新协议 503 持久确认闭环回归（2026-11-09 503 闭环修复车道 B/C）：
 * - 正文/真实回执分别持久化（原 eventId + 实际 wire payloadDigest，先落盘后上网）；
 * - ws.send(true) ≠ 服务端持久接纳；仅全字段匹配的验签 ACK 才完成；
 * - 正文 ACK 不是成功同义词；result 未确认前 904 outcome 停在待确认（防 timeCost=0 合成）；
 * - 真实 timeCost 原样保留；失败 result 无正文也可确认；
 * - 断线 ACK 丢失 → 重连 hello_ack 后只发**不含正文**的 probe；零重复正文、零 UI 重跑；
 * - 伪造/错 command/event/phase/digest/旧记录 ACK 拒绝且不回帧（无乒乓）；重复 ACK 幂等；
 * - 版本缺失走旧路径不变；不支持版本明确失败；跨配对/过期不探测；旧 DONE 不复活；
 * - 进程重启（journal snapshot）后 probe 恢复。
 */
class Query503DurableReceiptSessionTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    /** 手动推进调度器（重连退避驱动）。 */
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
                    virtualNow = head.first // 推进到任务到期时刻（链式重排按新时刻入队，防同刻循环）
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

    /** 累计假时钟：执行耗时经 driver.sleep 计入（CommandRunner 计时源 = driver.nowMillis）。 */
    private class StubDriver : UiDriver {
        var elapsed = 0L
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) { elapsed += ms }
        override fun nowMillis(): Long = elapsed
    }

    /** 合成 503 执行器：成功路径发布结构化正文（真实执行器同端口同链路）。 */
    private class Structured503Executor(
        private val sink: StructuredResultSink,
        val executions: AtomicInteger,
        val failFirst: Int = 0,
    ) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.GET_MY_INFO
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType, riskLevel = riskLevel(intent), target = "我的信息", paramsSummary = "synthetic",
            steps = listOf(PlanStep("read", "读取个人信息") { driver ->
                executions.incrementAndGet()
                if (executions.get() <= failFirst) return@PlanStep StepOutcome.failure(101002, "synthetic-failure")
                driver.sleep(48_895) // 真实执行耗时（对齐实机 timeCost=48895 口径）
                sink.onStructuredResult(
                    commandType,
                    buildJsonObject {
                        put("name", "合成姓名"); put("corporation", "合成企业")
                        put("alias", ""); put("gender", ""); put("job", ""); put("phone", "")
                    },
                )
                StepOutcome.success()
            }),
        )
    }

    // 出向服务端 seq 自 1 起：首连 hello_ack=1，后续指令/ACK/重连 hello_ack 依次 +1；
    // 新会话（新 V2Session 验证器）前重置（重启/跨配对场景各自从 1 起算）。
    private var serverSequencer = SendSequencer()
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

    private fun command503Frame(commandId: String, epoch: Long, receiptVersion: Int? = 1): String {
        val extras = buildMap<String, JsonPrimitive> {
            put("epoch", JsonPrimitive(epoch))
            receiptVersion?.let { put("queryReceiptVersion", JsonPrimitive(it)) }
        }
        return serverFrame {
            build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                commandId = commandId, apiSend = 1,
                list = listOf(WeworkMessageBean(type = MessageTypes.GET_MY_INFO, extras = extras)),
            ).text
        }
    }

    /** 服务端持久确认 ACK（签名 socketType=3，meta.commandId=原指令，确认自身 eventId 独立新值）。 */
    private fun ackFrame(commandId: String, phase: String, eventId: String, digest: String): String = serverFrame {
        build(
            socketType = MessageTypes.SOCKET_RAW_CONFIRM,
            commandId = commandId, apiSend = 0,
            list = listOf(
                WeworkMessageBean(
                    type = MessageTypes.GET_MY_INFO,
                    extras = mapOf(
                        "queryReceipt" to JsonPrimitive(phase),
                        "eventId" to JsonPrimitive(eventId),
                        "payloadDigest" to JsonPrimitive(digest),
                    ),
                ),
            ),
        ).text
    }

    /** 服务端 904 journal_replay 请求（触发端侧补报）。 */
    private fun replayRequestFrame(): String = serverFrame {
        build(
            socketType = MessageTypes.SOCKET_MESSAGE_LIST,
            apiSend = 0,
            list = listOf(WeworkMessageBean(type = MessageTypes.JOURNAL_REPLAY, extras = mapOf("request" to JsonPrimitive("journal_replay")))),
        ).text
    }

    private fun frames(t: FakeTransport): List<JsonObject> = synchronized(t.sent) { t.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

    private fun socketType(t: FakeTransport, type: Int) =
        frames(t).filter { it["socketType"]?.jsonPrimitive?.content == type.toString() }

    private fun bodyFrames(t: FakeTransport) = socketType(t, MessageTypes.SOCKET_MESSAGE_LIST).filter { f ->
        f["list"]?.jsonArray?.singleOrNull()?.jsonObject?.get("type")?.jsonPrimitive?.content == "503"
    }

    private fun probeFrames(t: FakeTransport) = socketType(t, MessageTypes.SOCKET_MESSAGE_LIST).filter { f ->
        f["list"]?.jsonArray?.singleOrNull()?.jsonObject?.get("request")?.jsonPrimitive?.content == "query503_receipt_v1"
    }

    private fun resultFrames(t: FakeTransport, commandId: String) = socketType(t, MessageTypes.SOCKET_RAW_CONFIRM).filter { f ->
        f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == commandId
    }

    val events = mutableListOf<String>()

    private fun newLoop(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        executions: AtomicInteger,
        scheduler: ManualScheduler = ManualScheduler(),
        deviceId: String = "device-503",
        failFirst: Int = 0,
        observed: MutableList<Boolean>? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = deviceId, deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/durable503",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = scheduler,
            clock = { now },
            registry = ExecutorRegistry.of(Structured503Executor(
                object : StructuredResultSink {
                    override fun onStructuredResult(commandType: Int, payload: JsonObject) = error("No query execution owner")
                }, executions, failFirst)),
            queryRegistryFactory = { _, structured ->
                ExecutorRegistry.of(Structured503Executor(structured, executions, failFirst))
            },
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onEvent = { events.add(it) },
            onLocalExecResult = { _, _, _, success, _, _ -> observed?.add(success) },
        )
    }

    /** 驱动一轮成功执行：hello_ack → 503 指令 → 正文+回执上网（未确认）。 */
    private fun driveSuccessfulExecution(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        commandId: String,
        executions: AtomicInteger,
    ) {
        transport.serverMessage(helloAckText())
        transport.serverMessage(command503Frame(commandId, epoch = 1))
        assertEquals("UI 执行一次（events=${events.take(40)}）", 1, executions.get())
        assertEquals("正文恰好一帧（socketType=2 单项 503）", 1, bodyFrames(transport).size)
        assertEquals("真实回执恰好一帧（socketType=3）", 1, resultFrames(transport, commandId).size)
    }

    private fun recordOf(journal: InMemoryJournalStore, commandId: String, phase: Query503Phase) =
        assertNotNull("持久确认记录须存在 phase=$phase", journal.query503Receipt(commandId, phase)).let {
            journal.query503Receipt(commandId, phase)!!
        }

    private fun ledgerOutcome(transport: FakeTransport, commandId: String): String? {
        transport.serverMessage(replayRequestFrame())
        val replay = socketType(transport, MessageTypes.SOCKET_MESSAGE_LIST).lastOrNull { f ->
            f["list"]?.jsonArray?.singleOrNull()?.jsonObject?.get("type")?.jsonPrimitive?.content == "904"
        } ?: return null
        val entries = replay["list"]!!.jsonArray.single().jsonObject["entries"]!!.jsonArray
        return entries.singleOrNull { it.jsonObject["commandId"]!!.jsonPrimitive.content == commandId }
            ?.jsonObject?.get("outcome")?.jsonPrimitive?.content
    }

    // ---- ① 双相位持久确认：全字段匹配 ACK 才完成；正文 ACK ≠ 成功；真实 timeCost 保留 ----

    @Test
    fun `正文与回执分别持久确认-匹配ACK才完成-904不合成`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000001"
        driveSuccessfulExecution(transport, journal, commandId, executions)

        // 记录 = 实际签名帧身份（eventId/digest 与 wire 帧一致；digest 用协议算法对实际 list 计算）
        val bodyFrame = bodyFrames(transport).single()
        val bodyEventId = bodyFrame["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content
        val bodyDigest = FrameAuth.payloadDigestOfList(bodyFrame["list"])
        val bodyRecord = recordOf(journal, commandId, Query503Phase.BODY)
        assertEquals(bodyEventId, bodyRecord.eventId)
        assertEquals("持久 digest = 实际 wire 帧协议 payloadDigest（JCS(list)）", bodyDigest, bodyRecord.payloadDigest)
        assertTrue("ws.send(true) 后仅 SENT（本地出向接纳）", bodyRecord.sent())
        assertFalse("未确认", bodyRecord.confirmed())

        val resultFrame = resultFrames(transport, commandId).single()
        val resultEventId = resultFrame["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content
        val resultDigest = FrameAuth.payloadDigestOfList(resultFrame["list"])
        val resultRecord = recordOf(journal, commandId, Query503Phase.RESULT)
        assertEquals(resultEventId, resultRecord.eventId)
        assertEquals(resultDigest, resultRecord.payloadDigest)
        val resultBean = codec.beans(resultFrame["list"]!!).single()
        assertEquals("真实执行耗时原样保留（不为 0 合成）", 48_895L, resultBean.timeCost)

        // 904 诚实：result 未确认前 outcome 停在待确认（空串）
        assertEquals("result 未确认 → 904 outcome 待确认", "", ledgerOutcome(transport, commandId))

        // 正文 ACK 落地：BODY 确认 ≠ 业务成功
        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.BODY).confirmed())
        assertFalse(recordOf(journal, commandId, Query503Phase.RESULT).confirmed())
        assertEquals("正文已确认但 result 未确认 → 904 仍不报 success", "", ledgerOutcome(transport, commandId))

        // result ACK 落地 → RESULT 确认 → 台账才推进 success
        transport.serverMessage(ackFrame(commandId, "result", resultEventId, resultDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.RESULT).confirmed())
        assertEquals("result 确认后 904 报 success（真实回执已被服务端持久接纳）", "success", ledgerOutcome(transport, commandId))
        loop.stop()
    }

    // ---- ② send=true 后断线未确认：hello_ack 后仅 probe，零重复正文零 UI 重跑 ----

    @Test
    fun `断线ACK丢失-重连仅probe恢复-零重复正文`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, executions, scheduler)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000002"
        driveSuccessfulExecution(transport, journal, commandId, executions)
        val bodyEventId = bodyFrames(transport).single().let { it["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content }
        val bodyDigest = recordOf(journal, commandId, Query503Phase.BODY).payloadDigest
        val resultEventId = resultFrames(transport, commandId).single().let { it["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content }
        val resultDigest = recordOf(journal, commandId, Query503Phase.RESULT).payloadDigest

        // 断线（服务端未持久确认）→ 重连 → hello_ack → flush（全 DONE 无重放）→ 只读 probe
        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())

        assertEquals("零重复正文（不自动重投）", 1, bodyFrames(transport).size)
        assertEquals("零重复回执", 1, resultFrames(transport, commandId).size)
        assertEquals("零 UI 重跑", 1, executions.get())

        val probes = probeFrames(transport)
        assertEquals("body+result 各一条不含正文的 probe", 2, probes.size)
        for ((phase, eventId, digest) in listOf(
            Triple("body", bodyEventId, bodyDigest),
            Triple("result", resultEventId, resultDigest),
        )) {
            val probe = probes.single { it["list"]!!.jsonArray.single().jsonObject["phase"]!!.jsonPrimitive.content == phase }
            assertEquals("probe meta.commandId=原指令", commandId, probe["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content)
            assertNotEquals("probe 自身 eventId 为新身份", eventId, probe["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content)
            val item = probe["list"]!!.jsonArray.single().jsonObject
            assertEquals("904", item["type"]!!.jsonPrimitive.content)
            assertEquals("query503_receipt_v1", item["request"]!!.jsonPrimitive.content)
            assertEquals("eventId=原事件", eventId, item["eventId"]!!.jsonPrimitive.content)
            assertEquals("digest=原实际发送帧 digest", digest, item["payloadDigest"]!!.jsonPrimitive.content)
        }

        // probe 命中：服务端重发确认 → 状态恢复
        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest))
        transport.serverMessage(ackFrame(commandId, "result", resultEventId, resultDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.BODY).confirmed())
        assertTrue(recordOf(journal, commandId, Query503Phase.RESULT).confirmed())
        loop.stop()
    }

    // ---- ③ 伪造/不匹配 ACK 拒绝且不回帧；重复 ACK 幂等 ----

    @Test
    fun `伪造与不匹配ACK拒绝-无乒乓-重复幂等`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000003"
        driveSuccessfulExecution(transport, journal, commandId, executions)
        val bodyEventId = recordOf(journal, commandId, Query503Phase.BODY).eventId
        val bodyDigest = recordOf(journal, commandId, Query503Phase.BODY).payloadDigest

        val before = transport.sent.size
        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, "f".repeat(64))) // 错 digest
        // 错 commandId（合法 UUID 形态——线缆合规的跨指令伪造，走验签后由身份匹配拒绝）
        transport.serverMessage(ackFrame("22222222-aaaa-4bbb-8ccc-000000000003", "body", bodyEventId, bodyDigest))
        transport.serverMessage(ackFrame(commandId, "result", bodyEventId, bodyDigest)) // 错 phase（无 result 记录）
        transport.serverMessage(ackFrame(commandId, "body", "forged-event", bodyDigest)) // 错 eventId
        assertEquals("全部拒收：不产生任何回帧（无确认乒乓）", before, transport.sent.size)
        assertFalse(recordOf(journal, commandId, Query503Phase.BODY).confirmed())

        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest)) // 真实 ACK
        assertTrue("真实 ACK 后应确认（events=${events.takeLast(12)}）", recordOf(journal, commandId, Query503Phase.BODY).confirmed())
        val after = transport.sent.size
        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest)) // 重复 ACK
        assertEquals("重复确认幂等：无新回帧", after, transport.sent.size)
        loop.stop()
    }

    // ---- ④ 正文已确认、result 未确认：重连只 probe result ----

    @Test
    fun `正文已确认结果未确认-重连仅probe result`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, executions, scheduler)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000004"
        driveSuccessfulExecution(transport, journal, commandId, executions)
        val bodyEventId = recordOf(journal, commandId, Query503Phase.BODY).eventId
        val bodyDigest = recordOf(journal, commandId, Query503Phase.BODY).payloadDigest
        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest))

        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())

        val probes = probeFrames(transport)
        assertEquals("仅 result 一条 probe（body 已确认不再探测）", 1, probes.size)
        assertEquals("result", probes.single()["list"]!!.jsonArray.single().jsonObject["phase"]!!.jsonPrimitive.content)
        assertEquals("零重复正文", 1, bodyFrames(transport).size)
        loop.stop()
    }

    @Test
    fun `missing version refuses UI and never uses legacy publication`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        transport.serverMessage(helloAckText())
        val id = "11111111-aaaa-4bbb-8ccc-000000000005"
        transport.serverMessage(command503Frame(id, epoch = 1, receiptVersion = null))
        assertEquals(0, executions.get())
        assertEquals(0, bodyFrames(transport).size)
        assertEquals(101010, codec.beans(resultFrames(transport, id).single()["list"]!!).single().errorCode)
        assertTrue(journal.entries().none { it.frameText.contains(id) })
        loop.stop()
    }

    @Test
    fun `不支持版本明确失败-不执行`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        transport.serverMessage(helloAckText())
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000006"
        transport.serverMessage(command503Frame(commandId, epoch = 1, receiptVersion = 2))
        assertEquals("不支持版本不得执行 UI", 0, executions.get())
        assertEquals("无正文发布", 0, bodyFrames(transport).size)
        val refusal = resultFrames(transport, commandId).single()
        val bean = codec.beans(refusal["list"]!!).single()
        assertEquals("101010 不支持版本明确失败", 101010, bean.errorCode)
        assertEquals("unsupported_query_receipt", ledgerOutcome(transport, commandId))
        loop.stop()
    }

    // ---- ⑦ 跨配对（deviceId 变化）→ 不探测不补投 ----

    @Test
    fun `跨配对不探测`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-000000000007"
        driveSuccessfulExecution(transport, journal, commandId, executions)
        loop.stop()

        // 新配对（deviceId 不同）同 journal：hello_ack 后零 probe
        serverSequencer = SendSequencer() // 新会话新验证器：入向 seq 自 1 重新起算
        val transport2 = FakeTransport()
        val loop2 = newLoop(transport2, journal, AtomicInteger(), deviceId = "device-other-pairing")
        loop2.start()
        transport2.serverMessage(helloAckText())
        assertEquals("跨配对：零 probe（记录保留，不探测不补投）", 0, probeFrames(transport2).size)
        assertEquals("零正文补投", 0, bodyFrames(transport2).size)
        loop2.stop()
    }

    // ---- ⑧ 记录过期 → 不再探测（保持 UNKNOWN） ----

    @Test
    fun `记录过期不再探测`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, executions, scheduler)
        loop.start()
        driveSuccessfulExecution(transport, journal, "11111111-aaaa-4bbb-8ccc-000000000008", executions)

        now += 25L * 3_600_000L // 越过 24h 记录有效期
        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())
        assertEquals("过期记录零 probe（服务端确认亦已过期，无法恢复→UNKNOWN）", 0, probeFrames(transport).size)
        loop.stop()
    }

    // ---- ⑨ 进程重启（journal 快照重读）→ 待确认记录 probe 恢复 ----

    @Test
    fun `进程重启持久记录probe恢复`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        driveSuccessfulExecution(transport, journal, "11111111-aaaa-4bbb-8ccc-000000000009", executions)
        loop.stop()

        val revived = journal.snapshot() // 模拟进程重启重读 SQLite
        serverSequencer = SendSequencer() // 新会话新验证器：入向 seq 自 1 重新起算
        val transport2 = FakeTransport()
        val loop2 = newLoop(transport2, revived, AtomicInteger())
        loop2.start()
        transport2.serverMessage(helloAckText())
        assertEquals("重启后 body+result 各一条 probe（只读对账恢复）", 2, probeFrames(transport2).size)
        assertEquals("零正文补投", 0, bodyFrames(transport2).size)
        loop2.stop()
    }

    // ---- ⑨b ACK 次序颠倒（result 先于 body）：确认与台账推进次序无关 ----

    @Test
    fun `ACK次序颠倒-result先body后-确认次序无关`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-00000000000b"
        driveSuccessfulExecution(transport, journal, commandId, executions)
        val bodyEventId = recordOf(journal, commandId, Query503Phase.BODY).eventId
        val bodyDigest = recordOf(journal, commandId, Query503Phase.BODY).payloadDigest
        val resultEventId = resultFrames(transport, commandId).single().let { it["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content }
        val resultDigest = recordOf(journal, commandId, Query503Phase.RESULT).payloadDigest

        // result ACK 先到（线上对 success 不可达——服务端强制正文先行；此处验证端侧
        // 消费次序无关性：RESULT 确认即台账 success，BODY 随后确认，互不阻塞）
        transport.serverMessage(ackFrame(commandId, "result", resultEventId, resultDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.RESULT).confirmed())
        assertFalse("body 未确认不受 result 确认影响", recordOf(journal, commandId, Query503Phase.BODY).confirmed())
        assertEquals("result 已确认 → 台账 success（次序颠倒不改变语义）", "success", ledgerOutcome(transport, commandId))

        transport.serverMessage(ackFrame(commandId, "body", bodyEventId, bodyDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.BODY).confirmed())
        assertEquals(1, executions.get())
        loop.stop()
    }

    // ---- ⑩ 失败 result（无正文）也可获持久确认；台账保持 failure ----

    @Test
    fun `失败result无正文可确认-台账failure保持`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions, failFirst = 1)
        loop.start()
        val commandId = "11111111-aaaa-4bbb-8ccc-00000000000a"
        transport.serverMessage(helloAckText())
        transport.serverMessage(command503Frame(commandId, epoch = 1))
        assertEquals(1, executions.get())
        assertEquals("失败无正文发布", 0, bodyFrames(transport).size)
        assertEquals("失败回执存在", 1, resultFrames(transport, commandId).size)

        // 失败回执同样走持久确认（errorCode!=0 可无正文确认）
        val resultFrame = resultFrames(transport, commandId).single()
        val resultEventId = resultFrame["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content
        val resultDigest = FrameAuth.payloadDigestOfList(resultFrame["list"])
        transport.serverMessage(ackFrame(commandId, "result", resultEventId, resultDigest))
        assertTrue(recordOf(journal, commandId, Query503Phase.RESULT).confirmed())
        assertEquals("失败台账不被确认改写为 success", "failure", ledgerOutcome(transport, commandId))
        loop.stop()
    }

    // ---- ⑪ 旧 DONE 出向条目不复活（无记录=不探测不重放） ----

    @Test
    fun `旧DONE不复活-无记录不探测`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        // 历史任务（a18125cf 形态）：出向 journal 已 DONE、无 503 持久确认记录
        journal.append(
            cn.worktool.open.core.protocol.delivery.JournalEntry(
                eventId = "de9e96cd-062c-4376-94e5-c12901d95a20",
                frameText = """{"socketType":2,"meta":{"eventId":"de9e96cd-062c-4376-94e5-c12901d95a20"}}""",
                createdAt = now - 3_600_000L, state = JournalState.DONE, attempts = 1,
            ),
        )
        val executions = AtomicInteger()
        val loop = newLoop(transport, journal, executions)
        loop.start()
        transport.serverMessage(helloAckText())
        Thread.sleep(150)
        assertEquals("旧 DONE 不重放", 0, frames(transport).count { f ->
            f["meta"]?.jsonObject?.get("eventId")?.jsonPrimitive?.content == "de9e96cd-062c-4376-94e5-c12901d95a20"
        })
        assertEquals("无记录零 probe（不扫描历史任务修复状态）", 0, probeFrames(transport).size)
        loop.stop()
    }
    @Test
    fun `UI outcome waits for result ACK and preserves failure`() {
        for (failure in listOf(0, 201099)) {
            val transport = FakeTransport()
            val journal = InMemoryJournalStore()
            val observed = mutableListOf<Boolean>()
            serverSequencer = SendSequencer()
            val loop = newLoop(transport, journal, AtomicInteger(), failFirst = failure, observed = observed)
            val id = java.util.UUID.randomUUID().toString()
            loop.start()
            transport.serverMessage(helloAckText())
            transport.serverMessage(command503Frame(id, 1))
            assertTrue("local send must not update UI", observed.isEmpty())
            journal.query503Receipt(id, Query503Phase.BODY)?.let {
                transport.serverMessage(ackFrame(id, "body", it.eventId, it.payloadDigest))
            }
            assertTrue(observed.isEmpty())
            val result = recordOf(journal, id, Query503Phase.RESULT)
            transport.serverMessage(ackFrame(id, "result", result.eventId, result.payloadDigest))
            assertEquals(listOf(failure == 0), observed)
            loop.stop()
        }
    }

}
