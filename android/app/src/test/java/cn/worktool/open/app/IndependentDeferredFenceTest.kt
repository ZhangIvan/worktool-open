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
class IndependentDeferredFenceTest {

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

    private class StubDriver : UiDriver {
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
        var throwCompletionOnce=false;var capacity=32;var crashBeforeEffect=false;var failCompletion=false;var heldRaw: JsonArray?=null
        override fun append(event: LogicalEvent): Boolean { if(outgoing.size>=capacity)return false;outgoing[event.id]=OutRecord(event,OutState.PENDING,0,0);return true }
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
            if(throwCompletionOnce) { throwCompletionOnce=false;throw IllegalStateException("synthetic nonpoisoned completion rejection") };if(failCompletion)throw Error("synthetic completion checkpoint")
            check(incoming.getValue(id).state==CommandState.STARTED);check(append(result));incoming[id]=incoming.getValue(id).copy(state=CommandState.COMPLETED,resultId=result.id);return true
        }
        override fun holdResultRaw(id: String,payload: JsonArray,reason: String) { heldRaw=payload;unknown(id) }
        override fun commands(limit: Int)=incoming.values.take(limit)
        override fun recoverStarted() { incoming.keys.toList().forEach { if(incoming[it]!!.state==CommandState.STARTED) unknown(it) } }
        override fun close() {}
    }
    private val scope=ReliableScope("synthetic","synthetic-device","synthetic-pair",1)
    private val crypto=SessionCrypto.fromSharedSecret(ByteArray(32){3},"synthetic")
    private fun hello(): String {
        val id=java.util.UUID.randomUUID().toString();val nonce=java.util.UUID.randomUUID().toString().replace("-","")
        return buildJsonObject { put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1);put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
            put("meta",codec.metaElement(FrameMeta(2,now,nonce,FrameAuth.hmacHex(token,"",id,1,now,nonce,FrameAuth.payloadDigestOfList(null)),1,id,"",1))) }.toString()
    }
    private fun bean()=WeworkMessageBean(203,roomType=1,extras=mapOf("targetRoom" to JsonPrimitive("synthetic room"),"receivedContent" to JsonPrimitive("synthetic message"),"epoch" to JsonPrimitive(1),"ts" to JsonPrimitive(now),"originalCreatedAt" to JsonPrimitive(now)))
    private data class Running(val loop: DeviceSessionLoop,val wire: FakeTransport,val builder: FrameBuilder,val scheduler: ImmediateScheduler)
    private fun running(store: Store,effects: AtomicInteger,pause: PauseManager=NeverPausedPauseManager()): Running {
        val wire=FakeTransport();val mode=ReliableMode(store);val scheduler=ImmediateScheduler()
        val loop=DeviceSessionLoop(DeviceCredentials(scope.deviceId,tokenHex,1,wsPath="/synthetic"),"https://example.invalid",crypto,
            InMemoryJournalStore(),scheduler,{now},ExecutorRegistry.of(CountingSendTextExecutor(effects)),{StubDriver()},pause,
            transportFactory=FakeTransport.Factory(wire),reliableMode=mode,executionQueueFactory={DirectCommandExecutionQueue()})
        loop.start();wire.serverMessage(hello())
        val builder=FrameBuilder(codec,{token},{1},crypto,{now},SendSequencer().apply { next() })
        val helloId=(codec.decode(wire.sent.first()) as WireMessage.Control).control.meta.eventId
        val ready=JsonObject(scope.fields()+mapOf("kind" to JsonPrimitive("reliable_ready"),"helloEventId" to JsonPrimitive(helloId)))
        wire.serverMessage(builder.build(3,encrypt=true,reliablePayload=JsonArray(listOf(ready))).text)
        return Running(loop,wire,builder,scheduler)
    }
    private fun deliver(r: Running,id: String="33333333-3333-4333-8333-333333333333",beans: List<WeworkMessageBean> = listOf(bean())) {
        r.wire.serverMessage(r.builder.build(2,commandId=id,apiSend=1,list=beans,encrypt=true).text)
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
    @Test fun batchAndCapacityRejectBeforeAnyEffect() {
        val store=Store(scope);val effects=AtomicInteger();val r=running(store,effects)
        deliver(r,beans=listOf(bean(),bean()));assertEquals(0,effects.get());assertTrue(store.incoming.isEmpty())
        store.capacity=0;deliver(r);assertEquals(0,effects.get());assertTrue(store.incoming.isEmpty());r.loop.stop()
    }
    @Test fun holdStopsRemainingDeferredCommandsInSameSnapshot() {
        val store=Store(scope);val effects=AtomicInteger();var paused=true
        val pause=object: PauseManager { override fun isPaused()=paused;override fun pauseSource()="synthetic" }
        val r=running(store,effects,pause)
        deliver(r,"33333333-3333-4333-8333-333333333333")
        deliver(r,"44444444-4444-4444-8444-444444444444")
        assertEquals(0,effects.get());assertEquals(2,store.incoming.size)
        store.throwCompletionOnce=true;paused=false;r.scheduler.tick(1000)
        println("effectsAfterFirstCompletionFailure=${effects.get()} secondState=${store.command("44444444-4444-4444-8444-444444444444")!!.state}")
        assertEquals("fatal HOLD must fence later effects in the same recovered snapshot",1,effects.get())
        r.loop.stop()
    }
}
