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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 车道 A 真实串行执行队列回归（2026-11-09 503 闭环修复）：
 * 真机装配默认的 [SerialCommandExecutionQueue]（异步单线程有界）——不注入
 * DirectQueue，用受控调度器/闭锁做确定性反例：
 * - 耗时 UI 执行期间心跳不被同锁阻塞（原缺陷：~49s 页面读取饿死 45s 会话超时）；
 * - 两个业务命令严格串行；
 * - 队列满明确拒绝（显式失败回执）；
 * - stop 丢弃积压不自动重跑；排队旧连接代次不执行（明确拒绝回执）；
 * - 排队期间超 TTL 跳过执行（SKIPPED 回执）。
 */
class DeviceSessionLoopSerialExecutionTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    /** 手动推进调度器（重连退避/心跳计时由此驱动，确定性）。 */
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

    private class StubDriver : UiDriver {
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) {}
        override fun nowMillis(): Long = 0L
    }

    /** 可闭锁执行器：started 闭锁宣告进入步骤，release 闭锁放行（模拟长 UI 读取）。 */
    private class BlockingExecutor(
        val started: CountDownLatch,
        val release: CountDownLatch,
        val executions: AtomicInteger,
        val after: (() -> Unit)? = null,
    ) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.SEND_MESSAGE
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L1
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = "blocked",
            paramsSummary = "blocking",
            steps = listOf(PlanStep("block", "block") { _ ->
                executions.incrementAndGet()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                StepOutcome.success()
            }) + listOfNotNull(after?.let { action -> PlanStep("after", "after") { action(); StepOutcome.success() } }),
        )
    }

    // 出向服务端 seq 自 1 起：首连 hello_ack=1，后续指令/ACK/重连 hello_ack 依次 +1
    private val serverSequencer = SendSequencer() // seq=1 留给首连 hello_ack

    private fun serverFrame(build: FrameBuilder.() -> String): String =
        build(FrameBuilder(codec, { token }, { 1 }, null, { now }, serverSequencer))

    private var helloAckCount = 0

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() }) // 每次 hello_ack 唯一 nonce（5min 去重窗）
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
            commandId = commandId,
            apiSend = 1,
            list = listOf(
                WeworkMessageBean(
                    type = MessageTypes.SEND_MESSAGE,
                    roomType = 1,
                    extras = mapOf(
                        "targetRoom" to JsonPrimitive("串行队列回归"),
                        "receivedContent" to JsonPrimitive("synthetic"),
                        "epoch" to JsonPrimitive(epoch),
                    ),
                ),
            ),
        ).text
    }

    private fun newLoop(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        executor: CommandExecutor,
        scheduler: ManualScheduler,
        events: MutableList<String> = mutableListOf(),
        queueFactory: (() -> CommandExecutionQueue)? = null,
        ttlMillis: (() -> Long?)? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-serial",
            deviceTokenHex = tokenHex,
            tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/serial",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = scheduler,
            clock = { now },
            registry = ExecutorRegistry.of(executor),
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            onEvent = { events.add(it) },
            executionQueueFactory = queueFactory,
            expiredTtlMillis = ttlMillis,
        )
    }

    private fun frames(transport: FakeTransport): List<kotlinx.serialization.json.JsonObject> =
        synchronized(transport.sent) { transport.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

    /** 轮询等待出向帧（worker 异步完成回执）。 */
    private fun awaitFrame(transport: FakeTransport, timeoutMs: Long = 10_000, predicate: (kotlinx.serialization.json.JsonObject) -> Boolean): kotlinx.serialization.json.JsonObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            frames(transport).lastOrNull(predicate)?.let { return it }
            Thread.sleep(20)
        }
        return null
    }

    private fun socketType3Frames(transport: FakeTransport) = frames(transport).filter {
        it["socketType"]?.jsonPrimitive?.content == "3"
    }

    // ---- ① 长执行期间心跳不被阻塞 + 两命令严格串行 ----

    @Test
    fun `耗时执行期间心跳不阻塞-两命令严格串行`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val started1 = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        val executions = AtomicInteger()
        var useSecond = false
        val executor = object : CommandExecutor {
            override val commandType: Int get() = MessageTypes.SEND_MESSAGE
            override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L1
            override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
                commandType = commandType, riskLevel = riskLevel(intent), target = "t", paramsSummary = "s",
                steps = listOf(PlanStep("block", "block") { _ ->
                    executions.incrementAndGet()
                    if (useSecond) { started2.countDown(); release2.await(10, TimeUnit.SECONDS) }
                    else { useSecond = true; started1.countDown(); release1.await(10, TimeUnit.SECONDS) }
                    StepOutcome.success()
                }),
            )
        }
        // 生产默认装配：不注入 executionQueueFactory → SerialCommandExecutionQueue 真实异步队列
        val loop = newLoop(transport, journal, executor, scheduler)
        loop.start()
        transport.serverMessage(helloAckText())

        // 命令1 进入执行（worker 占用）
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000a1", epoch = 1))
        assertTrue("worker 应进入命令1执行", started1.await(5, TimeUnit.SECONDS))

        // 命令2 到达并排队（必须未执行——严格串行）
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000a2", epoch = 2))
        Thread.sleep(200)
        assertEquals("串行：命令1未完成前命令2不得执行", 1, executions.get())

        // 长执行期间推进心跳计时（原缺陷：执行在连接回调线程持锁 → 心跳被阻塞超时）
        scheduler.advance(15_000)
        val heartbeat = frames(transport).firstOrNull { it["socketType"]?.jsonPrimitive?.content == "0" }
        assertNotNull("执行期间心跳帧应可发出（不被 UI 阻塞）", heartbeat)

        // 放行命令1 → 命令2 才开始 → 放行2 → 两条回执先后落地
        release1.countDown()
        assertTrue("命令2 应在命令1后串行执行", started2.await(5, TimeUnit.SECONDS))
        release2.countDown()
        val confirm1 = awaitFrame(transport) { f -> f["socketType"]?.jsonPrimitive?.content == "3" && f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == "11111111-aaaa-4bbb-8ccc-0000000000a1" }
        val confirm2 = awaitFrame(transport) { f -> f["socketType"]?.jsonPrimitive?.content == "3" && f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == "11111111-aaaa-4bbb-8ccc-0000000000a2" }
        assertNotNull("命令1 回执", confirm1)
        assertNotNull("命令2 回执", confirm2)
        assertEquals(2, executions.get())
        loop.stop()
    }

    // ---- ② 队列满 → 明确拒绝（显式失败回执，不静默） ----

    @Test
    fun `队列满明确拒绝-显式失败回执`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executions = AtomicInteger()
        val executor = BlockingExecutor(started, release, executions)
        // 容量 1：worker 占用 + 1 积压后即满
        val loop = newLoop(transport, journal, executor, scheduler,
            queueFactory = { SerialCommandExecutionQueue(capacity = 1) })
        loop.start()
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000b1", epoch = 1))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000b2", epoch = 2))
        Thread.sleep(150) // 命令2 占据唯一积压位
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000b3", epoch = 3))

        val refusal = awaitFrame(transport) { f ->
            f["socketType"]?.jsonPrimitive?.content == "3" &&
                f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == "11111111-aaaa-4bbb-8ccc-0000000000b3"
        }
        assertNotNull("队满拒绝须有显式回执", refusal)
        val bean = codec.beans(refusal!!["list"]!!).single()
        assertEquals("101009 执行队列满", 101009, bean.errorCode)
        assertEquals("队满不得执行", 1, executions.get()) // 仅命令1 在执行
        release.countDown()
        loop.stop()
    }

    // ---- ③ 排队旧连接代次 → 不执行，明确拒绝回执 ----

    @Test
    fun `排队旧连接代次不执行-明确拒绝`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executions = AtomicInteger()
        val executor = BlockingExecutor(started, release, executions)
        val loop = newLoop(transport, journal, executor, scheduler)
        loop.start()
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000c1", epoch = 1))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // 命令2 在旧连接上排队
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000c2", epoch = 2))

        // 断线 → 重连（hello_ack 重建会话，连接代次推进）
        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText()) // 新会话建立（新代次）

        release.countDown() // 命令1 完成 → worker 取命令2（旧代次）
        val refusal = awaitFrame(transport) { f ->
            f["socketType"]?.jsonPrimitive?.content == "3" &&
                f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == "11111111-aaaa-4bbb-8ccc-0000000000c2"
        }
        assertNotNull("旧代次排队任务须有明确拒绝回执", refusal)
        val bean = codec.beans(refusal!!["list"]!!).single()
        assertEquals("101008 连接代次/就绪复核不过", 101008, bean.errorCode)
        assertEquals("旧代次不得执行 UI", 1, executions.get())
        loop.stop()
    }

    // ---- ④ stop 丢弃积压，不自动重跑 ----

    @Test
    fun `stop丢弃积压不自动重跑`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executions = AtomicInteger()
        val executor = BlockingExecutor(started, release, executions)
        val loop = newLoop(transport, journal, executor, scheduler)
        loop.start()
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000d1", epoch = 1))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000d2", epoch = 2))

        loop.stop() // 积压命令2 直接丢弃（不执行、不自动重跑）
        release.countDown() // 命令1 跑完自然结束
        Thread.sleep(300)
        assertEquals("stop 后积压任务不得执行", 1, executions.get())

        // 再次 start：新 worker 只服务新指令；旧任务不复活（journal 去重兜底重投）
        loop.start()
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000d2", epoch = 3)) // 服务端重投
        Thread.sleep(300)
        assertEquals("重投旧 commandId 去重，不执行", 1, executions.get())
        loop.stop()
    }

    // ---- ⑤ 排队期间超 TTL → 跳过执行（SKIPPED 回执） ----

    @Test
    fun `排队期间超TTL跳过执行`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executions = AtomicInteger()
        val executor = BlockingExecutor(started, release, executions)
        val loop = newLoop(transport, journal, executor, scheduler, ttlMillis = { 2_000L })
        loop.start()
        transport.serverMessage(helloAckText())
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000e1", epoch = 1))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        transport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000e2", epoch = 2))
        now += 5_000 // 排队期间时钟越过 TTL（指令接收时间 = 帧 ts）

        release.countDown()
        val skipped = awaitFrame(transport) { f ->
            f["socketType"]?.jsonPrimitive?.content == "3" &&
                f["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == "11111111-aaaa-4bbb-8ccc-0000000000e2"
        }
        assertNotNull("worker 期过期须回执 SKIPPED", skipped)
        val bean = codec.beans(skipped!!["list"]!!).single()
        assertEquals("101007 过期跳过", 101007, bean.errorCode)
        assertEquals("过期不得执行", 1, executions.get())
        loop.stop()
    }

    // ---- ⑥ 独审 MAJOR-1 对抗：queue stop/start 快速循环——至多一个任务并发、无双重执行、worker 不泄漏 ----

    @Test
    fun `queue-stop-start循环-至多一个任务并发执行-无双重执行`() {
        val queue = SerialCommandExecutionQueue(capacity = 4)
        val inside = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val executed = java.util.Collections.synchronizedList(mutableListOf<Int>())
        var submitted = 0
        fun submitOne(): Boolean {
            val id = submitted
            submitted += 1
            return queue.submit(Runnable {
                val n = inside.incrementAndGet()
                maxConcurrent.updateAndGet { m -> kotlin.math.max(m, n) }
                try {
                    Thread.sleep(4)
                } finally {
                    inside.decrementAndGet()
                }
                executed.add(id)
            })
        }
        queue.start()
        repeat(10) {
            repeat(4) { submitOne() }
            queue.shutdown()
            // 代间静默：旧 worker 毒丸退出且在途任务归零后才起新代——旧缺陷（共享队列
            // 双 worker 并发消费）在此纪律下仍会稳定暴露并发>1；新每代隔离队列则恒 ≤1。
            val quiet = System.currentTimeMillis() + 2_000
            while (inside.get() > 0 && System.currentTimeMillis() < quiet) Thread.sleep(10)
            queue.start()
        }
        repeat(4) { submitOne() }
        Thread.sleep(400)
        queue.shutdown()
        assertTrue("至多一个任务同时执行（实测峰值=${maxConcurrent.get()}）", maxConcurrent.get() <= 1)
        assertEquals("无双重执行（每任务至多一次）", executed.size, executed.toSet().size)

        // worker 不泄漏：终局 shutdown 后全部 wt-command-executor 线组退出
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            val live = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("wt-command-executor") }
            if (live == 0) break
            Thread.sleep(50)
        }
        val leaked = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("wt-command-executor") }
        assertEquals("退役 worker 全部退出（无泄漏）", 0, leaked)
    }
    @Test
    fun `replacement loop cannot overlap an already running old loop`() {
        val oldTransport = FakeTransport()
        val oldStarted = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val oldAfter = AtomicInteger()
        val oldLoop = newLoop(oldTransport, InMemoryJournalStore(), BlockingExecutor(oldStarted, oldRelease, AtomicInteger(), { oldAfter.incrementAndGet() }), ManualScheduler())
        oldLoop.start()
        oldTransport.serverMessage(helloAckText())
        oldTransport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000f1", 1))
        assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
        oldLoop.stop()
        serverSequencer.reset()
        val freshTransport = FakeTransport()
        val freshStarted = CountDownLatch(1)
        val freshRelease = CountDownLatch(1)
        val freshLoop = newLoop(freshTransport, InMemoryJournalStore(), BlockingExecutor(freshStarted, freshRelease, AtomicInteger()), ManualScheduler())
        try {
            freshLoop.start()
            freshTransport.serverMessage(helloAckText())
            freshTransport.serverMessage(commandFrame("11111111-aaaa-4bbb-8ccc-0000000000f2", 1))
            assertFalse("fresh loop must wait until old execution retires", freshStarted.await(300, TimeUnit.MILLISECONDS))
            oldRelease.countDown()
            assertTrue(freshStarted.await(5, TimeUnit.SECONDS))
            assertEquals("old scope must not reach its next action", 0, oldAfter.get())
        } finally {
            oldRelease.countDown()
            freshRelease.countDown()
            freshLoop.stop()
        }
    }

    @Test
    fun `fault observer cannot terminate worker`() {
        val queue = SerialCommandExecutionQueue(onFault = { error("observer failure") })
        val ran = CountDownLatch(1)
        queue.start()
        try {
            assertTrue(queue.submit(Runnable { error("task failure") }))
            assertTrue(queue.submit(Runnable { ran.countDown() }))
            assertTrue(ran.await(5, TimeUnit.SECONDS))
        } finally { queue.shutdown() }
    }

}
