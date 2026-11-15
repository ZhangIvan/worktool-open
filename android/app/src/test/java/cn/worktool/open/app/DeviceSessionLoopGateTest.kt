/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.risk.RiskLevel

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
import cn.worktool.open.feature.executor.runtime.PauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import cn.worktool.open.feature.executor.commands.GetDeviceResourceExecutor
import cn.worktool.open.feature.executor.ports.DeviceResourcePort
import cn.worktool.open.feature.executor.ports.DeviceResourceSnapshot
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * U3/U4/采纳#12 执行回路新门测试（docs/16；JVM 级联——协议帧真实走
 * FrameVerifier/InboundCommandGate/CommandRunner 全链，传输 Fake）。
 *
 * - U3：暂停拦截指令经 onDeferred 上抛（SessionRuntime → PauseManager.enqueue 接线源）；
 * - U4：dispatch 帧 meta.ts 超 TTL → SKIPPED(过期) 回执（errorCode=101007 +
 *   metaJson.skipped=expired）不下发执行器；重复投递幂等回执；
 * - 采纳 #12：retryCountProvider 注入失败重试（0=首错即停；N 次重试后成功）。
 */
class DeviceSessionLoopGateTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    // ---- 可编排执行器（203）：失败 N 次后成功 / 恒成功 / 计数 ----

    private class FlakyExecutor(
        val clicks: AtomicInteger,
        val failFirst: Int,
        /** 风险级可配（L0-only 重试护栏反例用；默认 L1=写指令形态） */
        private val risk: cn.worktool.open.feature.executor.risk.RiskLevel = cn.worktool.open.feature.executor.risk.RiskLevel.L1,
        private val throwOnFailure: Boolean = false,
    ) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.SEND_MESSAGE
        override fun riskLevel(intent: CommandIntent) = risk
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType,
            riskLevel = risk,
            target = (intent as CommandIntent.SendText).targetRoom,
            paramsSummary = "flaky",
            steps = listOf(
                PlanStep("flaky-step", "执行") { _ ->
                    val n = clicks.incrementAndGet()
                    if (throwOnFailure && n <= failFirst) error("planned-throw-$n")
                    if (n <= failFirst) StepOutcome.failure(201001, "planned-fail-$n") else StepOutcome.success()
                },
            ),
        )
    }

    private class AlwaysPausedPauseManager : PauseManager {
        override fun isPaused(): Boolean = true
        override fun pauseSource(): String? = "runtime-window"
    }

    private class StubDriver : UiDriver {
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) = Unit
        override fun nowMillis(): Long = 0L
    }

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = mutableListOf<String>()
        var uncertainReportSend = false
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text)
            if (uncertainReportSend && text.contains("\"socketType\":2")) return false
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

    /** 服务端侧帧构造器（与设备同 token；ts 由 clock 注入——TTL 场景给旧时间）。 */
    private fun serverBuilder(ts: Long) = FrameBuilder(
        codec = codec,
        deviceToken = { token },
        tokenVersion = { 1 },
        crypto = null,
        clock = { ts },
        sequencer = SendSequencer().apply { next() },
    )

    private fun helloAckText(builder: FrameBuilder, seq: Long = 1, nonce: String = "7e3b98e90a47796c8e86633fddac8d8f"): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val ts = now
        val hmac = FrameAuth.hmacHex(token, "", eventId, seq, ts, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            kotlinx.serialization.json.buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", ts)
                put("resumeFromSeq", seq)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, ts, nonce, hmac, seq, eventId, "", 1)))
            },
        )
    }

    private fun commandFrame(builder: FrameBuilder, commandId: String, payloadTs: Long? = null, type: Int = MessageTypes.SEND_MESSAGE, objectName: String? = null): String = builder.build(
        socketType = MessageTypes.SOCKET_MESSAGE_LIST,
        commandId = commandId,
        apiSend = 1,
        list = listOf(
            WeworkMessageBean(
                type = type,
                roomType = 1,
                extras = buildMap {
                    put("targetRoom", JsonPrimitive("e2e群"))
                    put("receivedContent", JsonPrimitive("x"))
                    put("epoch", JsonPrimitive(1))
                    if (type == 503) put("queryReceiptVersion", JsonPrimitive(1))
                    if (type == 508) put("queryResultVersion", JsonPrimitive(1))
                    // 2026-11-15 W6C4：501 selectList 必填口径——传输层测试帧携带合法名单
                    if (type == 501) put("selectList", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("synthetic-name"))))
                    // U4：载荷 ts = 指令原创建时间（server flushQueued 注入点；帧 meta.ts
                    // 恒新鲜——FrameVerifier ±30s 冻结规则，TTL 判定源不可用帧时间戳）
                    payloadTs?.let { put("ts", JsonPrimitive(it)) }
                    objectName?.let { put("objectName", JsonPrimitive(it)) }
                },
            ),
        ),
    ).text

    /**
     * 服务端回执帧（socketType=3，re-write 形态：同 commandId + 结果载荷、无 epoch、
     * 新 eventId——gateway rememberReceipt/writeReceipt 的线缆形状）。
     */
    private fun receiptFrame(builder: FrameBuilder, commandId: String): String = builder.build(
        socketType = MessageTypes.SOCKET_RAW_CONFIRM,
        commandId = commandId,
        apiSend = 1,
        list = listOf(
            WeworkMessageBean(
                type = MessageTypes.SEND_MESSAGE,
                errorCode = 0,
                metaJson = """{"dispatchId":"$commandId"}""",
            ),
        ),
    ).text

    private fun newLoop(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        registry: ExecutorRegistry,
        pause: PauseManager,
        events: MutableList<String>,
        onDeferred: ((String, Int, Long) -> Unit)? = null,
        ttlMillis: (() -> Long?)? = null,
        retryCount: (() -> Int)? = null,
        driver: UiDriver = StubDriver(),
        dryRun: (() -> Boolean)? = null,
        configurationVersion: () -> Long? = { 0L },
        onResult: ((String, Int, Int, Boolean) -> Unit)? = null,
        queryFactory: ((cn.worktool.open.feature.executor.query.QueryResultSink, StructuredResultSink) -> ExecutorRegistry)? = null,
        batchHook: (() -> List<cn.worktool.open.feature.executor.ports.TargetOutcome>)? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-gate",
            deviceTokenHex = tokenHex,
            tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/gate",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = ImmediateScheduler(),
            clock = { now },
            registry = registry,
            queryRegistryFactory = queryFactory,
            takeBatchOutcomes = batchHook,
            driverProvider = { driver },
            pauseManager = pause,
            transportFactory = FakeTransport.Factory(transport),
            onEvent = { events.add(it) },
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onDeferred = onDeferred,
            expiredTtlMillis = ttlMillis,
            retryCountProvider = retryCount,
            dryRunGate = dryRun,
            configurationVersion = configurationVersion,
            onExecResult = onResult,
        )
    }

    @Test
    fun `configuration not ready rejects real command before executor or dry run`() {
        for (dry in listOf(false, true)) {
            val transport = FakeTransport()
            val clicks = AtomicInteger()
            val loop = newLoop(transport, InMemoryJournalStore(),
                ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0)),
                pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
                events = mutableListOf(), dryRun = { dry }, configurationVersion = { null })
            loop.start()
            transport.serverMessage(helloAckText(serverBuilder(now)))
            transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000099"))
            assertEquals(0, clicks.get())
            val confirm = transport.sent.last { it.contains("\"socketType\":3") }
            val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
            assertEquals(cn.worktool.open.feature.executor.exec.ExecutorErrorCodes.ACTION_REJECTED, bean.errorCode)
            assertTrue(bean.errorReason!!.contains("安全配置"))
            loop.stop()
        }
    }

    @Test
    fun `configuration transition in dry run or TTL decision cannot adopt new revision`() {
        for (transitionAt in listOf("dry", "ttl")) {
            var revision = 0L
            val transport = FakeTransport()
            val clicks = AtomicInteger()
            val loop = newLoop(transport, InMemoryJournalStore(),
                ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0)),
                pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
                events = mutableListOf(), configurationVersion = { revision },
                dryRun = { if (transitionAt == "dry") revision++; false },
                ttlMillis = { if (transitionAt == "ttl") revision++; 2 * 3_600_000L })
            loop.start()
            transport.serverMessage(helloAckText(serverBuilder(now)))
            transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000098"))
            assertEquals("transition=$transitionAt", 0, clicks.get())
            val confirm = transport.sent.last { it.contains("\"socketType\":3") }
            val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
            assertEquals(cn.worktool.open.feature.executor.exec.ExecutorErrorCodes.ACTION_REJECTED, bean.errorCode)
            loop.stop()
        }
    }

    // ---- U4：TTL 过期 → SKIPPED 回执，不下发执行器 ----

    @Test
    fun `U4-过期指令-SKIPPED 回执不下发执行器`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = events,
            ttlMillis = { 2 * 3_600_000L },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))

        // 帧签名新鲜（过 FrameVerifier ±30s），载荷 ts = 指令原创建时间（3 小时前，
        // 服务端积压 3h 后 flushQueued 重建帧下发的形态）→ 超 2h TTL → 跳过
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000001", payloadTs = now - 3 * 3_600_000L))

        assertEquals("过期指令不得执行", 0, clicks.get())
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val obj = Json.parseToJsonElement(confirm).jsonObject
        val bean = codec.beans(obj["list"]!!).single()
        assertEquals(101007, bean.errorCode)
        assertEquals("指令已过期跳过执行", bean.errorReason)
        assertEquals(
            "expired",
            Json.parseToJsonElement(bean.metaJson!!).jsonObject["skipped"]!!.jsonPrimitive.content,
        )
        assertTrue(events.any { it.contains("指令已过期跳过执行") })
        loop.stop()
    }

    @Test
    fun `U4-新鲜指令-TTL 内照常执行`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
            ttlMillis = { 2 * 3_600_000L },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000002", payloadTs = now - 60_000L))
        assertEquals(1, clicks.get())
        loop.stop()
    }

    @Test
    fun `U4-载荷无 ts-退化为帧时间戳（新鲜恒执行-如实登记的边界）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = events,
            ttlMillis = { 2 * 3_600_000L },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        // 无载荷 ts：receivedAt 退化 frame.meta.ts（±30s 验证窗内恒新鲜 → 门不触发）
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000003"))
        assertEquals(1, clicks.get())
        loop.stop()
    }

    @Test
    fun `U4-TTL 未启用-过期指令照常执行（默认行为不变）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
            ttlMillis = null,
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000004", payloadTs = now - 9 * 3_600_000L))
        assertEquals(1, clicks.get())
        loop.stop()
    }

    @Test
    fun `U4-重复投递过期指令-幂等回执不复活`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
            ttlMillis = { 2 * 3_600_000L },
        )
        loop.start()
        // 同一 builder 承载两帧（seq 2→3 严格递增，冻结入站规则 §5.2.4）
        val builder = serverBuilder(now)
        transport.serverMessage(helloAckText(builder))
        transport.serverMessage(commandFrame(builder, "11111111-aaaa-4bbb-8ccc-000000000005", payloadTs = now - 3 * 3_600_000L))
        val sentOnce = transport.sent.count { it.contains("\"socketType\":3") }
        // 服务端重投同 commandId（journal 去重）→ 幂等回执，仍不执行
        transport.serverMessage(commandFrame(builder, "11111111-aaaa-4bbb-8ccc-000000000005", payloadTs = now - 3 * 3_600_000L))
        assertEquals(0, clicks.get())
        assertEquals("幂等回执（重投一帧）", sentOnce + 1, transport.sent.count { it.contains("\"socketType\":3") })
        loop.stop()
    }

    // ---- U3：暂停拦截 → onDeferred 上抛 ----

    @Test
    fun `U3-暂停拦截指令-onDeferred 上抛（待执行队列数据源）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val deferred = mutableListOf<Triple<String, Int, Long>>()
        val events = mutableListOf<String>()
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = AlwaysPausedPauseManager(),
            events = events,
            onDeferred = { id, type, at -> deferred.add(Triple(id, type, at)) },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000006", payloadTs = now - 1_000L))

        assertEquals("暂停期不得执行", 0, clicks.get())
        assertEquals(listOf("11111111-aaaa-4bbb-8ccc-000000000006"), deferred.map { it.first })
        assertEquals(MessageTypes.SEND_MESSAGE, deferred.single().second)
        // 0bbf0f2 起暂停路径经 consumePausedCommand：入队动作即 onDeferred 上抛
        // （上方已断言），事件面为暂停拦截留痕（旧「已入待执行队列」文案已随重构移除——
        // 基线即红的陈旧断言，本轮按现行为修正，不改变生产语义）。
        assertTrue(events.any { it.contains("暂停拦截") })
        loop.stop()
    }

    @Test
    fun `U3-未注入 onDeferred-暂停拦截静默（历史行为兼容）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = AlwaysPausedPauseManager(),
            events = mutableListOf(),
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000007"))
        assertEquals(0, clicks.get()) // 不崩、不执行
        loop.stop()
    }

    // ---- 采纳 #12：失败重试可配 ----

    @Test
    fun `重试-默认0-首错即停（历史语义保持）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 99, risk = cn.worktool.open.feature.executor.risk.RiskLevel.L0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
            retryCount = { 0 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000008"))
        assertEquals("0 重试 = 只执行 1 次", 1, clicks.get())
        loop.stop()
    }

    @Test
    fun `重试护栏-L1写指令失败不自动重试（第三方二-2反例）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 2)) // 默认 L1
        val events = mutableListOf<String>()
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = events,
            retryCount = { 5 }, // 即便配置 5 次重试，L1 也不重跑（防重复副作用）
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-00000000000a"))
        assertEquals("L1 失败 = 只执行 1 次（不重试）", 1, clicks.get())
        loop.stop()
    }

    @Test
    fun `重试-2次-第3次尝试成功`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(resourceExecutor(clicks, failFirst = 2))
        val events = mutableListOf<String>()
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = events,
            retryCount = { 2 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000009", type = 513))
        assertEquals("2 次重试 = 共 3 次尝试", 3, clicks.get())
        assertTrue(events.any { it.contains("1/2 次重试") })
        // 终态回执成功（最后尝试成功）
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals(0, bean.errorCode)
        loop.stop()
    }

    @Test
    fun `重试-耗尽仍失败-终态失败回执`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(resourceExecutor(clicks, failFirst = 99))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
            retryCount = { 1 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-00000000000a", type = 513))
        assertEquals(2, clicks.get()) // 1 次初始 + 1 次重试
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals(ExecutorErrorCodes.STEP_ERROR, bean.errorCode)
        assertTrue(bean.errorReason.orEmpty().contains("planned-fail-2"))
        loop.stop()
    }

    @Test
    fun `重试-暂停期指令不重试（PAUSED 优先）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = AlwaysPausedPauseManager(),
            events = mutableListOf(),
            retryCount = { 5 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-00000000000b"))
        assertEquals("暂停拦截非 FAILED，不进重试循环", 0, clicks.get())
        loop.stop()
    }

    // ---- 会话 21 回归：服务端回执帧（socketType=3）不入门禁（拒旧误伤/重 ack 乒乓） ----

    @Test
    fun `回执帧-不入门禁不执行不重发回执-消拒旧误伤`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = events,
        )
        loop.start()
        val builder = serverBuilder(now)
        transport.serverMessage(helloAckText(builder))
        // 指令照常执行（载荷带 epoch=1002，水位推进至 1002）
        transport.serverMessage(commandFrame(builder, "11111111-aaaa-4bbb-8ccc-00000000000c"))
        assertEquals(1, clicks.get())
        val confirmsBefore = transport.sent.count { it.contains("\"socketType\":3") }
        // 服务端回执重写帧（同 commandId、无 epoch、新 eventId、seq 接续）——历史实现
        // 入门禁：epoch=0 < 水位 →「拒旧」误伤日志；若改为去重命中又触发重 ack（与
        // 服务端回执重写互为因果 = 乒乓循环）。正确语义：回执帧单向信息，静默消费。
        transport.serverMessage(receiptFrame(builder, "11111111-aaaa-4bbb-8ccc-00000000000c"))
        assertEquals("回执帧不得触发执行", 1, clicks.get())
        assertEquals("回执帧不得重发结果回执（防乒乓）", confirmsBefore, transport.sent.count { it.contains("\"socketType\":3") })
        assertTrue("回执帧不得产生拒旧误伤日志", events.none { it.contains("拒旧") })
        loop.stop()
    }

    // ---- 会话 21 回归：出站 RAW_CONFIRM 载荷回填会话 epoch（spec §5.7.2 对偶面） ----

    @Test
    fun `RAW_CONFIRM-载荷回填会话 epoch-取已应用水位`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        // 指令载荷 epoch=1002 → 门禁接受后水位=1002 → 回执载荷须回填该会话 epoch
        val builder = serverBuilder(now)
        transport.serverMessage(
            builder.build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                commandId = "11111111-aaaa-4bbb-8ccc-00000000000d",
                apiSend = 1,
                list = listOf(
                    WeworkMessageBean(
                        type = MessageTypes.SEND_MESSAGE,
                        roomType = 1,
                        extras = buildMap {
                            put("targetRoom", JsonPrimitive("e2e群"))
                            put("receivedContent", JsonPrimitive("x"))
                            put("epoch", JsonPrimitive(1002))
                        },
                    ),
                ),
            ).text,
        )
        assertEquals(1, clicks.get())
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals(
            "回执载荷须携带会话 epoch（服务端对账/审计证据面）",
            "1002",
            (bean.extras["epoch"] as? JsonPrimitive)?.content,
        )
        loop.stop()
    }

    @Test
    fun `RAW_CONFIRM-无已应用 epoch-回填 0（904 epoch≥0 同语义）`() {
        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val registry = ExecutorRegistry.of(FlakyExecutor(clicks, failFirst = 0))
        val loop = newLoop(
            transport, InMemoryJournalStore(), registry,
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(),
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        // 缺 epoch 指令（=0，不拒旧仅去重）→ 执行 → 回执 epoch=0（无已应用水位）
        transport.serverMessage(
            serverBuilder(now).build(
                socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                commandId = "11111111-aaaa-4bbb-8ccc-00000000000e",
                apiSend = 1,
                list = listOf(
                    WeworkMessageBean(
                        type = MessageTypes.SEND_MESSAGE,
                        roomType = 1,
                        extras = buildMap {
                            put("targetRoom", JsonPrimitive("e2e群"))
                            put("receivedContent", JsonPrimitive("x"))
                        },
                    ),
                ),
            ).text,
        )
        assertEquals(1, clicks.get())
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val bean = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals("0", (bean.extras["epoch"] as? JsonPrimitive)?.content)
        loop.stop()
    }
    @Test
    fun `L0 send failure must not repeat whole command`() {
        val transport = FakeTransport()
        val attempts = AtomicInteger()
        val loop = newLoop(
            transport, InMemoryJournalStore(),
            ExecutorRegistry.of(FlakyExecutor(attempts, failFirst = 2,
                risk = cn.worktool.open.feature.executor.risk.RiskLevel.L0)),
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(), retryCount = { 2 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000099"))
        assertEquals("203 side effects must execute at most once despite L0", 1, attempts.get())
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val result = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals(201001, result.errorCode)
        assertEquals("planned-fail-1", result.errorReason)
        loop.stop()
    }

    @Test
    fun `L0 send exception must not repeat whole command`() {
        val transport = FakeTransport()
        val attempts = AtomicInteger()
        val loop = newLoop(
            transport, InMemoryJournalStore(),
            ExecutorRegistry.of(FlakyExecutor(attempts, failFirst = 2,
                risk = cn.worktool.open.feature.executor.risk.RiskLevel.L0, throwOnFailure = true)),
            pause = cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),
            events = mutableListOf(), retryCount = { 2 },
        )
        loop.start()
        transport.serverMessage(helloAckText(serverBuilder(now)))
        transport.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000099"))
        assertEquals("203 side effects must execute at most once despite L0", 1, attempts.get())
        val confirm = transport.sent.last { it.contains("\"socketType\":3") }
        val result = codec.beans(Json.parseToJsonElement(confirm).jsonObject["list"]!!).single()
        assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
        assertTrue(result.errorReason.orEmpty().contains("planned-throw-1"))
        loop.stop()
    }

    private fun resourceExecutor(
        attempts: AtomicInteger,
        failFirst: Int,
        afterSnapshot: () -> Unit = {},
        publish: (kotlinx.serialization.json.JsonObject) -> Unit = {},
    ) = GetDeviceResourceExecutor(
        object : DeviceResourcePort {
            override fun snapshot(): DeviceResourceSnapshot {
                val n = attempts.incrementAndGet()
                if (n <= failFirst) error("planned-fail-$n")
                afterSnapshot()
                return DeviceResourceSnapshot(100, 50, 10, 5, 1000, 500,
                    deviceModel = "synthetic", androidVersion = "test", sdkVersion = 34)
            }
        },
        object : StructuredResultSink {
            override fun onStructuredResult(commandType: Int, payload: kotlinx.serialization.json.JsonObject) {
                publish(payload)
            }
        },
    )

    @Test
    fun `513 default zero negative and clamped retry counts preserve failure`() {
        for ((retry, expected) in listOf(null to 1, 0 to 1, -2 to 1, 99 to 6)) {
            val wire = FakeTransport()
            val attempts = AtomicInteger()
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(resourceExecutor(attempts, 99)),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                retryCount = retry?.let { count -> { count } })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000091", type = 513))
            assertEquals(expected, attempts.get())
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
            assertTrue(result.errorReason.orEmpty().contains("planned-fail-$expected"))
            loop.stop()
        }
    }

    @Test
    fun `513 success after snapshot retries publishes once and reports success`() {
        val wire = FakeTransport()
        val attempts = AtomicInteger()
        var publications = 0
        lateinit var loop: DeviceSessionLoop
        fun executor(sink: StructuredResultSink) = resourceExecutor(attempts, 2, publish = { payload ->
            publications++
            sink.onStructuredResult(513, payload)
        })
        loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), retryCount = { 5 }, queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000092", type = 513))
        assertEquals(3, attempts.get())
        assertEquals(1, publications)
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":2") })
        val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
        assertEquals(0, result.errorCode)
        loop.stop()
    }

    @Test
    fun `513 publishing failure never retries before or after attempted send`() {
        for (sendFirst in listOf(false, true)) {
            val wire = FakeTransport()
            val attempts = AtomicInteger()
            var publications = 0
            lateinit var loop: DeviceSessionLoop
            fun executor(sink: StructuredResultSink) = resourceExecutor(attempts, 0, publish = { payload ->
                publications++
                if (sendFirst) sink.onStructuredResult(513, payload)
                error("synthetic publish failure")
            })
            loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), retryCount = { 5 }, queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000093", type = 513))
            assertEquals(1, attempts.get())
            assertEquals(1, publications)
            assertEquals(if (sendFirst) 1 else 0, wire.sent.count { it.contains("\"socketType\":2") })
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
            assertTrue(result.errorReason.orEmpty().contains("synthetic publish failure"))
            loop.stop()
        }
    }

    @Test
    fun `513 uncertain publication followed by failure is never repeated`() {
        for (sendFirst in listOf(true)) {
            val wire = FakeTransport().apply { uncertainReportSend = true }
            val attempts = AtomicInteger()
            var publications = 0
            lateinit var loop: DeviceSessionLoop
            fun executor(sink: StructuredResultSink) = resourceExecutor(attempts, 0, publish = { payload ->
                publications++
                if (sendFirst) sink.onStructuredResult(513, payload)
                error("synthetic publish failure")
            })
            loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), retryCount = { 5 }, queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000093", type = 513))
            assertEquals(1, attempts.get())
            assertEquals(1, publications)
            assertEquals(if (sendFirst) 1 else 0, wire.sent.count { it.contains("\"socketType\":2") })
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
            assertTrue(result.errorReason.orEmpty().contains("synthetic publish failure"))
            loop.stop()
        }
    }

    @Test
    fun `513 pause after snapshot preserves deferred status and does not publish or repeat`() {
        val wire = FakeTransport()
        val attempts = AtomicInteger()
        var paused = false
        var publications = 0
        val deferred = mutableListOf<String>()
        val pause = object : PauseManager {
            override fun isPaused() = paused
            override fun pauseSource() = "synthetic pause"
        }
        val executor = resourceExecutor(attempts, 0, afterSnapshot = { paused = true }, publish = { publications++ })
        val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor), pause, mutableListOf(),
            onDeferred = { id, _, _ -> deferred.add(id) }, retryCount = { 5 })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000094", type = 513))
        assertEquals(1, attempts.get())
        assertEquals(0, publications)
        assertEquals(listOf("11111111-aaaa-4bbb-8ccc-000000000094"), deferred)
        assertTrue(wire.sent.none { it.contains("\"socketType\":3") })
        loop.stop()
    }

    @Test
    fun `W2-3 counterexample 513 terminal receipt precedes structured push on wire`() {
        // 反例回归（session21 FINDING-query-exec-result-after-rebuild）：原时序
        // 「执行中 socket2 推送先行、执行后 socket3 终态回执后发」——两帧之间断连
        // 即「推送已达而命令状态帧未处理」→ 服务端 ACK 死线迁 execution_unknown。
        // 修复后断言：同一 FIFO 队列上网序恒为终态先于推送（推送到达≠终态）。
        val wire = FakeTransport()
        val attempts = AtomicInteger()
        lateinit var loop: DeviceSessionLoop
        fun executor(sink: StructuredResultSink) = resourceExecutor(attempts, 0, publish = { payload ->
            sink.onStructuredResult(513, payload)
        })
        loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-0000000000b1", type = 513))
        assertEquals(1, attempts.get())
        val firstResult = wire.sent.indexOfFirst { it.contains("\"socketType\":3") }
        val firstPush = wire.sent.indexOfFirst { it.contains("\"socketType\":2") }
        assertTrue("终态回执索引($firstResult)必须先于结构化推送索引($firstPush)", firstResult >= 0 && firstPush > firstResult)
        // 正常 513 路径回归：推送恰好一次且含数据本体；终态成功回执 errorCode=0。
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":2") })
        val push = codec.beans(Json.parseToJsonElement(wire.sent[firstPush]).jsonObject["list"]!!).single()
        assertEquals(513, push.type)
        assertEquals("synthetic", push.extras["data"]!!.jsonObject["deviceModel"]!!.jsonPrimitive.content)
        val terminal = codec.beans(Json.parseToJsonElement(wire.sent[firstResult]).jsonObject["list"]!!).single()
        assertEquals(0, terminal.errorCode)
        loop.stop()
    }

    @Test
    fun `W2-3 fault injection refused push replay converges after reconnect with terminal first`() {
        // 故障注入：终态回执接纳后推送上网被拒（连接断开形态）→ 队列保留待发 →
        // 重连（新 hello_ack）flushPending 同 eventId 幂等重建重放 → 推送收敛送达；
        // 全程终态先行且不重复（无重试轰炸/不重发旧任务）。
        val wire = FakeTransport().apply { uncertainReportSend = true }
        val attempts = AtomicInteger()
        lateinit var loop: DeviceSessionLoop
        fun executor(sink: StructuredResultSink) = resourceExecutor(attempts, 0, publish = { payload ->
            sink.onStructuredResult(513, payload)
        })
        loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-0000000000b2", type = 513))
        assertEquals(1, attempts.get())
        // 断言一：终态已上网且先于推送首次尝试（被拒仍留痕于 wire.sent）。
        val firstResult = wire.sent.indexOfFirst { it.contains("\"socketType\":3") }
        val firstPush = wire.sent.indexOfFirst { it.contains("\"socketType\":2") }
        assertTrue("终态回执必须先于推送首投", firstResult >= 0 && firstPush > firstResult)
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":3") })
        // 重连：恢复发送 + 新 hello_ack（新 nonce/期望 seq=3）→ AtLeastOnce 冲刷重放。
        wire.uncertainReportSend = false
        wire.serverMessage(helloAckText(serverBuilder(now), seq = 3, nonce = "7e3b98e90a47796c8e86633fddac8d90"))
        // 断言二：推送经同 eventId 幂等重建重放后送达（首投留痕 + 重放 = 2 条记录）。
        val pushes = wire.sent.filter { it.contains("\"socketType\":2") }
        assertEquals(2, pushes.size)
        fun eventIdOf(text: String) =
            Json.parseToJsonElement(text).jsonObject["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content
        assertEquals("重放必须同 eventId（幂等重建，非新任务）", eventIdOf(pushes[0]), eventIdOf(pushes[1]))
        val replayBean = codec.beans(Json.parseToJsonElement(pushes[1]).jsonObject["list"]!!).single()
        assertEquals(513, replayBean.type)
        assertEquals("synthetic", replayBean.extras["data"]!!.jsonObject["deviceModel"]!!.jsonPrimitive.content)
        // 断言三：终态仍只一条且先于全部推送记录（状态机不被推送时序污染）。
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":3") })
        assertTrue(wire.sent.indexOfFirst { it.contains("\"socketType\":3") } < wire.sent.indexOfLast { it.contains("\"socketType\":2") })
        loop.stop()
    }

    // ---- W2D（查询推送终态顺序一致性；W2-3 513 修复向同竞态面全量对齐）----

    /** W2D 反例回归载体：指令步内推送后仍有后续步（复现「执行中推送先行」形态）。 */
    private fun immediatePushExecutor(type: Int, publishType: Int, pushes: Int, marker: String = "239"): (StructuredResultSink) -> CommandExecutor = { sink ->
        object : CommandExecutor {
            override val commandType = type
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            fun emit(index: Int) = sink.onStructuredResult(publishType, buildJsonObject {
                put("resultItemIndex", index)
                put("synthetic", "w2d-$type")
                if (publishType == 504 && type == 239) put("extraText", marker)
            })
            override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(type, RiskLevel.L0, "synthetic", "synthetic", listOf(
                PlanStep("emit", "执行中推送（终态尚未产生）") {
                    repeat(pushes - 1) { emit(it) }
                    StepOutcome.success()
                },
                PlanStep("tail", "推送后的后续步（拉开推送与终态的间隔）") {
                    if (pushes > 0) emit(pushes - 1)
                    StepOutcome.success()
                },
            ))
        }
    }

    private fun queryCommandFrame(builder: cn.worktool.open.core.protocol.session.FrameBuilder, commandId: String, type: Int,
        extras: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): String = builder.build(
        socketType = MessageTypes.SOCKET_MESSAGE_LIST,
        commandId = commandId,
        apiSend = 1,
        list = listOf(WeworkMessageBean(type = type, roomType = 1, extras = buildMap {
            put("epoch", JsonPrimitive(1))
            extras.forEach { (k, v) -> put(k, v) }
        })),
    ).text

    @Test
    fun `W2D counterexample immediate structured family terminal precedes push on wire`() {
        // 反例回归（W2D 全量盘点）：与 513 同竞态面的「执行期即时推送」族——原时序
        // 「执行中 socket2 推送先行、执行后 socket3 终态后发」，两帧间隔含整段 UI
        // 执行——连接在两帧之间断开即「推送已达而终态帧缺席」→ 服务端 ACK 死线迁
        // execution_unknown。修复后断言：同一 FIFO 队列上网序恒为终态先于推送。
        // 覆盖 214/239→504（别名通道，携 extraText=239 源标记）/306/504/505/511/
        // 512/515（513 已由 W2-3 测试覆盖；506/507 为 commit 缓冲族，见专项登记测试）。
        val group = { JsonPrimitive("synthetic-group") }
        val cases = listOf(
            Triple(214, mapOf("groupName" to group()), 214),
            Triple(239, mapOf("newGroupName" to group()), 504),
            Triple(306, emptyMap<String, kotlinx.serialization.json.JsonPrimitive>(), 306),
            Triple(504, mapOf("groupName" to group()), 504),
            Triple(505, emptyMap<String, kotlinx.serialization.json.JsonPrimitive>(), 505),
            Triple(511, mapOf("objectName" to JsonPrimitive("2026-11-05")), 511),
            Triple(512, mapOf("groupName" to group()), 512),
            Triple(515, mapOf("groupName" to group()), 515),
        )
        for ((index, case) in cases.withIndex()) {
            val (type, extras, pushType) = case
            val wire = FakeTransport()
            val published = mutableListOf<kotlinx.serialization.json.JsonObject>()
            val baseFactory = immediatePushExecutor(type, pushType, pushes = 1)
            val factory: (StructuredResultSink) -> CommandExecutor = { sink ->
                baseFactory(object : StructuredResultSink {
                    override fun onStructuredResult(commandType: Int, payload: kotlinx.serialization.json.JsonObject) {
                        published.add(payload)
                        sink.onStructuredResult(commandType, payload)
                    }
                })
            }
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(factory(StructuredResultSink { _, _ -> error("unbound") })),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                queryFactory = { _, sink -> ExecutorRegistry.of(factory(sink)) })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            val cid = "11111111-aaaa-4bbb-8ccc-0000000000e$index"
            wire.serverMessage(queryCommandFrame(serverBuilder(now), cid, type, extras))
            val firstResult = wire.sent.indexOfFirst { it.contains("\"socketType\":3") }
            val firstPush = wire.sent.indexOfFirst { it.contains("\"socketType\":2") }
            assertTrue("type=$type 终态回执索引($firstResult)必须先于结构化推送索引($firstPush)", firstResult >= 0 && firstPush > firstResult)
            assertEquals("type=$type 推送恰好一次", 1, wire.sent.count { it.contains("\"socketType\":2") })
            val push = codec.beans(Json.parseToJsonElement(wire.sent[firstPush]).jsonObject["list"]!!).single()
            assertEquals("type=$type 推送载荷指令号", pushType, push.type)
            assertEquals("type=$type 推送携带提交侧指令号", cid,
                Json.parseToJsonElement(wire.sent[firstPush]).jsonObject["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content)
            assertEquals("type=$type 发布载荷恰好一份", 1, published.size)
            // 239 别名通道源标记在发布载荷层保留（线上 extraText 字段经 bean 序列化
            // KNOWN_KEYS 投影为类型化字段——既有线缆形态，与本顺序车道无关）。
            if (type == 239) assertEquals("239", published.single()["extraText"]!!.jsonPrimitive.content)
            val terminal = codec.beans(Json.parseToJsonElement(wire.sent[firstResult]).jsonObject["list"]!!).single()
            assertEquals("type=$type 终态成功", 0, terminal.errorCode)
            loop.stop()
        }
    }

    @Test
    fun `W2D counterexample 508 incremental items flushed after terminal in FIFO order`() {
        // 508 v1（窗口最宽路径）：滚动逐群读取期间多次 501 项推送。修复后：全部项
        // 在终态回执接纳后按原 resultItemIndex 顺序冲刷（FIFO 保序、不丢不重），
        // emittedItemCount 计数语义不变（按发布时点已接纳发射计数）。
        val wire = FakeTransport()
        val factory = immediatePushExecutor(508, 501, pushes = 3)
        val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(factory(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
            queryFactory = { _, sink -> ExecutorRegistry.of(factory(sink)) })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        val cid = "11111111-aaaa-4bbb-8ccc-0000000000e8"
        wire.serverMessage(queryCommandFrame(serverBuilder(now), cid, 508, mapOf("queryResultVersion" to JsonPrimitive(1))))
        val firstResult = wire.sent.indexOfFirst { it.contains("\"socketType\":3") }
        val firstPush = wire.sent.indexOfFirst { it.contains("\"socketType\":2") }
        assertTrue("终态回执必须先于首个 501 项推送", firstResult >= 0 && firstPush > firstResult)
        val pushes = wire.sent.filter { it.contains("\"socketType\":2") }
        assertEquals("三项增量推送全部送达", 3, pushes.size)
        assertEquals("FIFO 保序：resultItemIndex 递增不乱序",
            listOf(0, 1, 2), pushes.map { codec.beans(Json.parseToJsonElement(it).jsonObject["list"]!!).single().extras["resultItemIndex"]!!.jsonPrimitive.int })
        assertEquals("推送均携带提交侧指令号", listOf(cid, cid, cid),
            pushes.map { Json.parseToJsonElement(it).jsonObject["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content })
        val terminal = codec.beans(Json.parseToJsonElement(wire.sent[firstResult]).jsonObject["list"]!!).single()
        assertEquals(0, terminal.errorCode)
        assertEquals("emittedItemCount 按已接纳发射计数", 3,
            Json.parseToJsonElement(terminal.metaJson!!).jsonObject["query508"]!!.jsonObject["emittedItemCount"]!!.jsonPrimitive.int)
        loop.stop()
    }

    @Test
    fun `W2D fault injection refused family push replays after reconnect with terminal first`() {
        // 故障注入（W2-3 513 注入用例的泛化车道复刻，512 代表）：终态接纳后推送
        // 上网被拒 → 重连 flushPending 同 eventId 幂等重建重放；终态唯一且恒先行
        // （无重试轰炸/不重发新任务）。
        val wire = FakeTransport().apply { uncertainReportSend = true }
        val factory = immediatePushExecutor(512, 512, pushes = 1)
        val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(factory(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
            queryFactory = { _, sink -> ExecutorRegistry.of(factory(sink)) })
        loop.start()
        wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(queryCommandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-0000000000e9", 512, mapOf("groupName" to JsonPrimitive("synthetic-group"))))
        val firstResult = wire.sent.indexOfFirst { it.contains("\"socketType\":3") }
        val firstPush = wire.sent.indexOfFirst { it.contains("\"socketType\":2") }
        assertTrue("终态回执必须先于推送首投", firstResult >= 0 && firstPush > firstResult)
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":3") })
        wire.uncertainReportSend = false
        wire.serverMessage(helloAckText(serverBuilder(now), seq = 3, nonce = "7e3b98e90a47796c8e86633fddac8d91"))
        val pushes = wire.sent.filter { it.contains("\"socketType\":2") }
        assertEquals("首投留痕 + 同 eventId 重放 = 2 条记录", 2, pushes.size)
        fun eventIdOf(text: String) =
            Json.parseToJsonElement(text).jsonObject["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content
        assertEquals("重放必须同 eventId（幂等重建，非新任务）", eventIdOf(pushes[0]), eventIdOf(pushes[1]))
        assertEquals(512, codec.beans(Json.parseToJsonElement(pushes[1]).jsonObject["list"]!!).single().type)
        assertEquals(1, wire.sent.count { it.contains("\"socketType\":3") })
        assertTrue(wire.sent.indexOfFirst { it.contains("\"socketType\":3") } < wire.sent.indexOfLast { it.contains("\"socketType\":2") })
        loop.stop()
    }

    @Test
    fun `W2D naturally safe raw query family rides terminal with no independent socket2 push`() {
        // 天然安全路径顺序断言（防回退）：501/502/509 查询结果只随终态回执 rawMsg
        // 上网（无独立 socket2 推送轨道）——不存在「推送先于终态」窗口，断言其
        // 不蜕变出独立推送帧。
        for (type in listOf(501, 502, 509)) {
            val wire = FakeTransport()
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(type, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                queryFactory = { sink, _ -> ExecutorRegistry.of(ownedExecutor(type, {
                    sink.onQueryResult(type, when (type) {
                        501 -> cn.worktool.open.feature.executor.query.QueryResult.GroupList(listOf("synthetic-name"))
                        502 -> cn.worktool.open.feature.executor.query.QueryResult.FriendList(listOf("synthetic-name"))
                        else -> cn.worktool.open.feature.executor.query.QueryResult.LocalFile("synthetic.bin", "/synthetic", 1L)
                    })
                })) })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            val cid = "11111111-aaaa-4bbb-8ccc-000000000f${(type % 100) / 10}${type % 10}"
            // 2026-11-15 W6C4：501 selectList 必填口径——测试帧携带合法名单过解析层
            wire.serverMessage(queryCommandFrame(serverBuilder(now), cid, type,
                extras = if (type == 501) mapOf("selectList" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("synthetic-name")))) else emptyMap()))
            assertEquals("type=$type 无独立 socket2 推送", 0, wire.sent.count { it.contains("\"socketType\":2") })
            val terminals = wire.sent.filter { it.contains("\"socketType\":3") }
            assertEquals("type=$type 终态恰好一条", 1, terminals.size)
            val result = codec.beans(Json.parseToJsonElement(terminals.single()).jsonObject["list"]!!).single()
            assertEquals(0, result.errorCode)
            assertTrue("type=$type 数据本体随终态 rawMsg 上网", result.rawMsg!!.contains("synthetic"))
            loop.stop()
        }
    }

    @Test
    fun `W2D registered commit buffered 506-507 push enqueues adjacent to terminal in same journal FIFO`() {
        // 登记性顺序断言（防回退）：506/507（commit 缓冲族）维持原时序——推送经
        // scope.commit() 在执行成功后、终态回执组装前于同线程**相邻**入同一 journal
        // FIFO（两 enqueue 之间无 I/O/无 UI 步）。断连时两帧要么同批未达、要么
        // 重放同序相邻到达（终态随同批/同次重放送达，E12 可收敛）——不存在 513
        // 形态「推送已达而终态长时间缺席」的长窗口；故本族不改造（保持发布失败=
        // 尝试 FAILED 的既有诚实契约）。
        for (type in listOf(506, 507)) {
            val wire = FakeTransport()
            val journal = InMemoryJournalStore()
            val events = mutableListOf<String>()
            val factory: (cn.worktool.open.feature.executor.query.QueryResultSink, StructuredResultSink) -> ExecutorRegistry = { _, sink ->
                ExecutorRegistry.of(ownedExecutor(type, { sink.onStructuredResult(type, buildJsonObject { put("nameList", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("w2d-$type")))) }) }))
            }
            val loop = newLoop(wire, journal, ExecutorRegistry.of(ownedExecutor(type, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), events, queryFactory = factory)
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            val cid = "11111111-aaaa-4bbb-8ccc-000000000$type"
            wire.serverMessage(queryCommandFrame(serverBuilder(now), cid, type))
            assertEquals("type=$type 成功路径推送恰好一次", 1, wire.sent.count { it.contains("\"socketType\":2") })
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals("type=$type 发布接纳即成功", 0, result.errorCode)
            // journal FIFO 相邻性：推送条目与终态条目之间无任何其他出向帧
            // （无心跳/无第三帧插入）——两帧在持久队列中绑定成对重放。
            val entryTypes = journal.entries().map { entry ->
                val obj = Json.parseToJsonElement(entry.frameText).jsonObject
                (obj["socketType"]?.jsonPrimitive?.content ?: "?") to
                    (obj["list"]?.let { codec.beans(it).singleOrNull()?.type } ?: -1)
            }
            val pushIdx = entryTypes.indexOfFirst { it.first == "2" && it.second == type }
            val terminalIdx = entryTypes.indexOfFirst { it.first == "3" && it.second == type }
            assertTrue("type=$type journal 含推送与终态条目", pushIdx >= 0 && terminalIdx >= 0)
            assertEquals("type=$type 推送与终态在 journal FIFO 中相邻（无插入帧）", pushIdx + 1, terminalIdx)
            loop.stop()
        }
    }

    @Test
    fun `retry policy denies incomplete inconsistent unknown or published evidence`() {
        val executor = resourceExecutor(AtomicInteger(), 99)
        val registry = ExecutorRegistry.of(executor)
        val intent = CommandIntent.GetDeviceResource()
        val report = cn.worktool.open.feature.executor.runtime.CommandRunner(StubDriver(),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager()).execute(intent, registry)
        assertTrue(WholeCommandRetryPolicy.permits(intent, registry, report))
        val failed = report.executedSteps.single()
        val invalid = listOf(
            report.copy(commandType = 203), report.copy(errorCode = 0),
            report.copy(status = cn.worktool.open.feature.executor.runtime.ExecutionStatus.PAUSED),
            report.copy(status = cn.worktool.open.feature.executor.runtime.ExecutionStatus.SUCCEEDED),
            report.copy(errorStepId = null), report.copy(executedSteps = emptyList()),
            report.copy(plannedStepIds = emptyList()), report.copy(skippedStepIds = emptyList()),
            report.copy(executedSteps = listOf(failed.copy(succeeded = true))),
            report.copy(executedSteps = listOf(failed.copy(index = 1))),
            report.copy(executedSteps = listOf(failed.copy(errorCode = 7))),
            report.copy(executedSteps = listOf(failed.copy(errorReason = "mismatch"))),
            report.copy(executedSteps = listOf(failed, failed)),
            report.copy(errorStepId = GetDeviceResourceExecutor.PUBLISH_STEP_ID),
        )
        invalid.forEach { assertTrue("Inconsistent report must deny retry: $it",
            !WholeCommandRetryPolicy.permits(intent, registry, it)) }
        assertTrue(!WholeCommandRetryPolicy.permits(CommandIntent.GetMyInfo(), registry, report))
        assertTrue(!WholeCommandRetryPolicy.permits(intent, ExecutorRegistry.of(), report))
    }

    private class SyntheticNode(
        override var text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String? = "android.widget.TextView",
        val children: List<SyntheticNode> = emptyList(),
    ) : cn.worktool.open.core.accessibility.tree.UiNode {
        override val contentDescription: String? = null
        override val isClickable = true
        override val isScrollable = false
        override val isEditable get() = className == "android.widget.EditText"
        override val childCount get() = children.size
        override val bounds = cn.worktool.open.core.accessibility.tree.NodeRect(0, 0, 10, 10)
        override fun childAt(index: Int) = children.getOrNull(index)
        override val parent: cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun performAction(action: Int, textArgument: String?) = false
    }

    private class SendEffectDriver(private val throwAfterSend: Boolean) : UiDriver {
        private val target = SyntheticNode("synthetic-target")
        val input = SyntheticNode(viewIdResourceName = "com.tencent.wework:id/iu5", className = "android.widget.EditText")
        private val send = SyntheticNode(viewIdResourceName = "com.tencent.wework:id/chat_send_btn")
        private val history = SyntheticNode("synthetic-unique-text")
        private val root = SyntheticNode(className = "android.widget.FrameLayout", children = listOf(target, input, send, history))
        var sends = 0
        var effects = 0
        private var time = 0L
        override fun currentRoot() = root
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode): Boolean {
            effects++
            if (node === send) {
                sends++ // Synthetic accepted effect, deliberately no visible new outgoing row.
                if (throwAfterSend) error("synthetic exception after send effect")
            }
            return true
        }
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String): Boolean {
            effects++
            input.text = text
            return true
        }
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = false
        override fun goBack() = false
        override fun sleep(ms: Long) { time += ms }
        override fun nowMillis() = time
    }

    @Test
    fun `production 203 refuses unverified driver before effects and never retries`() {
        for (throwAfterSend in listOf(false, true)) {
            val wire = FakeTransport()
            val driver = SendEffectDriver(throwAfterSend)
            val events = mutableListOf<String>()
            val executor = cn.worktool.open.feature.executor.commands.SendTextExecutor(
                timeouts = cn.worktool.open.feature.executor.runtime.StepTimeouts(awaitNodeMs = 300, pollMs = 100))
            val registry = ExecutorRegistry.of(executor)
            // Independent one-attempt oracle verifies the exact production error and reason.
            val expected = cn.worktool.open.feature.executor.runtime.CommandRunner(SendEffectDriver(throwAfterSend),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager()).execute(
                CommandIntent.SendText("synthetic-target", "synthetic-unique-text"), registry)
            assertEquals(cn.worktool.open.feature.executor.runtime.ExecutionStatus.FAILED, expected.status)
            assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, expected.errorCode)
            val loop = newLoop(wire, InMemoryJournalStore(), registry,
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), events,
                retryCount = { 5 }, driver = driver)
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(serverBuilder(now).build(socketType = MessageTypes.SOCKET_MESSAGE_LIST,
                commandId = "11111111-aaaa-4bbb-8ccc-000000000095", apiSend = 1,
                list = listOf(WeworkMessageBean(type = 203, roomType = 1, extras = mapOf(
                    "targetRoom" to JsonPrimitive("synthetic-target"), "receivedContent" to JsonPrimitive("synthetic-unique-text"),
                    "epoch" to JsonPrimitive(1))))).text)
            assertEquals("The real 203 send step must never run", 0, driver.sends)
            assertEquals("Refusal must precede even navigation and focus", 0, driver.effects)
            assertEquals(null, driver.input.text)
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(expected.errorCode, result.errorCode)
            assertEquals(expected.errorReason, result.errorReason)
            assertTrue(events.none { it.contains("1/5") })
            loop.stop()
        }
    }

    @Test
    fun `production 203 wire dry run is only a marked preview and real execution is refused`() {
        for (dry in listOf(true, false)) {
            val wire = FakeTransport()
            val driver = SendEffectDriver(false)
            val events = mutableListOf<String>()
            val successes = mutableListOf<Boolean>()
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.defaultP0(),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), events,
                retryCount = { 5 }, driver = driver, dryRun = { dry },
                onResult = { _, _, _, success -> successes.add(success) })
            loop.start()
            wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000096"))
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(listOf(dry), successes)
            assertEquals(if (dry) 0 else ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, result.errorCode)
            val metadata = Json.parseToJsonElement(result.metaJson!!).jsonObject
            assertEquals(if (dry) JsonPrimitive(true) else null, metadata["deviceDryRun"])
            if (dry) {
                assertTrue(events.any { it.contains(cn.worktool.open.feature.executor.commands.SendTextExecutor.BLOCKED_REASON) })
                assertTrue(result.successList.isNullOrEmpty())
            } else {
                assertEquals(cn.worktool.open.feature.executor.commands.SendTextExecutor.BLOCKED_REASON, result.errorReason)
            }
            assertEquals(0, driver.effects)
            assertEquals(0, driver.sends)
            assertEquals(null, driver.input.text)
            loop.stop()
        }
    }

    @Test
    fun `513 plan snapshots are isolated and replacement executors are not trusted`() {
        val reads = AtomicInteger()
        val executor = resourceExecutor(reads, 0)
        val intent = CommandIntent.GetDeviceResource()
        val first = executor.buildPlan(intent)
        val second = executor.buildPlan(intent)
        first.steps.first().action(StubDriver())
        assertEquals(1, reads.get())
        // Reading one plan must not populate another plan's publication closure.
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            second.steps.last().action(StubDriver())
        }
        val failedExecutor = resourceExecutor(AtomicInteger(), 99)
        val report = cn.worktool.open.feature.executor.runtime.CommandRunner(StubDriver(),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager()).execute(intent, ExecutorRegistry.of(failedExecutor))
        val replacement = object : CommandExecutor by failedExecutor {}
        assertTrue(!WholeCommandRetryPolicy.permits(intent, ExecutorRegistry.of(replacement), report))
    }


    @Test fun ownershipOldProducerCannotBorrowNewSameTypeCommand() {
        val wire = FakeTransport()
        lateinit var loop: DeviceSessionLoop
        var oldProducer: (() -> Unit)? = null
        var executions = 0
        fun executor(sink: StructuredResultSink) = object : CommandExecutor {
            override val commandType = 507
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildPlan(intent: CommandIntent) = ExecutionPlan(507, RiskLevel.L0,
                "synthetic", "synthetic", listOf(PlanStep("output", "synthetic") {
                    executions++
                    if (executions == 1) oldProducer = {
                        sink.onStructuredResult(507, kotlinx.serialization.json.buildJsonObject {
                            put("nameList", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("old-synthetic"))))
                        })
                    } else { runCatching { oldProducer!!.invoke() } }
                    StepOutcome.success()
                }))
        }
        loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(executor(StructuredResultSink { _, _ -> error("unbound") })),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
            queryFactory = { _, sink -> ExecutorRegistry.of(executor(sink)) })
        loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
        val commands = serverBuilder(now)
        wire.serverMessage(commandFrame(commands, "11111111-aaaa-4bbb-8ccc-000000000081", type=507))
        wire.serverMessage(commandFrame(commands, "11111111-aaaa-4bbb-8ccc-000000000082", type=507))
        assertEquals(2, executions)
        assertEquals("old producer invoked in new scope must not publish", 0,
            wire.sent.count { it.contains("\"socketType\":2") })
        loop.stop()
    }

    private fun ownedExecutor(type: Int, output: () -> Unit, fail: Boolean = false) = object : CommandExecutor {
        override val commandType = type
        override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
        override fun buildPlan(intent: CommandIntent) = ExecutionPlan(type, RiskLevel.L0,
            "synthetic", "synthetic", listOf(PlanStep("output", "synthetic") {
                output()
                if (fail) error("synthetic after output")
                StepOutcome.success()
            }))
    }

    @Test fun ownershipBuffers503506507UntilSuccessAndDropsFailures() {
        for (type in listOf(503,506,507)) for (fail in listOf(false,true)) {
            val wire = FakeTransport()
            var during = -1
            val factory: (cn.worktool.open.feature.executor.query.QueryResultSink, StructuredResultSink) -> ExecutorRegistry = { _, sink ->
                ExecutorRegistry.of(ownedExecutor(type, {
                    sink.onStructuredResult(type, buildJsonObject { put("synthetic", "frozen") })
                    during = wire.sent.count { it.contains("\"socketType\":2") }
                }, fail))
            }
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(type, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(), queryFactory=factory)
            loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
            val cid = "11111111-aaaa-4bbb-8ccc-000000000071"
            wire.serverMessage(commandFrame(serverBuilder(now), cid, type=type))
            assertEquals(0, during)
            val reports = wire.sent.map { Json.parseToJsonElement(it).jsonObject }.filter { it["socketType"]?.jsonPrimitive?.content == "2" }
            assertEquals(if(fail) 0 else 1, reports.size)
            if (!fail) assertEquals(cid, reports.single()["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content)
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(if(fail) ExecutorErrorCodes.STEP_ERROR else 0, result.errorCode)
            loop.stop()
        }
    }

    @Test fun ownershipRaw501502PreservesEmptyAndNonemptyLists() {
        for(type in listOf(501,502)) for(names in listOf(emptyList(), listOf("synthetic-name"))) {
            val wire = FakeTransport()
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(type, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                queryFactory = { sink, _ -> ExecutorRegistry.of(ownedExecutor(type, {
                    sink.onQueryResult(type, if(type==501) cn.worktool.open.feature.executor.query.QueryResult.GroupList(names)
                        else cn.worktool.open.feature.executor.query.QueryResult.FriendList(names))
                })) })
            loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000072", type=type))
            val result = codec.beans(Json.parseToJsonElement(wire.sent.last { it.contains("\"socketType\":3") }).jsonObject["list"]!!).single()
            assertEquals(0, result.errorCode)
            val raw = Json.parseToJsonElement(result.rawMsg!!) as kotlinx.serialization.json.JsonArray
            assertEquals(names.map { JsonPrimitive(it) }, raw.single().jsonObject["nameList"])
            loop.stop()
        }
    }

    @Test fun ownershipStopOrDisconnectRevokesProducerBeforePublication() {
        for(stop in listOf(true,false)) {
            val wire = FakeTransport()
            lateinit var loop: DeviceSessionLoop
            var rejected = false
            loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(507, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                queryFactory = { _, sink -> ExecutorRegistry.of(ownedExecutor(507, {
                    if(stop) loop.stop() else wire.listener!!.onClosed(1006,"synthetic")
                    rejected = runCatching { sink.onStructuredResult(507, buildJsonObject {}) }.isFailure
                })) })
            loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000073", type=507))
            assertTrue(rejected)
            assertEquals(0, wire.sent.count { it.contains("\"socketType\":2") })
            loop.stop()
        }
    }

    @Test fun ownershipObserverExceptionCannotReopenProducer() {
        val wire = FakeTransport()
        lateinit var producer: StructuredResultSink
        val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(507, {})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
            onResult = { _,_,_,_ -> error("synthetic observer") },
            queryFactory = { _, sink -> producer=sink; ExecutorRegistry.of(ownedExecutor(507, {})) })
        loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
        runCatching { wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000074", type=507)) }
        assertTrue(runCatching { producer.onStructuredResult(507, buildJsonObject {}) }.isFailure)
        assertEquals(0, wire.sent.count { it.contains("\"socketType\":2") })
        loop.stop()
    }

    @Test fun ownershipPauseDropsBufferedOutputAndClosesProducer() {
        var paused=false
        val pause=object:PauseManager {
            override fun isPaused()=paused
            override fun pauseSource()=if(paused) "synthetic" else null
        }
        val wire=FakeTransport()
        lateinit var producer:StructuredResultSink
        val factory:(cn.worktool.open.feature.executor.query.QueryResultSink,StructuredResultSink)->ExecutorRegistry={_,sink->
            producer=sink
            ExecutorRegistry.of(object:CommandExecutor {
                override val commandType=507
                override fun riskLevel(intent:CommandIntent)=RiskLevel.L0
                override fun buildPlan(intent:CommandIntent)=ExecutionPlan(507,RiskLevel.L0,"synthetic","synthetic",listOf(
                    PlanStep("output","synthetic") { sink.onStructuredResult(507,buildJsonObject {});paused=true;StepOutcome.success() },
                    PlanStep("after","synthetic") { StepOutcome.success() }))
            })
        }
        val loop=newLoop(wire,InMemoryJournalStore(),ExecutorRegistry.of(ownedExecutor(507,{})),pause,mutableListOf(),queryFactory=factory)
        loop.start();wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now),"11111111-aaaa-4bbb-8ccc-000000000075",type=507))
        assertEquals(0,wire.sent.count { it.contains("\"socketType\":2") || it.contains("\"socketType\":3") })
        assertTrue(runCatching { producer.onStructuredResult(507,buildJsonObject {}) }.isFailure)
        loop.stop()
    }

    @Test fun ownershipRawResultStopBetweenCaptureAndFinalAdmissionDoesNotQueueDataOrClaimSuccess() {
        val wire=FakeTransport();val journal=InMemoryJournalStore();var observed=0
        lateinit var loop:DeviceSessionLoop
        loop=newLoop(wire,journal,ExecutorRegistry.of(ownedExecutor(502,{})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),mutableListOf(),
            onResult={_,_,_,_->observed++},batchHook={loop.stop();emptyList()},
            queryFactory={sink,_->ExecutorRegistry.of(ownedExecutor(502,{
                sink.onQueryResult(502,cn.worktool.open.feature.executor.query.QueryResult.FriendList(listOf("synthetic")))
            }))})
        loop.start();wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now),"11111111-aaaa-4bbb-8ccc-000000000076",type=502))
        assertEquals(0,observed)
        assertTrue(journal.entries().isEmpty())
        loop.stop()
    }

    private fun rawLedgerAfterAdmission(mode: String, expected: String) {
        val wire=FakeTransport();val journal=InMemoryJournalStore()
        var captured=false;var observed=false
        lateinit var loop:DeviceSessionLoop
        loop=newLoop(wire,journal,ExecutorRegistry.of(ownedExecutor(502,{})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),mutableListOf(),
            onResult={_,_,_,_->observed=true;if(mode=="after") error("synthetic after admission")},
            batchHook={
                if(mode=="stop") loop.stop()
                if(mode=="before") error("synthetic before admission")
                emptyList()
            },queryFactory={sink,_->ExecutorRegistry.of(ownedExecutor(502,{
                sink.onQueryResult(502,cn.worktool.open.feature.executor.query.QueryResult.FriendList(emptyList()))
                captured=true
            }))})
        loop.start();wire.serverMessage(helloAckText(serverBuilder(now)))
        val execution=runCatching { wire.serverMessage(commandFrame(serverBuilder(now),"11111111-aaaa-4bbb-8ccc-000000000077",type=502)) }
        assertTrue(captured)
        assertEquals(mode!="stop",execution.isFailure)
        assertEquals(mode=="after",observed)
        assertEquals(if(mode=="after") 1 else 0,journal.entries().size)
        loop.sendJournalReplay()
        val replay=codec.beans(Json.parseToJsonElement(journal.entries().last().frameText).jsonObject["list"]!!).single()
        assertEquals(904,replay.type)
        val entry=(replay.extras["entries"] as kotlinx.serialization.json.JsonArray).single().jsonObject
        assertEquals("11111111-aaaa-4bbb-8ccc-000000000077",entry["commandId"]!!.jsonPrimitive.content)
        assertEquals("true",entry["started"]!!.jsonPrimitive.content)
        assertEquals("local",entry["source"]!!.jsonPrimitive.content)
        assertEquals("904 raw query outcome mode=$mode",expected,entry["outcome"]!!.jsonPrimitive.content)
        loop.stop()
    }
    @Test fun ownershipRaw904DoesNotClaimSuccessAfterRejectedAdmission() = rawLedgerAfterAdmission("stop", "")
    @Test fun ownershipRaw904DoesNotClaimSuccessAfterPreAdmissionObserverException() = rawLedgerAfterAdmission("before", "")
    @Test fun ownershipRaw904PreservesAcceptedSuccessDespiteLaterObserverException() = rawLedgerAfterAdmission("after", "success")
    @Test fun queryWindowLossKeepsOutputOwnershipAndNeverRetriesBusiness() {
        // Actual DeviceSessionLoop -> CommandRunner -> QueryWindowGuard -> QueryOutputScope.
        // The window source and producer step are synthetic; no Android/service/network access.
        for (type in listOf(502, 503, 506, 507, 508, 511)) {
            val wire = FakeTransport()
            var trusted = true
            var executions = 0
            val root = object : cn.worktool.open.core.accessibility.tree.UiNode {
                override val text: String? = null
                override val contentDescription: String? = null
                override val viewIdResourceName: String? = null
                override val className: String? = null
                override val isClickable = false
                override val isScrollable = false
                override val isEditable = false
                override val childCount = 0
                override val bounds = cn.worktool.open.core.accessibility.tree.NodeRect(0, 0, 1, 1)
                override val parent: cn.worktool.open.core.accessibility.tree.UiNode? = null
                override fun childAt(index: Int): cn.worktool.open.core.accessibility.tree.UiNode? = null
                override fun performAction(action: Int, textArgument: String?) = false
            }
            val timing = StubDriver()
            val guarded = object : UiDriver by timing, cn.worktool.open.feature.executor.runtime.QueryWindowDriverFactory {
                override fun openQueryWindowDriver() = cn.worktool.open.feature.executor.runtime.QueryWindowGuard(timing,
                    { if (trusted) cn.worktool.open.feature.executor.runtime.QueryWindowObservation(root, 1) else null },
                    { false })
            }
            val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(type, {})),
                cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
                retryCount = { 3 }, driver = guarded, queryFactory = { raw, structured ->
                    ExecutorRegistry.of(ownedExecutor(type, {
                        executions++
                        if (type == 502) raw.onQueryResult(type,
                            cn.worktool.open.feature.executor.query.QueryResult.FriendList(listOf("private-synthetic")))
                        else if (type == 508) structured.onStructuredResult(501, buildJsonObject {
                            put("queryResultVersion", 1); put("resultItemIndex", 0)
                            put("groupName", "synthetic-group"); put("groupOwner", "synthetic-owner")
                            put("groupAnnouncement", ""); put("nameList", kotlinx.serialization.json.JsonArray(emptyList()))
                        })
                        else structured.onStructuredResult(type, buildJsonObject { put("synthetic", "frozen") })
                        trusted = false // The post-step guard must convert this apparent success to failure.
                    }))
                })
            loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
            wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000091", type = type,
                objectName = if (type == 511) "2026-11-05" else null))
            assertEquals("no whole-command retry", 1, executions)
            val structuredCount = wire.sent.count { it.contains("\"socketType\":2") }
            assertEquals(if (type in listOf(508, 511)) 1 else 0, structuredCount)
            val terminal = wire.sent.last { it.contains("\"socketType\":3") }
            val result = codec.beans(Json.parseToJsonElement(terminal).jsonObject["list"]!!).single()
            assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
            assertEquals("QueryWindowRejected: Query active window or node is no longer trusted [query_window_v1:OBSERVATION_UNAVAILABLE]", result.errorReason)
            assertTrue(!terminal.contains("private-synthetic"))
            loop.stop()
        }
    }

    @Test fun query508RejectsRequestTypeAsBodyInsteadOfOwned501() {
        val wire = FakeTransport()
        var executions = 0
        val loop = newLoop(wire, InMemoryJournalStore(), ExecutorRegistry.of(ownedExecutor(508, {})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(), mutableListOf(),
            queryFactory = { _, structured -> ExecutorRegistry.of(ownedExecutor(508, {
                executions++
                structured.onStructuredResult(508, buildJsonObject { put("synthetic", "wrong-body-type") })
            })) })
        loop.start(); wire.serverMessage(helloAckText(serverBuilder(now)))
        wire.serverMessage(commandFrame(serverBuilder(now), "11111111-aaaa-4bbb-8ccc-000000000092", type = 508))
        assertEquals(1, executions)
        assertEquals(0, wire.sent.count { it.contains("\"socketType\":2") })
        val terminal = wire.sent.last { it.contains("\"socketType\":3") }
        val result = codec.beans(Json.parseToJsonElement(terminal).jsonObject["list"]!!).single()
        assertEquals(ExecutorErrorCodes.STEP_ERROR, result.errorCode)
        assertTrue(result.errorReason.orEmpty().contains("Query output has no active matching execution owner"))
        assertFalse(terminal.contains("wrong-body-type"))
        loop.stop()
    }

    @Test fun queryWindowDiagnosticReachesSameCommandFailureWithoutBusinessOrRetry() {
        val wire=FakeTransport();var executions=0;var observations=0
        val timing=StubDriver()
        val guarded=object:UiDriver by timing,cn.worktool.open.feature.executor.runtime.QueryWindowDriverFactory {
            override fun openQueryWindowDriver()=cn.worktool.open.feature.executor.runtime.QueryWindowGuard(timing,{
                observations++
                throw cn.worktool.open.feature.executor.runtime.QueryWindowRejected(
                    cn.worktool.open.feature.executor.runtime.QueryWindowRejection.WINDOW_ROOT_ID_MISMATCH)
            },{error("PRIVATE_BACK_MUST_NOT_RUN")})
        }
        val loop=newLoop(wire,InMemoryJournalStore(),ExecutorRegistry.of(ownedExecutor(503,{})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),mutableListOf(),
            retryCount={3},driver=guarded,queryFactory={_,_->ExecutorRegistry.of(ownedExecutor(503,{executions++}))})
        loop.start();wire.serverMessage(helloAckText(serverBuilder(now)))
        val commandId="11111111-aaaa-4bbb-8ccc-000000000092"
        wire.serverMessage(commandFrame(serverBuilder(now),commandId,type=503))
        assertEquals(0,executions);assertEquals(1,observations)
        assertEquals(0,wire.sent.count{it.contains("\"socketType\":2")})
        val terminal=wire.sent.single{it.contains("\"socketType\":3")}
        assertEquals(commandId,Json.parseToJsonElement(terminal).jsonObject["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content)
        val result=codec.beans(Json.parseToJsonElement(terminal).jsonObject["list"]!!).single()
        assertEquals(ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED,result.errorCode)
        assertEquals("Query active window or node is no longer trusted [query_window_v1:WINDOW_ROOT_ID_MISMATCH]",result.errorReason)
        assertTrue(!terminal.contains("PRIVATE_"));loop.stop()
    }

}
