/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.*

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
import cn.worktool.open.feature.executor.runtime.PauseManager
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
import cn.worktool.open.core.protocol.reliable.*
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.WireMessage
import kotlinx.serialization.json.*
import org.junit.Assert.*

/**
 * T3.4 执行回路 JVM 级联测试（DoD：执行回路 JVM 级联测试绿）：
 *
 * 会话 onFrame（FrameVerifier 验签）→ hello_ack 建会话 → 指令下发帧（含 epoch）→
 * InboundCommandGate（journal 先落盘+去重+拒旧）→ IntentNormalizer → ExecutorRegistry →
 * CommandRunner（UiDriver）→ RAW_CONFIRM（socketType=3）经 AtLeastOnce 队列回报；
 * 含控制帧（903/904）与幂等回执路径。传输 = 本测试内 Fake（协议层语义真实走全链）。
 */
class ReliableCommandSessionTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L

    private val codec = EnvelopeCodec()

    /** 计数执行器（203）：无界面成功路径——验证回路接线，UI 语义归 feature:executor 车道测试。 */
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

    private open class StubDriver : UiDriver {
        var now = 0L
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) { now += ms }
        override fun nowMillis(): Long = now
    }

    private class ImmediateScheduler : Scheduler {
        val tasks=mutableListOf<Pair<Long,()->Unit>>()
        override fun schedule(delayMillis: Long,task: ()->Unit): Cancellable {
            val item=delayMillis to task;tasks+=item
            return object: Cancellable { override fun cancel() { tasks.remove(item) } }
        }
        fun tick(delay: Long) { val selected=tasks.filter { it.first==delay };tasks.removeAll(selected.toSet());selected.forEach { it.second() } }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = mutableListOf<String>()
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


    // Synthetic store collaborator only; these tests exercise the real DeviceSessionLoop, not SQLite durability.
    private class Store(override val scope: ReliableScope): ReliableJournal {
        val incoming=linkedMapOf<String,DurableCommand>();val outgoing=linkedMapOf<String,OutRecord>()
        var onComplete: (() -> Unit)?=null
        var appendCalls=0
        var capacity=32;var crashBeforeEffect=false;var failCompletion=false;var heldRaw: JsonArray?=null;var heldReason: String?=null
        override fun append(event: LogicalEvent): Boolean { appendCalls++;if(outgoing.size>=capacity)return false;outgoing[event.id]=OutRecord(event,OutState.PENDING,0,0);return true }
        override fun get(id: String)=outgoing[id]
        override fun resultForCommand(commandId: String)=outgoing.values.map { it.event }.firstOrNull { it.commandId==commandId && it.body["purpose"]==JsonPrimitive("result") }
        override fun due(now: Long,limit: Int)=outgoing.values.filter { it.state==OutState.PENDING }.take(limit)
        override fun attempted(id: String,now: Long): Boolean { val old=outgoing[id]?:return false;outgoing[id]=old.copy(state=OutState.WAIT_ACK,attempts=1);return true }
        override fun confirm(id: String,ack: JsonObject)=false
        override fun command(id: String)=incoming[id]
        override fun admit(command: DurableCommand): DurableCommand {
            incoming[command.id]?.let { check(it.canonical==command.canonical);return it }
            check(incoming.size<capacity);incoming[command.id]=command;return command
        }
        override fun claim(id: String): Boolean {
            val old=incoming[id]?:return false;if(old.state !in setOf(CommandState.ADMITTED,CommandState.DEFERRED))return false
            incoming[id]=old.copy(state=CommandState.STARTED)
            if(crashBeforeEffect) throw Error("synthetic claim checkpoint")
            return true
        }
        override fun unknown(id: String) { incoming[id]=incoming.getValue(id).copy(state=CommandState.UNKNOWN) }
        override fun complete(id: String,result: LogicalEvent): Boolean {
            if(failCompletion)throw Error("synthetic completion checkpoint")
            check(incoming.getValue(id).state==CommandState.STARTED);check(append(result));incoming[id]=incoming.getValue(id).copy(state=CommandState.COMPLETED,resultId=result.id);onComplete?.invoke();return true
        }
        override fun holdResultRaw(id: String,payload: JsonArray,reason: String) { heldRaw=payload;heldReason=reason;unknown(id) }
        override fun commands(limit: Int)=incoming.values.take(limit)
        override fun recoverStarted() { incoming.keys.toList().forEach { if(incoming[it]!!.state==CommandState.STARTED) unknown(it) } }
        override fun close() {}
    }
    private val scope=ReliableScope("synthetic","synthetic-device","synthetic-pair",1)
    private val crypto=SessionCrypto.fromSharedSecret(ByteArray(32){3},"synthetic")
    private fun hello(version: Int = 1, key: ByteArray = token): String {
        val id=java.util.UUID.randomUUID().toString();val nonce=java.util.UUID.randomUUID().toString().replace("-","")
        return buildJsonObject { put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1);put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
            put("meta",codec.metaElement(FrameMeta(2,now,nonce,FrameAuth.hmacHex(key,"",id,1,now,nonce,FrameAuth.payloadDigestOfList(null)),1,id,"",version))) }.toString()
    }
    private fun bean()=WeworkMessageBean(203,roomType=1,extras=mapOf("targetRoom" to JsonPrimitive("synthetic room"),"receivedContent" to JsonPrimitive("synthetic message"),"epoch" to JsonPrimitive(1),"ts" to JsonPrimitive(now),"originalCreatedAt" to JsonPrimitive(now)))
    private data class Running(val loop: DeviceSessionLoop,val wire: FakeTransport,val builder: FrameBuilder,val scheduler: ImmediateScheduler)
    private fun running(store: Store,effects: AtomicInteger,pause: PauseManager=NeverPausedPauseManager(), registry: ExecutorRegistry=ExecutorRegistry.of(CountingSendTextExecutor(effects)), trusted: TrustedTextConfiguration? = null, screen: ScreenEvidenceSendConfiguration? = null, ordinary: Boolean = false, configVersion: () -> Long? = { 0L }, ttl: () -> Long? = { null }, trustedV2: TrustedSendV2Configuration? = null, onEvent: ((String) -> Unit)? = null): Running {
        val wire=FakeTransport();val mode=if(ordinary)null else ReliableMode(store);val scheduler=ImmediateScheduler()
        val scope = store.scope
        val keyHex = if (scope.tokenVersion == 1) tokenHex else "99".repeat(32)
        val key = Hex.decode(keyHex)
        val loop=DeviceSessionLoop(DeviceCredentials(scope.deviceId,keyHex,scope.tokenVersion,wsPath="/synthetic"),"https://example.invalid",crypto,
            InMemoryJournalStore(),scheduler,{now},registry,{StubDriver()},pause,
            transportFactory=FakeTransport.Factory(wire),reliableMode=mode,retryCountProvider={5},trustedText=trusted,trustedSendV2=trustedV2,screenEvidenceSend=screen,onEvent=onEvent,configurationVersion=configVersion,expiredTtlMillis=ttl,executionQueueFactory={DirectCommandExecutionQueue()})
        loop.start();wire.serverMessage(hello(scope.tokenVersion, key))
        val builder=FrameBuilder(codec,{key},{scope.tokenVersion},crypto,{now},SendSequencer().apply { next() })
        val helloId=(codec.decode(wire.sent.first()) as WireMessage.Control).control.meta.eventId
        val ready=JsonObject(scope.fields()+mapOf("kind" to JsonPrimitive("reliable_ready"),"helloEventId" to JsonPrimitive(helloId)))
        if(!ordinary)wire.serverMessage(builder.build(3,encrypt=true,reliablePayload=JsonArray(listOf(ready))).text)
        return Running(loop,wire,builder,scheduler)
    }
    private fun deliver(r: Running,id: String="33333333-3333-4333-8333-333333333333",beans: List<WeworkMessageBean> = listOf(bean())) {
        r.wire.serverMessage(r.builder.build(2,commandId=id,apiSend=1,list=beans,encrypt=true).text)
    }

    private fun assertReplayRefused(stopped: Boolean) {
        val store = Store(scope)
        val events = mutableListOf<String>()
        val r = running(store, AtomicInteger(), onEvent = { events += it })
        deliver(r)
        assertTrue("Actual command admission must populate the replay ledger", store.incoming.isNotEmpty())
        if (stopped) r.loop.stop() else store.capacity = store.outgoing.size
        val outgoingBefore = store.outgoing.toMap()
        val sentBefore = r.wire.sent.size
        val appendBefore = store.appendCalls
        events.clear()

        r.loop.sendJournalReplay()

        assertEquals(listOf("904 补报未受理"), events.filter { it.startsWith("904 ") })
        assertTrue(events.none { it.contains("补报已入队") })
        assertEquals("replay_backpressure", r.loop.reliableHoldReason())
        assertEquals(outgoingBefore, store.outgoing)
        assertEquals(sentBefore, r.wire.sent.size)
        assertEquals(appendBefore + if (stopped) 0 else 1, store.appendCalls)
        r.loop.stop()
    }

    @Test fun replayCapacityRefusalDoesNotAnnounceAdmission() = assertReplayRefused(stopped = false)

    @Test fun replayStoppedRefusalDoesNotAnnounceAdmission() = assertReplayRefused(stopped = true)

    @Test fun replayAppendSuccessAnnouncesOnlyLocalAdmission() {
        val store = Store(scope)
        val events = mutableListOf<String>()
        val r = running(store, AtomicInteger(), onEvent = { events += it })
        deliver(r)
        assertTrue(store.incoming.isNotEmpty())
        val outgoingBefore = store.outgoing.size
        val appendBefore = store.appendCalls
        events.clear()

        r.loop.sendJournalReplay()

        assertEquals(outgoingBefore + 1, store.outgoing.size)
        assertEquals(appendBefore + 1, store.appendCalls)
        assertEquals(listOf("904 补报已入队：1 条"), events.filter { it.startsWith("904 ") })
        assertNull(r.loop.reliableHoldReason())
        assertTrue(store.outgoing.values.last().state in setOf(OutState.PENDING, OutState.WAIT_ACK))
        r.loop.stop()
    }

    @Test fun readonlyReliableSnapshotMirrorsLaneAndHoldState() {
        // WP-3（2026-11-17）：DeviceSessionLoop 只读透出面与真实 lane 状态一致。
        // running() 协商完成 → heldReason=null（就绪事实）；未就绪时为 awaiting_authenticated_ready。
        val store = Store(scope)
        val effects = AtomicInteger()
        val r = running(store, effects)
        assertTrue(r.loop.hasReliableLane)
        assertTrue(r.loop.reliableHoldReason() == null || r.loop.reliableHoldReason() == "awaiting_authenticated_ready")
        r.loop.stop()
        val ordinary = running(Store(scope), effects, ordinary = true)
        assertFalse(ordinary.loop.hasReliableLane)
        assertNull(ordinary.loop.reliableHoldReason())
        ordinary.loop.stop()
    }

    @Test fun replacementScopeConsumesOnlyNewTrafficAfterItsOwnReady() {
        val prior = Store(scope)
        val effects = AtomicInteger()
        val paused = object : PauseManager {
            override fun isPaused() = true
            override fun pauseSource() = "synthetic"
        }
        val old = running(prior, effects, pause = paused, ttl = { 7200000L })
        val oldId = "33333333-3333-4333-8333-333333333333"
        deliver(old, oldId)
        assertTrue(prior.claim(oldId))
        old.loop.stop()

        val next = Store(scope.copy(tokenVersion = 2))
        val renewed = running(next, effects, ttl = { 7200000L })
        renewed.scheduler.tick(1000)
        assertTrue(next.incoming.isEmpty())
        assertTrue(next.outgoing.isEmpty())
        assertEquals(0, effects.get())
        assertEquals(CommandState.STARTED, prior.incoming.getValue(oldId).state)

        val newId = "44444444-4444-4444-8444-444444444444"
        deliver(renewed, newId)
        assertEquals(setOf(newId), next.incoming.keys)
        assertEquals(1, effects.get())
        assertTrue(oldId !in next.incoming && newId !in prior.incoming)
        renewed.loop.stop()
    }

    @Test fun newReliableAdmissionNeverPersistsUnknownOrCrossRevisionTtl() {
        for (changed in listOf(false, true)) {
            val store = Store(scope)
            val effects = AtomicInteger()
            var revision: Long? = if (changed) 0L else null
            var ttlReads = 0
            val run = running(store, effects, configVersion = { revision }, ttl = {
                ttlReads++; revision = 1L; null
            })
            deliver(run)
            assertTrue("no fabricated immutable TTL0", store.incoming.isEmpty())
            assertEquals(0, effects.get())
            assertEquals(if (changed) 1 else 0, ttlReads)
            revision = 2L
            run.scheduler.tick(1000)
            assertTrue(store.incoming.isEmpty())
            assertEquals(0, effects.get())
            run.loop.stop()
        }
    }

    @Test fun existingReliableRecordKeepsItsOriginallyObservedTtl() {
        val store = Store(scope)
        val effects = AtomicInteger()
        val first = running(store, effects, pause = object : PauseManager {
            override fun isPaused() = true
            override fun pauseSource() = "synthetic"
        }, ttl = { 7200000L })
        deliver(first)
        val original = store.incoming.values.single().body.getValue("originalTtlMillis")
        assertEquals(JsonPrimitive(7200000L), original)
        first.loop.stop()
        val restored = running(store, effects, ttl = { error("existing immutable TTL must not be replaced") })
        deliver(restored)
        assertEquals(original, store.incoming.values.single().body.getValue("originalTtlMillis"))
        restored.loop.stop()
    }

    private inner class TextUi : TrustedTextUi {
        val sendScope = SendScope(scope.deviceId, "account", "version", "window", "target")
        var view = SendSnapshot(sendScope, "synthetic room", true, 1, "", 10, emptyList())
        var inputs = 0
        var sends = 0
        var beforeInput: () -> Unit = {}
        var afterInput: () -> Unit = {}
        var afterSend: () -> Unit = {}
        var confirm = true
        var snapshots = 0
        var afterSnapshot: () -> Unit = {}
        override fun snapshot() = view.also { snapshots++; afterSnapshot() }
        override fun inputIfUnchanged(before: SendSnapshot, text: String): Boolean {
            beforeInput(); inputs++
            check(before == view)
            view = view.copy(revision = 2, draft = text)
            afterInput()
            return true
        }
        override fun sendIfUnchanged(before: SendSnapshot): String? {
            check(before == view); sends++
            view = view.copy(revision = 3, historyWatermark = 11, draft = "", rows = if (confirm) listOf(
                SendRow("correlated-row", 11, true, "synthetic message", LocalSendState.SENT)) else emptyList())
            afterSend()
            return "correlated-row"
        }
        override fun pause() = Unit
        fun config() = TrustedTextConfiguration(sendScope, this)
    }
    private fun commandAt(createdAt: Long): WeworkMessageBean = bean().let {
        it.copy(extras = it.extras + ("originalCreatedAt" to JsonPrimitive(createdAt)))
    }

    @Test fun reliable203RejectsExpiredOrNotYetCurrentBeforeReadingOrChangingUi() {
        for ((ttl, age) in listOf(100L to 100L, 100L to 101L, 100L to -1L, 0L to -1L)) {
            val store = Store(scope)
            val ui = TextUi()
            val command = commandAt(now - age)
            val run = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(),
                trusted = ui.config(), ttl = { ttl })
            try {
                deliver(run, beans = listOf(command))
                assertEquals("ttl=$ttl age=$age", 0, ui.snapshots)
                assertEquals(0, ui.inputs)
                assertEquals(0, ui.sends)
                val saved = store.incoming.values.single()
                val result = codec.beans(store.resultForCommand(saved.id)!!.body.getValue("payload")).single()
                assertEquals(101007, result.errorCode) // Existing wire outcome for an expired command.
                assertFalse(result.metaJson.orEmpty().contains("LOCAL_SENT"))
            } finally {
                run.loop.stop()
            }
        }
    }

    @Test fun reliable203StillExecutesJustInsideTheOriginalLifetime() {
        val ttl = 100L
        val store = Store(scope)
        val ui = TextUi()
        val run = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(),
            trusted = ui.config(), ttl = { ttl })
        try {
            deliver(run, beans = listOf(commandAt(now - ttl + 1)))
            assertEquals(1, ui.inputs)
            assertEquals(1, ui.sends)
            val saved = store.incoming.values.single()
            val result = codec.beans(store.resultForCommand(saved.id)!!.body.getValue("payload")).single()
            assertTrue(result.metaJson.orEmpty().contains("LOCAL_SENT"))
        } finally {
            run.loop.stop()
        }
    }

    @Test fun reliable203ExpiryAfterFirstSnapshotCannotReachInputOrSend() {
        val ttl = 100L
        val store = Store(scope)
        val ui = TextUi()
        val command = commandAt(now)
        ui.afterSnapshot = { if (ui.snapshots == 1) now += ttl }
        val run = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(),
            trusted = ui.config(), ttl = { ttl })
        try {
            deliver(run, beans = listOf(command))
            assertEquals(1, ui.snapshots)
            assertEquals(0, ui.inputs)
            assertEquals(0, ui.sends)
            val saved = store.incoming.values.single()
            assertEquals(CommandState.UNKNOWN, saved.state)
            assertNull(store.resultForCommand(saved.id))
        } finally {
            run.loop.stop()
        }
    }

    @Test fun reliable203ExpiryOrClockRollbackAfterInputRetainsUnknownWithoutReplay() {
        for ((ttl, advance) in listOf(100L to 100L, 0L to -1L)) {
            val store = Store(scope)
            val ui = TextUi()
            val command = commandAt(now)
            ui.afterInput = { now += advance }
            val run = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(),
                trusted = ui.config(), ttl = { ttl })
            try {
                deliver(run, beans = listOf(command))
                assertEquals(2, ui.snapshots)
                assertEquals(1, ui.inputs)
                assertEquals(0, ui.sends)
                val saved = store.incoming.values.single()
                assertEquals(CommandState.UNKNOWN, saved.state)
                assertNull(store.resultForCommand(saved.id))
                deliver(run, beans = listOf(command))
                assertEquals(2, ui.snapshots)
                assertEquals(1, ui.inputs)
                assertEquals(0, ui.sends)
                assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
            } finally {
                run.loop.stop()
            }
        }
    }

    @Test fun real203ThroughDurableClaimProducesQualifiedLocalResultAndNeverReplays() {
        val store = Store(scope); val ui = TextUi()
        ui.beforeInput = { assertEquals(CommandState.STARTED, store.incoming.values.single().state) }
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(r)
        assertEquals(1, ui.inputs); assertEquals(1, ui.sends)
        val command = store.incoming.values.single()
        assertEquals(CommandState.COMPLETED, command.state)
        val payload = store.resultForCommand(command.id)!!.body.getValue("payload")
        println("QUALIFIED_203_PAYLOAD=" + payload.toString())
        val result = codec.beans(payload).single()
        assertEquals(0, result.errorCode)
        assertTrue(result.metaJson!!.contains("LOCAL_SENT"))
        assertTrue(result.metaJson!!.contains("recipientDelivery"))
        assertTrue(result.metaJson!!.contains("UNKNOWN"))
        deliver(r); assertEquals(1, ui.sends)
        r.loop.stop()
        val rebuilt = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(rebuilt); assertEquals(1, ui.sends); rebuilt.loop.stop()
    }
    @Test fun real203WithoutNewEvidenceRetainsUnknownAcrossRestart() {
        val store = Store(scope); val ui = TextUi(); ui.confirm = false
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(r); assertEquals(1, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
        assertTrue(store.outgoing.values.none { it.event.body["purpose"] == JsonPrimitive("result") })
        r.loop.stop()
        val rebuilt = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(rebuilt); assertEquals(1, ui.sends); rebuilt.loop.stop()
    }
    @Test fun stopAfterInputRevokesSendAuthority() {
        val store = Store(scope); val ui = TextUi()
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        ui.afterInput = { r.loop.stop() }
        deliver(r)
        assertEquals(1, ui.inputs); assertEquals(0, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
    }

    @Test fun actualLoopWatchConfigurationIsLazyAndClosesBothSlotsOnStopOrStartupFailure() {
        val old = TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        try {
            for ((shareConfiguration, failStart) in listOf(true to false, false to false, false to true)) {
                val service = cn.worktool.open.core.accessibility.WorkToolAccessibilityService()
                val connections = SendWatchTestConnections(service)
                fun configuration() = trustedSendV2SessionConfiguration(
                    driverProvider = { StubDriver() },
                    scopeFor = { room, version -> SendScope(scope.deviceId, "synthetic", version, "", room) },
                    installedTargetVersion = { "offline-version" },
                    watchProvider = { AccessibilityForeignWindowWatch() },
                    bindingProvider = connections::createBinding,
                )!!
                val reliable = configuration()
                val ordinary = if (shareConfiguration) reliable else configuration()
                val queue = if (failStart) object : CommandExecutionQueue {
                    override fun start() { error("synthetic startup failure after watch attachment") }
                    override fun submit(task: Runnable): Boolean = false
                    override fun shutdown() = Unit
                } else DirectCommandExecutionQueue()
                val wire = FakeTransport()
                fun newLoop() = DeviceSessionLoop(
                    DeviceCredentials(scope.deviceId, tokenHex, 1, wsPath = "/synthetic"),
                    "https://example.invalid", crypto,
                    InMemoryJournalStore(), ImmediateScheduler(), { now }, ExecutorRegistry.defaultP0(),
                    { StubDriver() }, NeverPausedPauseManager(),
                    transportFactory = FakeTransport.Factory(wire), reliableMode = ReliableMode(Store(scope)),
                    trustedSendV2 = reliable, ordinaryTrustedSendV2 = ordinary,
                    executionQueueFactory = { queue },
                )
                assertEquals(0, connections.listenerAdds)
                val neverStarted = newLoop()
                neverStarted.prepareStart()
                neverStarted.stop()
                assertFalse(neverStarted.startPrepared())
                assertEquals(0, connections.listenerAdds)
                assertEquals(0, connections.sinkAdds)

                val loop = newLoop()
                val expected = if (shareConfiguration) 1 else 2
                if (failStart) {
                    assertThrows(IllegalStateException::class.java) { loop.start() }
                    assertEquals(0, connections.sinks.size)
                    assertEquals(expected, connections.listenerRemoves)
                } else {
                    loop.start()
                    assertEquals(expected, connections.sinks.size)
                    assertEquals(0, connections.listenerRemoves)
                    assertFalse(loop.startPrepared())
                }
                loop.stop()
                loop.stop()
                assertEquals(expected, connections.listenerAdds)
                assertEquals(expected, connections.sinkAdds)
                assertEquals(expected, connections.listenerRemoves)
                assertEquals(expected, connections.sinkRemoves)
                assertTrue(connections.listeners.isEmpty() && connections.sinks.isEmpty())
                assertFalse(loop.startPrepared())
            }
        } finally {
            TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = old
        }
    }

    @Test fun reentrantLoopStopDuringWatchFactoryNeverStartsQueueOrTransport() {
        val previous = TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        try {
            val connections = SendWatchTestConnections(cn.worktool.open.core.accessibility.WorkToolAccessibilityService())
            var queueStarts = 0
            val queue = object : CommandExecutionQueue {
                override fun start() { queueStarts++ }
                override fun submit(task: Runnable): Boolean = false
                override fun shutdown() = Unit
            }
            val wire = FakeTransport()
            val configuration = trustedSendV2SessionConfiguration(
                driverProvider = { StubDriver() },
                scopeFor = { room, version -> SendScope(scope.deviceId, "synthetic", version, "", room) },
                installedTargetVersion = { "offline-version" },
                watchProvider = { AccessibilityForeignWindowWatch() },
                bindingProvider = connections::createBinding,
            )!!
            val loop = DeviceSessionLoop(
                DeviceCredentials(scope.deviceId, tokenHex, 1, wsPath = "/synthetic"),
                "https://example.invalid", crypto,
                InMemoryJournalStore(), ImmediateScheduler(), { now }, ExecutorRegistry.defaultP0(),
                { StubDriver() }, NeverPausedPauseManager(),
                transportFactory = FakeTransport.Factory(wire), reliableMode = ReliableMode(Store(scope)),
                trustedSendV2 = configuration, executionQueueFactory = { queue },
            )
            connections.onListenerAdded = loop::stop
            loop.prepareStart()
            assertFalse(loop.startPrepared())
            assertEquals(1, connections.listenerAdds)
            assertEquals(1, connections.listenerRemoves)
            assertEquals(1, connections.sinkAdds)
            assertEquals(1, connections.sinkRemoves)
            assertEquals(0, queueStarts)
            assertFalse(wire.open)
            assertTrue(wire.sent.isEmpty())
            assertFalse(loop.startPrepared())
        } finally {
            TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = previous
        }
    }

    @Test fun fatalUiFailureAfterSendMustRemainUnknownNotCompletedFailure() {
        val store = Store(scope); val ui = TextUi()
        ui.afterSend = { throw Error("synthetic post-dispatch failure") }
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(r)
        assertEquals(1, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
        assertNull(store.incoming.values.single().resultId)
        deliver(r); assertEquals(1, ui.sends); r.loop.stop()
    }
    @Test fun postCommitThrowOrStopPreservesQualifiedResultWithoutReexecution() {
        for (crash in listOf(true, false)) {
            val store = Store(scope); val ui = TextUi()
            val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
            store.onComplete = { if (crash) throw Error("synthetic committed result interruption") else r.loop.stop() }
            if (crash) assertThrows(Error::class.java) { deliver(r) } else deliver(r)
            assertEquals(1, ui.sends)
            val command = store.incoming.values.single()
            assertEquals(CommandState.COMPLETED, command.state)
            assertTrue(store.resultForCommand(command.id)!!.body.toString().contains("LOCAL_SENT"))
            r.loop.stop(); store.onComplete = null; store.recoverStarted()
            val rebuilt = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
            deliver(rebuilt); assertEquals(1, ui.sends)
            assertEquals(command.resultId, store.incoming.values.single().resultId); rebuilt.loop.stop()
        }
    }
    @Test fun uncertainDurableClaimNeverMints203Authority() {
        val store = Store(scope); val ui = TextUi(); store.crashBeforeEffect = true
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        assertThrows(Error::class.java) { deliver(r) }
        assertEquals(0, ui.inputs); assertEquals(0, ui.sends)
        r.loop.stop(); store.recoverStarted(); store.crashBeforeEffect = false
        val rebuilt = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(rebuilt); assertEquals(0, ui.inputs); rebuilt.loop.stop()
    }
    @Test fun localConfirmationBeforeCompletionCrashNeverReexecutes() {
        val store = Store(scope); val ui = TextUi(); store.failCompletion = true
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        assertThrows(Error::class.java) { deliver(r) }
        assertEquals(1, ui.sends)
        r.loop.stop(); store.recoverStarted(); store.failCompletion = false
        val rebuilt = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        deliver(rebuilt); assertEquals(1, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state); rebuilt.loop.stop()
    }
    @Test fun reconnectDuringInputInvalidatesOldSendWindow() {
        val store = Store(scope); val ui = TextUi()
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), trusted = ui.config())
        ui.afterInput = { r.wire.listener!!.onClosed(1006, "synthetic disconnect") }
        deliver(r)
        assertEquals(1, ui.inputs); assertEquals(0, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state); r.loop.stop()
    }

    @Test fun pausedCommandRetainsPayloadAndResumesExactlyOnceOnRedelivery() {
        val store=Store(scope);val effects=AtomicInteger();var paused=true
        val pause=object: PauseManager { override fun isPaused()=paused;override fun pauseSource()="synthetic" }
        val r=running(store,effects,pause);deliver(r)
        assertEquals(0,effects.get());assertEquals(CommandState.DEFERRED,store.command("33333333-3333-4333-8333-333333333333")!!.state)
        paused=false;r.scheduler.tick(1000);assertEquals(1,effects.get());val id=store.command("33333333-3333-4333-8333-333333333333")!!.resultId
        assertNotNull(id);assertEquals(CommandState.COMPLETED,store.command("33333333-3333-4333-8333-333333333333")!!.state)
        deliver(r);assertEquals(1,effects.get());assertEquals(id,store.command("33333333-3333-4333-8333-333333333333")!!.resultId);r.loop.stop()
        val rebuilt=running(store,effects);deliver(rebuilt);assertEquals(1,effects.get());assertEquals(id,rebuilt.loop.lastResultEventId("33333333-3333-4333-8333-333333333333"));rebuilt.loop.stop()
    }
    @Test fun beforeAndAfterEffectInterruptionsRemainUnknownAcrossReconstruction() {
        for(before in listOf(true,false)) {
            val store=Store(scope);store.crashBeforeEffect=before;store.failCompletion=!before;val effects=AtomicInteger();val r=running(store,effects)
            assertThrows(Error::class.java) { deliver(r) };assertEquals(if(before)0 else 1,effects.get());r.loop.stop()
            store.recoverStarted();store.crashBeforeEffect=false;store.failCompletion=false
            val rebuilt=running(store,effects);deliver(rebuilt);assertEquals(if(before)0 else 1,effects.get())
            assertEquals(CommandState.UNKNOWN,store.command("33333333-3333-4333-8333-333333333333")!!.state)
            rebuilt.loop.sendJournalReplay();val report=store.outgoing.values.last().event.body.getValue("payload").toString()
            assertTrue(report.contains("UNKNOWN"));assertNull(rebuilt.loop.lastResultEventId("33333333-3333-4333-8333-333333333333"));rebuilt.loop.stop()
        }
    }
    @Test fun production203RefusalDoesNotOverwriteHistoricalStartedOrUnknown() {
        for (recover in listOf(false, true)) {
            // Synthetic previous attempt may have sent before result persistence failed.
            val store = Store(scope)
            store.failCompletion = true
            val effects = AtomicInteger()
            val original = running(store, effects)
            assertThrows(Error::class.java) { deliver(original) }
            assertEquals(1, effects.get())
            original.loop.stop()
            store.failCompletion = false
            if (recover) store.recoverStarted()
            val rebuilt = running(store, effects, registry = ExecutorRegistry.defaultP0())
            deliver(rebuilt)
            val command = store.command("33333333-3333-4333-8333-333333333333")!!
            assertTrue(command.state == CommandState.STARTED || command.state == CommandState.UNKNOWN)
            if (recover) assertEquals(CommandState.UNKNOWN, command.state)
            assertNull(command.resultId)
            assertNull(rebuilt.loop.lastResultEventId(command.id))
            assertEquals(1, effects.get())
            rebuilt.loop.sendJournalReplay()
            val replay = store.outgoing.values.last().event.body.getValue("payload").toString()
            assertFalse(replay.contains("SEND_NOT_ATTEMPTED"))
            rebuilt.loop.stop()
        }
    }

    // ---- G5 屏证据适配器装配（用户裁决全功能交付）：durable claim 铸造语义 ----

    /** 适配器仅由 durable claim 铸造；无 UI 时如实 UNKNOWN，不虚构成功、不落终态。 */
    @Test fun reliableAuthorityRefusesLabSelectorsBeforeAnyRootReadAndDoesNotFallBack() {
        val version = "5.0.13(84802)"
        assertTrue(LabSendCalibration.install(version))
        val store = Store(scope)
        val effects = AtomicInteger()
        var reads = 0
        val driver = object : StubDriver() {
            override fun currentActiveRoot(): cn.worktool.open.core.accessibility.tree.UiNode? {
                reads++
                return null
            }
        }
        val config = TrustedSendV2Configuration(
            scopeFor = { room, installed -> SendScope(scope.deviceId, "configured-account", installed, "", room) },
            installedTargetVersion = { version },
            assembly = TrustedSendV2Assembly(driver, null),
        )
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        try {
            val events = mutableListOf<String>()
            val run = running(store, effects, registry = ExecutorRegistry.defaultP0(), trustedV2 = config,
                screen = ScreenEvidenceSendConfiguration(), onEvent = { events += it })
            deliver(run)
            assertTrue(events.any { it.contains("ACCOUNT_AND_TARGET_EVIDENCE_UNAVAILABLE") })
            assertEquals(0, reads + effects.get())
            assertFalse(store.resultForCommand(store.incoming.keys.single())?.body.toString().contains("LOCAL_SENT"))
            run.loop.stop()
        } finally {
            TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = false
        }
    }

    @Test fun screenEvidence203MintedThroughDurableClaimFailsHonestlyWithoutUi() {
        val store = Store(scope); val effects = AtomicInteger()
        val r = running(store, effects, screen = ScreenEvidenceSendConfiguration()) // canary=Counting 执行器
        deliver(r)
        assertEquals("适配器应替换 canary 执行器（durable claim 铸造生效）", 0, effects.get())
        val command = store.incoming.values.single()
        assertEquals("无界面根节点 → 不称发送 → durable UNKNOWN", CommandState.UNKNOWN, command.state)
        assertNull("不发终态回执", command.resultId)
        assertNull(store.resultForCommand(command.id))
        deliver(r); assertEquals("不重发（UNKNOWN 不可复活）", 0, effects.get())
        r.loop.stop()
    }

    /** 严格可信组合（trustedText）在场时屏证据适配器不并行铸造（严格优先，永不双发）。 */
    @Test fun screenEvidenceConfigNeverBypassesStrictTrustedComposition() {
        val store = Store(scope); val ui = TextUi()
        val r = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(),
            trusted = ui.config(), screen = ScreenEvidenceSendConfiguration())
        deliver(r)
        assertEquals(1, ui.inputs); assertEquals(1, ui.sends)
        val command = store.incoming.values.single()
        assertEquals(CommandState.COMPLETED, command.state)
        assertTrue(store.resultForCommand(command.id)!!.body.toString().contains("LOCAL_SENT"))
        r.loop.stop()
    }

    /** 普通会话（无 reliable 装配）即使配置了适配器也不铸造：配置本身不构成新门。 */
    @Test fun ordinarySessionWithScreenEvidenceConfigDoesNotMintAdapter() {
        val store = Store(scope); val effects = AtomicInteger()
        val r = running(store, effects, screen = ScreenEvidenceSendConfiguration(), ordinary = true)
        deliver(r)
        assertEquals("普通路径无 durable claim → 无适配器 → 原注册表执行", 1, effects.get())
        r.loop.stop()
    }

    @Test fun batchAndCapacityRejectBeforeAnyEffect() {
        val store=Store(scope);val effects=AtomicInteger();val r=running(store,effects)
        deliver(r,beans=listOf(bean(),bean()));assertEquals(0,effects.get());assertTrue(store.incoming.isEmpty())
        store.capacity=0;deliver(r);assertEquals(0,effects.get());assertTrue(store.incoming.isEmpty());r.loop.stop()
    }
    @Test fun staleResumeCallbackCannotClaimAfterNewStartGeneration() {
        val store=Store(scope);val effects=AtomicInteger();var paused=true
        val pause=object: PauseManager { override fun isPaused()=paused;override fun pauseSource()="synthetic" }
        val r=running(store,effects,pause);deliver(r)
        val old=r.scheduler.tasks.first { it.first==1000L }.second
        r.loop.stop()
        val replacement=running(store,effects,pause) // A new loop owns the recovered deferred record.
        paused=false;old();assertEquals(0,effects.get())
        r.scheduler.tick(1000);assertEquals(0,effects.get())
        replacement.scheduler.tick(1000);assertEquals(1,effects.get())
        old();replacement.scheduler.tick(1000);assertEquals(1,effects.get())
        replacement.loop.stop()
    }
    @Test fun repeatedStartOnLiveLoopIsIdempotentAndDoesNotRetireCurrentResume() {
        val store=Store(scope);val effects=AtomicInteger();var paused=true
        val pause=object: PauseManager { override fun isPaused()=paused;override fun pauseSource()="synthetic" }
        val r=running(store,effects,pause);deliver(r)
        val tasks=r.scheduler.tasks.toList();val sent=r.wire.sent.size
        r.loop.start()
        assertEquals(tasks,r.scheduler.tasks);assertEquals(sent,r.wire.sent.size)
        assertEquals(0,effects.get())
        paused=false;r.scheduler.tick(1000);assertEquals(1,effects.get())
        r.loop.start();r.scheduler.tick(1000);assertEquals(1,effects.get())
        r.loop.stop()
    }
    @Test fun stopFromAnotherThreadFencesRemainingRecoveredClaims() {
        val store=Store(scope);val effects=AtomicInteger();var paused=true
        val pause=object: PauseManager { override fun isPaused()=paused;override fun pauseSource()="synthetic" }
        val r=running(store,effects,pause)
        deliver(r,"33333333-3333-4333-8333-333333333333");deliver(r,"44444444-4444-4444-8444-444444444444")
        val first=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val failed=java.util.concurrent.atomic.AtomicReference<Throwable?>()
        store.onComplete={ first.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS)) }
        paused=false
        val worker=Thread { try { r.scheduler.tick(1000) } catch(t:Throwable) { failed.set(t) } };worker.start()
        assertTrue(first.await(5,java.util.concurrent.TimeUnit.SECONDS))
        val stopper=Thread { r.loop.stop() };stopper.start()
        val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while(stopper.state!=Thread.State.BLOCKED && stopper.isAlive && System.nanoTime()<deadline) Thread.sleep(1)
        val observedBlocked=stopper.state==Thread.State.BLOCKED
        release.countDown();worker.join(5000);stopper.join(5000)
        assertTrue("stop waits for already admitted authority",observedBlocked)
        assertFalse(worker.isAlive);assertFalse(stopper.isAlive);assertNull(failed.get())
        assertEquals(1,effects.get());assertEquals(CommandState.DEFERRED,store.command("44444444-4444-4444-8444-444444444444")!!.state)
    }

    @Test fun reliableSnapshotFailureDoesNotRetryAndPausedSnapshotRemainsUnknown() {
        for (pauseAfterRead in listOf(false, true)) {
            val store = Store(scope)
            val reads = AtomicInteger()
            var paused = false
            val pause = object : PauseManager {
                override fun isPaused() = paused
                override fun pauseSource() = "synthetic"
            }
            val executor = cn.worktool.open.feature.executor.commands.GetDeviceResourceExecutor(
                object : cn.worktool.open.feature.executor.ports.DeviceResourcePort {
                    override fun snapshot(): cn.worktool.open.feature.executor.ports.DeviceResourceSnapshot {
                        reads.incrementAndGet()
                        if (!pauseAfterRead) error("synthetic local read failure")
                        paused = true
                        return cn.worktool.open.feature.executor.ports.DeviceResourceSnapshot(100, 50, 10, 5, 1000, 500,
                            deviceModel="synthetic", androidVersion="test", sdkVersion=34)
                    }
                },
                object : cn.worktool.open.feature.executor.ports.StructuredResultSink {
                    override fun onStructuredResult(commandType: Int, payload: JsonObject) { error("must not publish") }
                },
            )
            val r = running(store, AtomicInteger(), pause, ExecutorRegistry.of(executor))
            val resourceBean = bean().copy(type=513)
            deliver(r, beans=listOf(resourceBean))
            assertEquals(1, reads.get())
            val command = store.command("33333333-3333-4333-8333-333333333333")!!
            assertEquals(CommandState.UNKNOWN, command.state)
            assertNull(r.loop.lastResultEventId(command.id))
            if (pauseAfterRead) {
                assertNull(store.heldRaw)
                assertNull(r.loop.lastResultEventId(command.id))
                paused = false
                deliver(r, beans=listOf(resourceBean))
                assertEquals(1, reads.get())
                assertEquals(CommandState.UNKNOWN, store.command(command.id)!!.state)
            } else {
                assertEquals("unsupported_reliable_result_shape_or_profile", store.heldReason)
                val result = requireNotNull(store.heldRaw).toString()
                assertTrue(result.contains("201099"))
                assertTrue(result.contains("synthetic local read failure"))
            }
            r.loop.stop()
        }
    }

}
