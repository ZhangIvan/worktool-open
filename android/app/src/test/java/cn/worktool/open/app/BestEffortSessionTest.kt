/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.*
import cn.worktool.open.core.accessibility.tree.*

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.delivery.OrdinarySendAuthorityV1
import cn.worktool.open.core.protocol.delivery.OrdinarySendBeginResult
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaim
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaimStore
import cn.worktool.open.core.protocol.delivery.OrdinarySendOutcome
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
 * Real DeviceSessionLoop admission/session with synthetic journal, transport and UI nodes.
 * The experimental branch executes directly after the durable claim: it does not execute
 * CommandRunner steps, emit a RAW_CONFIRM terminal result, or prove recipient delivery.
 * Store is a synthetic collaborator, not a new SQLite crash-durability experiment.
 */
class BestEffortSessionTest {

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
        var executeZeroImmediately=false
        val tasks=mutableListOf<Pair<Long,()->Unit>>()
        override fun schedule(delayMillis: Long,task: ()->Unit): Cancellable {
            if(delayMillis==0L && executeZeroImmediately) {
                task();return object:Cancellable { override fun cancel() {} }
            }
            val item=delayMillis to task;tasks+=item
            return object: Cancellable { override fun cancel() { tasks.remove(item) } }
        }
        fun tick(delay: Long) { val selected=tasks.filter { it.first==delay };tasks.removeAll(selected.toSet());selected.forEach { it.second() } }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        var rejectSend=false;var throwSend=false
        val sent = mutableListOf<String>()
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if(throwSend)throw IllegalStateException("synthetic send failure")
            if (!open || rejectSend) return false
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
        var capacity=32;var crashBeforeEffect=false;var failCompletion=false;var heldRaw: JsonArray?=null;var heldReason: String?=null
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
    private fun hello(): String {
        val id=java.util.UUID.randomUUID().toString();val nonce=java.util.UUID.randomUUID().toString().replace("-","")
        return buildJsonObject { put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1);put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
            put("meta",codec.metaElement(FrameMeta(2,now,nonce,FrameAuth.hmacHex(token,"",id,1,now,nonce,FrameAuth.payloadDigestOfList(null)),1,id,"",1))) }.toString()
    }
    private fun bean()=WeworkMessageBean(203,roomType=1,extras=mapOf("targetRoom" to JsonPrimitive("synthetic room"),"receivedContent" to JsonPrimitive("synthetic message"),"epoch" to JsonPrimitive(1),"ts" to JsonPrimitive(now),"originalCreatedAt" to JsonPrimitive(now)))
    private data class Running(val loop: DeviceSessionLoop,val wire: FakeTransport,val builder: FrameBuilder,val scheduler: ImmediateScheduler, val journal: InMemoryJournalStore)
    private fun running(store: Store,effects: AtomicInteger,pause: PauseManager=NeverPausedPauseManager(), registry: ExecutorRegistry=ExecutorRegistry.of(CountingSendTextExecutor(effects)), trusted: TrustedTextConfiguration? = null, ui: UiDriver = StubDriver(), experimental: BestEffortTextConfiguration? = null, captureResponse:((Long,JsonObject?)->Unit)?=null, ordinary:Boolean=false, configVersion: () -> Long? = { 0L }, dryRun: () -> Boolean = { false }, events: MutableList<String> = mutableListOf(),
        ordinaryClaims: OrdinarySendClaimStore? = null, ordinaryReview: TrustedSendV2Configuration? = null): Running {
        val wire=FakeTransport();val mode=if(ordinary)null else ReliableMode(store);val scheduler=ImmediateScheduler()
        val journal=InMemoryJournalStore()
        val loop=DeviceSessionLoop(DeviceCredentials(scope.deviceId,tokenHex,1,wsPath="/synthetic"),"https://example.invalid",crypto,
            journal,scheduler,{now},registry,{ui},pause,
            transportFactory=FakeTransport.Factory(wire),reliableMode=mode,retryCountProvider={5},trustedText=trusted,bestEffortText=experimental,configurationVersion=configVersion,dryRunGate=dryRun,onEvent={events.add(it)},
            executionQueueFactory={DirectCommandExecutionQueue()},onCaptureScopeResponse=captureResponse,
            ordinarySendClaims=ordinaryClaims,ordinaryTrustedSendV2=ordinaryReview)
        loop.start();wire.serverMessage(hello())
        val builder=FrameBuilder(codec,{token},{1},crypto,{now},SendSequencer().apply { next() })
        val helloId=(codec.decode(wire.sent.first()) as WireMessage.Control).control.meta.eventId
        val ready=JsonObject(scope.fields()+mapOf("kind" to JsonPrimitive("reliable_ready"),"helloEventId" to JsonPrimitive(helloId)))
        if(!ordinary)wire.serverMessage(builder.build(3,encrypt=true,reliablePayload=JsonArray(listOf(ready))).text)
        return Running(loop,wire,builder,scheduler,journal)
    }
    @Test fun actualCaptureFactoryBodyCannotEnterGenericReportAdmission() {
        val bean = OriginalApkTextTreeProfileTest().actualProducerBean()
        for (ordinary in listOf(false, true)) {
            val store = Store(scope)
            val r = running(store, AtomicInteger(), registry = ExecutorRegistry.of(), ordinary = ordinary)
            val before = r.wire.sent.size
            val beforeRecords = store.outgoing.size
            assertFalse(r.loop.sendReportBeans(listOf(bean)))
            assertEquals(before, r.wire.sent.size)
            assertEquals(beforeRecords, store.outgoing.size)
            r.loop.stop()
        }
    }

    @Test fun reliableSessionCannotUseOrdinaryCaptureLeaseOrObservationPorts() {
        val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.of())
        val before=r.wire.sent.size
        assertNull(r.loop.captureScopeGeneration())
        assertFalse(r.loop.requestCaptureScope(r.loop.observationGeneration()!!,"a".repeat(32)))
        assertFalse(r.loop.admitLeasedObservation(r.loop.observationGeneration()!!,OriginalApkTextTreeProfileTest().actualProducerBean()){true})
        assertEquals(before,r.wire.sent.size);r.loop.stop()
    }
    @Test fun uncertainCaptureSendRetiresGenerationWithoutReplayForProbeAndObservation() {
        for(probe in listOf(true,false))for(throws in listOf(true,false)) {
            val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.of(),ordinary=true)
            val generation=r.loop.captureScopeGeneration()!!
            r.wire.throwSend=throws;r.wire.rejectSend=!throws
            val accepted=if(probe)r.loop.requestCaptureScope(generation,"a".repeat(32))
                else r.loop.admitLeasedObservation(generation,OriginalApkTextTreeProfileTest().actualProducerBean()){true}
            assertFalse(accepted);assertNull(r.loop.captureScopeGeneration())
            r.wire.throwSend=false;r.wire.rejectSend=false
            val count=r.wire.sent.size
            assertFalse(r.loop.requestCaptureScope(generation,"b".repeat(32)))
            assertFalse(r.loop.admitLeasedObservation(generation,OriginalApkTextTreeProfileTest().actualProducerBean()){true})
            assertEquals(count,r.wire.sent.size);r.loop.stop()
        }
    }

    @Test fun explicitCaptureLeaseUsesActualEncrypted904WithoutJournalAndGatesActualProducer101() {
        val store=Store(scope);var controller:RuntimeCaptureConsent?=null
        val r=running(store,AtomicInteger(),registry=ExecutorRegistry.of(),captureResponse={g,b->controller?.receive(g,b)},ordinary=true)
        var monotonic=100L
        val consent=CaptureConsent("synthetic-bound-pair",{"b".repeat(64)},{now},{monotonic},{"d".repeat(32)})
        var rejectDuringReview=false
        val control=RuntimeCaptureConsent(consent,r.loop,r.scheduler) {
            if(rejectDuringReview)controller?.decideCurrent("e".repeat(32),false){}
            val resolver:(CaptureScope)->String?={"b".repeat(64)}
            resolver
        }
        controller=control
        val sentBefore=r.wire.sent.size;val journalBefore=store.outgoing.size
        r.scheduler.tick(1000);assertEquals(sentBefore,r.wire.sent.size) // no automatic probe
        control.begin();r.scheduler.tick(0)
        val request=(codec.decode(r.wire.sent.last()) as WireMessage.V2).frame
        assertEquals(2,request.socketType);assertEquals(2,request.encryptType);assertEquals("",request.meta.commandId)
        val requestPlain=crypto.decryptList(request.encryptedList!!,request.meta.seq,request.meta.eventId,request.meta.ts)
        val item=requestPlain.jsonArray.single().jsonObject
        assertEquals(setOf("type","request","nonce"),item.keys)
        assertEquals(JsonPrimitive("capture_scope_v1"),item["request"])
        val file=java.io.File("build/contract-fixtures/capture-scope-actual-request.json")
        file.parentFile.mkdirs();file.writeText(item.toString(),Charsets.UTF_8)
        java.io.File(file.parentFile,"capture-scope-actual-request-list.json").writeText(requestPlain.toString(),Charsets.UTF_8)
        assertEquals(journalBefore,store.outgoing.size);assertTrue(store.incoming.isEmpty())
        val grant=buildJsonObject {
            put("grantId","e".repeat(32));put("profileId","synthetic-profile");put("profileHash","a".repeat(64))
            put("appVersion","synthetic(1)");put("title","synthetic-room");put("roomType",1)
            put("scopeKind","display_title_class");put("allowVisibleSnapshots",true);put("allowSameTitleRooms",true)
            put("approvedAt",now-1000);put("expiresAt",now+60000)
        }
        val reply=WeworkMessageBean(904,extras=buildJsonObject {
            put("request","capture_scope_v1");put("nonce","d".repeat(32));put("status","ok")
            put("serverTime",now);put("leaseExpiresAt",now+10000);put("scopes",JsonArray(listOf(grant)))
        })
        r.wire.serverMessage(r.builder.build(2,commandId="",apiSend=0,list=listOf(reply),encrypt=true).text)
        assertEquals(1,control.rows().size);assertFalse(control.rows().single().approved)
        val bean=OriginalApkTextTreeProfileTest().actualProducerBean()
        val generation=r.loop.captureScopeGeneration()!!
        val wireBeforeGate=r.wire.sent.size
        assertFalse(r.loop.requestCaptureScope(generation,"f".repeat(32)){false})
        assertEquals(wireBeforeGate,r.wire.sent.size);assertEquals(generation,r.loop.captureScopeGeneration())
        assertFalse(control.admit(generation,bean))
        var approved=true;rejectDuringReview=true
        control.decideCurrent("e".repeat(32),true){approved=it};r.scheduler.tick(0)
        assertFalse(approved);assertFalse(control.rows().single().approved)
        rejectDuringReview=false
        control.decideCurrent("e".repeat(32),true){approved=it};r.scheduler.tick(0);assertTrue(approved)
        assertTrue(control.admit(generation,bean))
        val observation=(codec.decode(r.wire.sent.last()) as WireMessage.V2).frame
        assertEquals(2,observation.socketType);assertEquals(2,observation.encryptType)
        assertEquals(codec.listElement(listOf(bean)),crypto.decryptList(observation.encryptedList!!,observation.meta.seq,observation.meta.eventId,observation.meta.ts))
        assertEquals(journalBefore,store.outgoing.size) // no durable replay of old private observations
        // Null known bean fields must not disappear through normalize/re-serialize before strict shape checking.
        monotonic+=5000;r.scheduler.tick(1000)
        val raw=JsonObject((codec.listElement(listOf(reply)).single() as JsonObject)+mapOf("textType" to JsonNull))
        r.wire.serverMessage(r.builder.build(2,commandId="",encrypt=true,reliablePayload=JsonArray(listOf(raw))).text)
        assertTrue(control.rows().isEmpty());assertFalse(control.admit(generation,bean))
        control.revoke();assertFalse(control.admit(generation,bean))
        val last=r.wire.sent.size;monotonic+=20000;r.scheduler.tick(1000);assertEquals(last,r.wire.sent.size)
        control.stop();r.loop.stop()
    }

    private fun RuntimeCaptureConsent.decideCurrent(id: String, allow: Boolean, result: (Boolean) -> Unit) {
        dispatchCaptureConsentDecision({ this }, rows().single { it.id == id }, allow, result)
    }

    private inner class CapturePromptSession : AutoCloseable {
        private val response = Json.parseToJsonElement(
            java.io.File("src/test/resources/capture-scope-actual-server-response.json").readText(Charsets.UTF_8)
        ).jsonArray.single().jsonObject
        private lateinit var controller: RuntimeCaptureConsent
        private val r = running(Store(scope), AtomicInteger(), registry = ExecutorRegistry.of(), ordinary = true,
            captureResponse = { generation, body -> controller.receive(generation, body) })
        private var nonceCounter = 0
        private var pendingNonce = ""
        val control get() = controller

        init {
            now = response.getValue("serverTime").jsonPrimitive.long
            val consent = CaptureConsent("synthetic-prompt-owner", { "b".repeat(64) }, { now }, { 100L }) {
                (++nonceCounter).toString(16).padStart(32, '0').also { pendingNonce = it }
            }
            controller = RuntimeCaptureConsent(consent, r.loop, r.scheduler) { { "b".repeat(64) } }
        }

        fun prompt(): CaptureConsentRow {
            control.begin()
            tick()
            val reply = JsonArray(listOf(JsonObject(response + ("nonce" to JsonPrimitive(pendingNonce)))))
            r.wire.serverMessage(r.builder.build(2, commandId = "", encrypt = true, reliablePayload = reply).text)
            return control.rows().single()
        }

        fun tick() = r.scheduler.tick(0)
        override fun close() {
            control.stop()
            r.loop.stop()
        }
    }

    @Test fun captureScopeDialogCannotApproveReplacementController() {
        CapturePromptSession().use { previous ->
            val stale = previous.prompt()
            CapturePromptSession().use { current ->
                val fresh = current.prompt()
                assertEquals(stale.id, fresh.id)
                assertEquals(stale.title, fresh.title)
                var accepted: Boolean? = null
                dispatchCaptureConsentDecision({ current.control }, stale, true) { accepted = it }
                current.tick()
                assertEquals(false, accepted)
                assertFalse(current.control.rows().single().approved)
            }
        }
    }

    @Test fun captureScopeDialogCannotRevokeReplacementController() {
        CapturePromptSession().use { previous ->
            val stale = previous.prompt()
            CapturePromptSession().use { current ->
                val fresh = current.prompt()
                var accepted: Boolean? = null
                dispatchCaptureConsentDecision({ current.control }, fresh, true) { accepted = it }
                current.tick()
                assertEquals(true, accepted)
                assertTrue(current.control.rows().single().approved)
                dispatchCaptureConsentDecision({ current.control }, stale, false) { accepted = it }
                assertEquals(false, accepted)
                assertTrue(current.control.rows().single().approved)
                dispatchCaptureConsentDecision({ current.control }, fresh, false) { accepted = it }
                assertEquals(true, accepted)
                assertFalse(current.control.rows().single().approved)
            }
        }
    }

    @Test fun refreshingSameCaptureScopeRetiresOldDialog() {
        CapturePromptSession().use { session ->
            val stale = session.prompt()
            val fresh = session.prompt()
            assertEquals(stale.id, fresh.id)
            var accepted: Boolean? = null
            dispatchCaptureConsentDecision({ session.control }, stale, true) { accepted = it }
            session.tick()
            assertEquals(false, accepted)
            assertFalse(session.control.rows().single().approved)
            dispatchCaptureConsentDecision({ session.control }, fresh, true) { accepted = it }
            session.tick()
            assertEquals(true, accepted)
            assertTrue(session.control.rows().single().approved)
        }
    }

    @Test fun delayedCaptureDecisionCannotMutateRetiredController() {
        CapturePromptSession().use { previous ->
            val pending = previous.prompt()
            var active = previous.control
            var accepted: Boolean? = null
            dispatchCaptureConsentDecision({ active }, pending, true) { accepted = it }
            assertNull(accepted)
            CapturePromptSession().use { current ->
                current.prompt()
                active = current.control
                previous.tick()
                assertEquals(false, accepted)
                assertFalse(previous.control.rows().single().approved)
                assertFalse(current.control.rows().single().approved)
            }
        }
    }

    @Test fun matchingRenewalAtOriginalDeadlineCannotRestoreLocalApproval() {
        verifyCaptureRenewal(arrival = 10_100L)
    }

    @Test fun matchingRenewalAfterOriginalDeadlineCannotRestoreLocalApproval() {
        verifyCaptureRenewal(arrival = 10_101L)
    }

    @Test fun reviewWorkCannotCarryARenewalPastTheOriginalDeadline() {
        verifyCaptureRenewal(arrival = 10_099L, finishReviewAt = 10_100L)
    }

    @Test fun matchingRenewalBeforeOriginalDeadlinePreservesLocalApproval() {
        verifyCaptureRenewal(arrival = 10_099L, expectRenewed = true)
    }

    private fun verifyCaptureRenewal(
        arrival: Long,
        finishReviewAt: Long? = null,
        expectRenewed: Boolean = false,
    ) {
        val response = Json.parseToJsonElement(
            java.io.File("src/test/resources/capture-scope-actual-server-response.json").readText(Charsets.UTF_8)
        ).jsonArray.single().jsonObject
        now = response.getValue("serverTime").jsonPrimitive.long
        val initialNonce = response.getValue("nonce").jsonPrimitive.content
        val grant = response.getValue("scopes").jsonArray.single().jsonObject.getValue("grantId").jsonPrimitive.content
        val renewalNonce = "e".repeat(32)
        val explicitRefreshNonce = "f".repeat(32)
        val nonces = listOf(initialNonce, renewalNonce, explicitRefreshNonce).iterator()
        val review = "b".repeat(64)
        var controller: RuntimeCaptureConsent? = null
        val r = running(Store(scope), AtomicInteger(), registry = ExecutorRegistry.of(), ordinary = true,
            captureResponse = { generation, body -> controller?.receive(generation, body) })
        var monotonic = 100L
        var advanceDuringReview = false
        val consent = CaptureConsent("synthetic-renewal-identity", {
            if (advanceDuringReview && finishReviewAt != null) monotonic = finishReviewAt
            review
        }, { now }, { monotonic }, nonces::next)
        val control = RuntimeCaptureConsent(consent, r.loop, r.scheduler) { { review } }
        controller = control
        fun receive(nonce: String) {
            val body = JsonArray(listOf(JsonObject(response + ("nonce" to JsonPrimitive(nonce)))))
            r.wire.serverMessage(r.builder.build(2, commandId = "", encrypt = true, reliablePayload = body).text)
        }
        val bean = OriginalApkTextTreeProfileTest().actualProducerBean()
        val generation = r.loop.captureScopeGeneration()!!
        try {
            control.begin()
            r.scheduler.tick(0)
            receive(initialNonce)
            assertFalse(control.rows().single().approved)
            var approved = false
            control.decideCurrent(grant, true) { approved = it }
            r.scheduler.tick(0)
            assertTrue(approved)
            assertTrue(consent.allowsBean(generation, bean))

            monotonic = 5_100L
            val beforeRenewal = r.wire.sent.size
            r.scheduler.tick(1000)
            assertEquals(beforeRenewal + 1, r.wire.sent.size)
            monotonic = arrival
            advanceDuringReview = true
            receive(renewalNonce)
            advanceDuringReview = false

            val beforeAdmission = r.wire.sent.size
            assertEquals(expectRenewed, control.admit(generation, bean))
            assertEquals(beforeAdmission + if (expectRenewed) 1 else 0, r.wire.sent.size)
            assertEquals(if (expectRenewed) 1 else 0, r.journal.captureReceipts(now).size)
            if (expectRenewed) {
                assertTrue(control.rows().single().approved)
                assertTrue(consent.allowsBean(generation, bean))
            } else {
                assertFalse(consent.isActive())
                assertTrue(control.rows().isEmpty())
                assertFalse(consent.allowsBean(generation, bean))
                r.scheduler.tick(1000)
                assertEquals(beforeAdmission, r.wire.sent.size)

                control.begin()
                r.scheduler.tick(0)
                receive(explicitRefreshNonce)
                assertFalse(control.rows().single().approved)
                assertFalse(consent.allowsBean(generation, bean))
                val afterExplicitRefresh = r.wire.sent.size
                assertFalse(control.admit(generation, bean))
                assertEquals(afterExplicitRefresh, r.wire.sent.size)
                assertTrue(r.journal.captureReceipts(now).isEmpty())
            }
        } finally {
            control.stop()
            r.loop.stop()
        }
    }

    @Test fun actualServerResponseBytesRequireLocalConsentAndShareAtomicRevokeWireBoundary() {
        val raw=java.io.File("src/test/resources/capture-scope-actual-server-response.json").readText(Charsets.UTF_8)
        val payload=Json.parseToJsonElement(raw).jsonArray
        val response=payload.single().jsonObject
        now=response.getValue("serverTime").jsonPrimitive.long
        val nonce=response.getValue("nonce").jsonPrimitive.content
        val grant=response.getValue("scopes").jsonArray.single().jsonObject.getValue("grantId").jsonPrimitive.content
        var controller:RuntimeCaptureConsent?=null
        val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.of(),ordinary=true,captureResponse={g,b->controller?.receive(g,b)})
        val consent=CaptureConsent("actual-fixture-synthetic-identity",{"b".repeat(64)},{now},{100L},{nonce})
        var blockDecision=false
        val checked=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val control=RuntimeCaptureConsent(consent,r.loop,r.scheduler) {
            val resolver:(CaptureScope)->String?={
                if(blockDecision) { checked.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS)) }
                "b".repeat(64)
            };resolver
        }
        controller=control;control.begin();r.scheduler.tick(0)
        r.wire.serverMessage(r.builder.build(2,commandId="",encrypt=true,reliablePayload=payload).text)
        assertEquals(1,control.rows().size);assertFalse(control.rows().single().approved)
        // Pause within the actual decision check->write call; later refusal must win in lock order.
        blockDecision=true
        control.decideCurrent(grant,true){}
        val approveThread=Thread { r.scheduler.tick(0) }.apply { isDaemon=true;start() }
        assertTrue(checked.await(2,java.util.concurrent.TimeUnit.SECONDS))
        val rejected=java.util.concurrent.CountDownLatch(1)
        val rejectThread=Thread { control.decideCurrent(grant,false){};rejected.countDown() }.apply { isDaemon=true;start() }
        assertFalse(rejected.await(100,java.util.concurrent.TimeUnit.MILLISECONDS))
        release.countDown();approveThread.join(2000);rejectThread.join(2000)
        assertEquals(0L,rejected.count);assertFalse(control.rows().single().approved)
        blockDecision=false;control.decideCurrent(grant,true){};r.scheduler.tick(0);assertTrue(control.rows().single().approved)
        val generation=r.loop.captureScopeGeneration()!!;val bean=OriginalApkTextTreeProfileTest().actualProducerBean()
        val authorizing=java.util.concurrent.CountDownLatch(1);val allowWire=java.util.concurrent.CountDownLatch(1)
        val revoked=java.util.concurrent.CountDownLatch(1);var sent=false
        val sender=Thread {
            sent=r.loop.admitLeasedObservation(generation,bean) {
                authorizing.countDown();check(allowWire.await(5,java.util.concurrent.TimeUnit.SECONDS));consent.allowsBean(generation,bean)
            }
        }.apply { isDaemon=true;start() }
        assertTrue(authorizing.await(2,java.util.concurrent.TimeUnit.SECONDS))
        val revoker=Thread { control.revoke();revoked.countDown() }.apply { isDaemon=true;start() }
        assertFalse(revoked.await(100,java.util.concurrent.TimeUnit.MILLISECONDS))
        allowWire.countDown();sender.join(2000);revoker.join(2000)
        assertTrue(sent);assertEquals(0L,revoked.count)
        val count=r.wire.sent.size;assertFalse(control.admit(generation,bean));assertEquals(count,r.wire.sent.size)
        control.stop();r.loop.stop()
    }
    @Test fun synchronousInitialScheduleCannotCancelItsRenewalSuccessor() {
        val payload=Json.parseToJsonElement(java.io.File("src/test/resources/capture-scope-actual-server-response.json").readText()).jsonArray
        val response=payload.single().jsonObject;now=response.getValue("serverTime").jsonPrimitive.long
        var controller:RuntimeCaptureConsent?=null
        val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.of(),ordinary=true,captureResponse={g,b->controller?.receive(g,b)})
        var monotonic=1L;var nonceCount=0
        val consent=CaptureConsent("synthetic-sync-schedule",{null},{now},{monotonic},{
            if(nonceCount++==0)response.getValue("nonce").jsonPrimitive.content else "f".repeat(32)
        })
        val control=RuntimeCaptureConsent(consent,r.loop,r.scheduler){{null}};controller=control
        r.scheduler.executeZeroImmediately=true;control.begin()
        assertTrue(r.scheduler.tasks.any { it.first==1000L })
        r.wire.serverMessage(r.builder.build(2,commandId="",encrypt=true,reliablePayload=payload).text)
        val before=r.wire.sent.size;monotonic+=5000;r.scheduler.tick(1000)
        assertEquals(before+1,r.wire.sent.size);assertTrue(r.scheduler.tasks.any { it.first==1000L })
        control.stop();r.loop.stop()
    }
    @Test fun deadlineLostDuringBuildNeverReachesWireAndRetiresAllocatedSequence() {
        for(probe in listOf(true,false)) {
            val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.of(),ordinary=true)
            val generation=r.loop.captureScopeGeneration()!!;val before=r.wire.sent.size;var checks=0
            val allowed={ ++checks==1 } // first gate live, post-build deadline no longer live
            val accepted=if(probe)r.loop.requestCaptureScope(generation,"a".repeat(32),allowed)
                else r.loop.admitLeasedObservation(generation,OriginalApkTextTreeProfileTest().actualProducerBean(),allowed)
            assertFalse(accepted);assertEquals(2,checks);assertEquals(before,r.wire.sent.size)
            assertNull(r.loop.captureScopeGeneration());r.loop.stop()
        }
    }

    private fun deliver(r: Running,id: String="33333333-3333-4333-8333-333333333333",beans: List<WeworkMessageBean> = listOf(bean())) {
        r.wire.serverMessage(r.builder.build(2,commandId=id,apiSend=1,list=beans,encrypt=true).text)
    }

    private class Screen : UiDriver {
        val visibility = mutableMapOf<String, Boolean?>()
        val enabled = mutableMapOf<String, Boolean?>()
        var title = "synthetic room"
        var packageValue: String? = "com.tencent.wework"
        var windowValue: Int? = 7
        var draft = ""
        var foreground = true
        var duplicateTitle = false
        var noActiveRoot = false
        var historicalText = true
        var inputs = 0
        var sends = 0
        var inputReturn = true
        var sendReturn = true
        var inputError: Throwable? = null
        var sendError: Throwable? = null
        var beforeInput: () -> Unit = {}
        var afterInput: () -> Unit = {}
        var beforeSend: () -> Unit = {}
        var readHook: (Int) -> Unit = {}
        var reads = 0
        var time = 0L
        var actualRecipient = "synthetic room"
        val deliveries = mutableListOf<String>()
        inner class Node(val kind: String) : UiNode {
            override val isVisibleToUser: Boolean? get() = if (visibility.containsKey(kind)) visibility[kind] else true
            override val isEnabled: Boolean? get() = if (enabled.containsKey(kind)) enabled[kind] else true
            override val packageName get() = packageValue
            override val windowId get() = windowValue
            override val text get() = when(kind) {
                "title" -> title; "input" -> draft; "send" -> "send"; "history" -> "synthetic message"; else -> ""
            }
            override val contentDescription: String? = null
            override val viewIdResourceName get() = "com.tencent.wework:id/" + when(kind) {
                // W7C3b 2026-11-15 校准迁移：发送钮 ith→iu1（Button）；ith=消息文本（CHAT_MESSAGE_TEXT）。
                "title" -> "o6j"; "input" -> "iu5"; "send" -> "iu1"; else -> "other"
            }
            override val className get() = when(kind) {
                "input" -> "android.widget.EditText"; "send" -> "android.widget.Button"; else -> "android.widget.TextView"
            }
            override val isClickable get() = kind == "send"
            override val isScrollable = false
            override val isEditable get() = kind == "input"
            val children: List<UiNode> get() = if(kind == "root") listOf(Node("title"),Node("input"),Node("send")) +
                (if(duplicateTitle) listOf(Node("title")) else emptyList()) +
                (if(historicalText) listOf(Node("history")) else emptyList()) else emptyList()
            override val childCount get() = children.size
            override fun childAt(index: Int) = children.getOrNull(index)
            override val parent: UiNode? = null
            override val bounds = NodeRect(0,0,100,100)
            override fun performAction(action: Int, textArgument: String?): Boolean {
                when(action) {
                    NodeAction.SET_TEXT -> { beforeInput(); inputs++; draft = textArgument!!; afterInput(); inputError?.let { throw it }; return inputReturn }
                    NodeAction.CLICK -> { beforeSend(); sends++; deliveries += actualRecipient; draft = ""; sendError?.let { throw it }; return sendReturn }
                    else -> error("unexpected fallback action")
                }
            }
        }
        override fun currentActiveRoot(): UiNode? { reads++; readHook(reads); return if(noActiveRoot) null else Node("root") }
        override fun currentRoot(): UiNode? = error("background-root fallback forbidden")
        override fun ensureTargetForeground() = foreground
        override fun click(node: UiNode): Boolean = error("gesture fallback forbidden")
        override fun inputText(node: UiNode,text: String): Boolean = error("paste fallback forbidden")
        override fun scroll(node: UiNode,direction: ScrollDirection): Boolean = error("navigation forbidden")
        override fun goBack(): Boolean = error("navigation forbidden")
        override fun sleep(ms: Long) = error("polling/retry forbidden")
        override fun nowMillis() = time
    }
    private data class Experiment(val store: Store, val run: Running, val observations: MutableList<BestEffortObservation>)
    private fun experiment(ui: Screen, store: Store = Store(scope)): Experiment {
        val observations = mutableListOf<BestEffortObservation>()
        val r = running(store, AtomicInteger(), registry=ExecutorRegistry.defaultP0(), ui=ui,
            experimental=BestEffortTextConfiguration(observed={observations.add(it)}))
        return Experiment(store,r,observations)
    }
    private fun unresolved(e: Experiment) {
        assertEquals(CommandState.UNKNOWN, e.store.incoming.values.single().state)
        assertNull(e.store.incoming.values.single().resultId)
        assertTrue(e.store.outgoing.values.none { it.event.body["purpose"] == JsonPrimitive("result") })
    }
    @Test fun configurationChangesAfterDryDecisionMakeClaimObservableUnknownWithoutAction() {
        val store = Store(scope)
        val ui = Screen()
        val events = mutableListOf<String>()
        var dryDecisionRead = false
        var laterChecks = 0
        val run = running(store, AtomicInteger(), registry = ExecutorRegistry.defaultP0(), ui = ui,
            experimental = BestEffortTextConfiguration(observed = { error("no action observation expected") }),
            dryRun = { dryDecisionRead = true; false }, events = events,
            configVersion = { if (dryDecisionRead && ++laterChecks >= 2) 1L else 0L })
        deliver(run)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
        assertNull(store.incoming.values.single().resultId)
        assertEquals(0, ui.inputs); assertEquals(0, ui.sends)
        assertTrue(events.any { it.contains("configuration changed after claim") })
        assertTrue(store.outgoing.values.none { it.event.body["purpose"] == JsonPrimitive("result") })
        deliver(run); run.scheduler.tick(1000)
        assertEquals(0, ui.inputs); assertEquals(0, ui.sends)
        assertEquals(CommandState.UNKNOWN, store.incoming.values.single().state)
        run.loop.stop()
    }

    @Test fun historicalTextAndClearedDraftAreOnlyObservations() {
        val ui=Screen(); val e=experiment(ui)
        ui.beforeInput={assertEquals(CommandState.STARTED,e.store.incoming.values.single().state)}
        deliver(e.run); unresolved(e)
        assertEquals(1,ui.inputs); assertEquals(1,ui.sends)
        val o=e.observations.single();assertEquals(BestEffortPhase.SEND_ATTEMPTED,o.phase)
        assertEquals(true,o.draftEmptyObserved);assertEquals(1,o.matchingVisibleTexts)
        deliver(e.run);e.run.scheduler.tick(1000);assertEquals(1,ui.sends)
        e.run.loop.stop();val restarted=experiment(ui,e.store);deliver(restarted.run);restarted.run.scheduler.tick(1000)
        assertEquals(1,ui.sends);assertTrue(restarted.observations.isEmpty());unresolved(restarted)
    }
    @Test fun falseAndThrowableNeverRetryEitherAction() {
        for (input in listOf(true,false)) for (error in listOf<Throwable?>(null,IllegalStateException("synthetic"),AssertionError("synthetic"))) {
            val ui=Screen()
            if(input){ui.inputReturn=false;ui.inputError=error}else{ui.sendReturn=false;ui.sendError=error}
            val e=experiment(ui);deliver(e.run);deliver(e.run);e.run.scheduler.tick(1000);unresolved(e)
            assertEquals(1,ui.inputs);assertEquals(if(input) 0 else 1,ui.sends)
            assertEquals(if(input) BestEffortPhase.INPUT_ATTEMPTED else BestEffortPhase.SEND_ATTEMPTED,e.observations.single().phase)
        }
    }
    @Test fun missingAmbiguousOrWrongContextRefusesBeforeInput() {
        val variants: List<(Screen)->Unit> = listOf(
            {it.duplicateTitle=true},{it.packageValue=null},{it.windowValue=null},{it.packageValue="other"},
            {it.title="other"},{it.foreground=false},{it.noActiveRoot=true},{it.draft="preserve"})
        variants.forEach { alter -> val ui=Screen();alter(ui);val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals(0,ui.inputs);assertEquals(0,ui.sends);assertEquals(BestEffortPhase.NOT_ATTEMPTED,e.observations.single().phase) }
    }
    @Test fun targetWindowForegroundOrDeadlineChangedBetweenActionsStopsSend() {
        val variants: List<(Screen)->Unit> = listOf(
            {it.title="other"},{it.windowValue=8},{it.packageValue="other"},{it.foreground=false},
            {it.noActiveRoot=true},{it.time=6000})
        variants.forEach { alter -> val ui=Screen();ui.afterInput={alter(ui)};val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals(1,ui.inputs);assertEquals(0,ui.sends) }
    }
    @Test fun stopOrDisconnectBetweenActionsStopsSend() {
        for(stop in listOf(true,false)) {
            val ui=Screen();val e=experiment(ui)
            ui.afterInput={if(stop)e.run.loop.stop() else e.run.wire.close(1006,"synthetic disconnect")}
            deliver(e.run);unresolved(e);assertEquals(1,ui.inputs);assertEquals(0,ui.sends)
        }
    }
    @Test fun changedSecondReadStopsInput() {
        val ui=Screen();ui.readHook={if(it==2)ui.title="other"};val e=experiment(ui);deliver(e.run)
        unresolved(e);assertEquals(0,ui.inputs);assertEquals(0,ui.sends)
    }
    @Test fun historicalStartedCannotMintAnExperimentalCapability() {
        val ui=Screen();val e=experiment(ui);e.store.crashBeforeEffect=true
        try { deliver(e.run) } catch (_: Error) {}
        assertEquals(CommandState.STARTED,e.store.incoming.values.single().state);assertEquals(0,ui.inputs)
        e.run.loop.stop();e.store.crashBeforeEffect=false
        val restarted=experiment(ui,e.store);deliver(restarted.run);restarted.run.scheduler.tick(1000)
        assertEquals(0,ui.inputs);assertEquals(0,ui.sends);assertTrue(restarted.observations.isEmpty())
    }
    @Test fun defaultLoopNeverInstallsExperiment() {
        val ui=Screen();val r=running(Store(scope),AtomicInteger(),registry=ExecutorRegistry.defaultP0(),ui=ui)
        deliver(r);assertEquals(0,ui.inputs);assertEquals(0,ui.sends)
    }
    // Called separately by the risk diagnostic suite, not a safety assertion.
    fun demonstrateMisdelivery(sameVisibleName: Boolean) {
        val ui=Screen();val e=experiment(ui)
        ui.beforeSend={
            ui.actualRecipient="WRONG synthetic recipient"
            if(!sameVisibleName)ui.title="WRONG synthetic recipient"
        }
        deliver(e.run);unresolved(e)
        assertEquals(listOf("WRONG synthetic recipient"),ui.deliveries)
        assertEquals(1,ui.sends)
        assertEquals(BestEffortPhase.SEND_ATTEMPTED,e.observations.single().phase)
        println("UNSAFE_COUNTEREXAMPLE: recipient changed after final check; misdelivery reproduced; sameVisibleName=$sameVisibleName; durable UNKNOWN")
    }

    fun demonstrateDraftOverwrite() {
        val ui=Screen();val e=experiment(ui)
        ui.beforeInput={ui.draft="new human draft after empty check"}
        ui.afterInput={assertEquals("synthetic message",ui.draft);ui.foreground=false}
        deliver(e.run);unresolved(e)
        assertEquals(1,ui.inputs);assertEquals(0,ui.sends);assertEquals("synthetic message",ui.draft)
        println("UNSAFE_COUNTEREXAMPLE: human draft created after empty check was overwritten; no cleanup; durable UNKNOWN")
    }

    @Test fun hiddenDisabledOrUnknownNodesRefuseBeforeInput() {
        for (kind in listOf("root", "title", "input", "send")) for (value in listOf(false, null)) {
            val ui=Screen();ui.visibility[kind]=value;val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals("visibility=$value kind=$kind",0,ui.inputs);assertEquals(0,ui.sends)
            assertEquals(BestEffortPhase.NOT_ATTEMPTED,e.observations.single().phase)
        }
        for (kind in listOf("input", "send")) for (value in listOf(false, null)) {
            val ui=Screen();ui.enabled[kind]=value;val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals("enabled=$value kind=$kind",0,ui.inputs);assertEquals(0,ui.sends)
        }
    }
    @Test fun hiddenDisabledOrUnknownNodesBeforeSendStopFurtherEffects() {
        for (kind in listOf("root", "title", "input", "send")) for (value in listOf(false, null)) {
            val ui=Screen();ui.afterInput={ui.visibility[kind]=value};val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals(1,ui.inputs);assertEquals("visibility=$value kind=$kind",0,ui.sends)
            assertEquals("synthetic message",ui.draft)
        }
        for (kind in listOf("input", "send")) for (value in listOf(false, null)) {
            val ui=Screen();ui.afterInput={ui.enabled[kind]=value};val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals(1,ui.inputs);assertEquals("enabled=$value kind=$kind",0,ui.sends)
            assertEquals("synthetic message",ui.draft)
        }
    }
    @Test fun hiddenOrUnknownSameTextIsNotAVisibleObservation() {
        for(value in listOf(false,null)) {
            val ui=Screen();ui.visibility["history"]=value;val e=experiment(ui);deliver(e.run);unresolved(e)
            assertEquals(1,ui.sends);assertEquals(0,e.observations.single().matchingVisibleTexts)
        }
    }


    private class OrdinaryClaims : OrdinarySendClaimStore {
        val rows = mutableMapOf<String, Pair<OrdinarySendClaim, OrdinarySendOutcome?>>()
        var beforeBegin: () -> Unit = {}
        var starts = 0
        var failFinish = false
        override fun recoverStarted() {
            rows.replaceAll { _, row -> if (row.second == null) row.first to OrdinarySendOutcome.UNKNOWN else row }
        }
        override fun begin(claim: OrdinarySendClaim, now: Long): Boolean {
            if (claim.commandId in rows) return false
            starts++
            rows[claim.commandId] = claim to null
            beforeBegin()
            return true
        }
        override fun isStarted(claim: OrdinarySendClaim) = rows[claim.commandId] == (claim to null)
        override fun finish(claim: OrdinarySendClaim, outcome: OrdinarySendOutcome): Boolean {
            if (failFinish) error("synthetic finish failure")
            if (!isStarted(claim)) return false
            rows[claim.commandId] = claim to outcome
            return true
        }
    }

    private fun deliverOrdinary(r: Running, id: String, encrypted: Boolean = true, modified: Boolean = false,
        created: Long = now,
    ) {
        val command = bean().copy(extras = bean().extras + mapOf(
            "ts" to JsonPrimitive(created), "originalCreatedAt" to JsonPrimitive(created),
        ))
        val original = codec.listElement(listOf(command)).single().jsonObject
        val stamp = buildJsonObject {
            put("version", 1)
            put("deviceId", scope.deviceId)
            put("tokenVersion", 1)
            put("ownerDigest", "a".repeat(64))
            put("createdAt", created)
            put("expiresAt", created + OrdinarySendAuthorityV1.TTL_MILLIS)
            put("payloadDigest", if (modified) "0".repeat(64) else OrdinarySendAuthorityV1.payloadDigest(original))
        }
        val signed = command.copy(extras = command.extras + (OrdinarySendAuthorityV1.FIELD to stamp))
        r.wire.serverMessage(r.builder.build(2, commandId = id, list = listOf(signed), encrypt = encrypted).text)
    }

    @Test fun ordinarySendClaimClosesWithoutReviewedProvisionAndRejectsPlainOrConflictingStamp() {
        val claims = OrdinaryClaims()
        val effects = AtomicInteger()
        val r = running(Store(scope), effects, ordinary = true, ordinaryClaims = claims)
        deliverOrdinary(r, java.util.UUID.randomUUID().toString(), encrypted = false)
        deliverOrdinary(r, java.util.UUID.randomUUID().toString(), modified = true)
        deliverOrdinary(r, java.util.UUID.randomUUID().toString(), created = now - OrdinarySendAuthorityV1.TTL_MILLIS)
        assertEquals(0, claims.starts)
        val id = java.util.UUID.randomUUID().toString()
        deliverOrdinary(r, id)
        deliverOrdinary(r, id)
        assertEquals(1, claims.starts)
        assertEquals(OrdinarySendOutcome.NOT_ATTEMPTED, claims.rows.getValue(id).second)
        assertEquals(0, effects.get())
        r.loop.stop()
    }

    private class OrdinaryScreen(private val beforeMutation: () -> Unit) : UiDriver by StubDriver() {
        var reads = 0
        var inputs = 0
        var clicks = 0
        var draft = ""
        val rows = mutableListOf<String>()
        private inner class Entry(val id: String, val label: () -> String = { "" },
            val nodes: () -> List<Entry> = { emptyList() }) : UiNode {
            override val packageName = "com.tencent.wework"
            override val windowId = 7
            override val className = "synthetic"
            override val text get() = label()
            override val contentDescription: String? = null
            override val viewIdResourceName = id
            override val isClickable = id == "send"
            override val isScrollable = false
            override val isEditable = id == "input"
            override val childCount get() = nodes().size
            override val bounds = NodeRect(0, 0, 10, 10)
            override val parent: UiNode? = null
            override fun childAt(index: Int) = nodes().getOrNull(index)
            override fun performAction(action: Int, textArgument: String?) = error("synthetic driver owns the action channel")
        }
        private val title = Entry("title", { "synthetic room" })
        private val input = Entry("input", { draft })
        private val send = Entry("send")
        private val list = Entry("list", nodes = {
            rows.map { text -> Entry("row", nodes = { listOf(Entry("text", { text }), Entry("out")) }) }
        })
        private val root = Entry("root", nodes = { listOf(title, input, send, list) })
        override fun currentActiveRoot(): UiNode { reads++; return root }
        override fun inputText(node: UiNode, text: String): Boolean {
            beforeMutation()
            check(node.viewIdResourceName == "input")
            inputs++
            draft = text
            return true
        }
        override fun click(node: UiNode): Boolean {
            beforeMutation()
            check(node.viewIdResourceName == "send")
            clicks++
            rows += draft
            draft = ""
            return true
        }
    }

    private fun ordinaryReview(ui: UiDriver): TrustedSendV2Configuration {
        val version = "synthetic-ordinary-authority"
        fun selector(id: String) = cn.worktool.open.core.accessibility.rules.SelectorDef(
            id, cn.worktool.open.core.accessibility.rules.MatchSpec(resourceId = id),
        )
        if (CalibratedChatEvidenceRegistry.lookup(version) == null) {
            CalibratedChatEvidenceRegistry.register(CalibratedChatEvidenceProfile(
                version, selector("title"), selector("list"), selector("row"), selector("text"), selector("out"),
                selector("failure"), selector("input"), selector("send"), "synthetic-only",
            ))
        }
        return TrustedSendV2Configuration(
            scopeFor = { room, installed -> SendScope(scope.deviceId, "synthetic-account", installed, "", room) },
            installedTargetVersion = { version },
            assembly = TrustedSendV2Assembly(ui, null),
        )
    }

    @Test fun ordinarySignedClaimRejectsAdministrativeIdentityAndSurvivesRestart() {
        val claims = OrdinaryClaims()
        val id = java.util.UUID.randomUUID().toString()
        val ui = OrdinaryScreen { assertNull(claims.rows.getValue(id).second) }
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = true
        try {
            val review = ordinaryReview(ui)
            val r = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true, ordinaryClaims = claims, ordinaryReview = review)
            deliverOrdinary(r, id)
            assertEquals(OrdinarySendOutcome.NOT_ATTEMPTED, claims.rows.getValue(id).second)
            assertEquals(0, ui.reads + ui.inputs + ui.clicks)
            assertEquals(1, claims.starts)
            r.loop.stop()
            val restore = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true, ordinaryClaims = claims, ordinaryReview = review)
            deliverOrdinary(restore, id)
            assertEquals(0, ui.reads + ui.inputs + ui.clicks)
            assertEquals(1, claims.starts)
            restore.loop.stop()
        } finally {
            TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = false
        }
    }

    @Test fun ordinaryClaimInvalidationAfterStoragePreservesUnknownWithoutFakeActions() {
        val claims = OrdinaryClaims()
        val id = java.util.UUID.randomUUID().toString()
        val ui = OrdinaryScreen { error("invalidated authority must not act") }
        var config = 0L
        claims.beforeBegin = { config++ }
        val r = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true, ordinaryClaims = claims,
            ordinaryReview = ordinaryReview(ui), configVersion = { config })
        deliverOrdinary(r, id)
        assertEquals(OrdinarySendOutcome.UNKNOWN, claims.rows.getValue(id).second)
        assertEquals(0, ui.inputs)
        assertEquals(0, ui.clicks)
        r.loop.stop()
    }


    @Test fun ordinaryClaimDisconnectAfterDurableStartCannotAct() {
        val claims = OrdinaryClaims()
        val id = java.util.UUID.randomUUID().toString()
        val ui = OrdinaryScreen { error("retired connection must not act") }
        val r = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true,
            ordinaryClaims = claims, ordinaryReview = ordinaryReview(ui))
        claims.beforeBegin = { r.wire.close(1000, "synthetic connection retired") }
        deliverOrdinary(r, id)
        assertEquals(OrdinarySendOutcome.UNKNOWN, claims.rows.getValue(id).second)
        assertEquals(0, ui.inputs + ui.clicks)
        r.loop.stop()
    }

    @Test fun ordinaryStorageFailureLeavesStartedForRecoveryWithoutActionOrReplay() {
        for (phase in listOf("begin", "finish")) {
            val claims = OrdinaryClaims()
            val id = java.util.UUID.randomUUID().toString()
            val ui = OrdinaryScreen { error("unprovisioned storage path must not act") }
            if (phase == "begin") claims.beforeBegin = { error("synthetic ambiguous commit") }
            else claims.failFinish = true
            val r = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true, ordinaryClaims = claims)
            deliverOrdinary(r, id)
            assertTrue(id in claims.rows)
            assertNull(claims.rows.getValue(id).second)
            r.loop.stop()
            claims.beforeBegin = {}
            claims.failFinish = false
            val restore = running(Store(scope), AtomicInteger(), ui = ui, ordinary = true, ordinaryClaims = claims)
            assertEquals(OrdinarySendOutcome.UNKNOWN, claims.rows.getValue(id).second)
            deliverOrdinary(restore, id)
            assertEquals(1, claims.starts)
            assertEquals(OrdinarySendOutcome.UNKNOWN, claims.rows.getValue(id).second)
            assertEquals(0, ui.inputs + ui.clicks)
            restore.loop.stop()
        }
    }

    @Test fun ordinaryCapacityRefusalReportsFailureButAmbiguousRefusalDoesNot() {
        for (refusal in listOf(OrdinarySendBeginResult.CAPACITY_EXHAUSTED, OrdinarySendBeginResult.RETAINED_OR_UNAVAILABLE, null)) {
            val backing = OrdinaryClaims()
            val claims = object : OrdinarySendClaimStore by backing {
                override fun beginResult(claim: OrdinarySendClaim, now: Long) = refusal ?: error("synthetic ambiguous storage failure")
            }
            val ui = OrdinaryScreen { error("refused claim must never touch UI") }
            val effects = AtomicInteger()
            val r = running(Store(scope), effects, ui = ui, ordinary = true, ordinaryClaims = claims)
            val id = java.util.UUID.randomUUID().toString()
            deliverOrdinary(r, id)
            val frames = r.wire.sent.mapNotNull { (codec.decode(it) as? WireMessage.V2)?.frame }
                .filter { it.meta.commandId == id && it.socketType == MessageTypes.SOCKET_RAW_CONFIRM }
            if (refusal == OrdinarySendBeginResult.CAPACITY_EXHAUSTED) {
                assertEquals(1, frames.size)
                val frame = frames.single()
                val body = if (frame.encryptedList != null)
                    crypto.decryptList(frame.encryptedList!!, frame.meta.seq, frame.meta.eventId, frame.meta.ts)
                else codec.listElement(frame.list)
                val result = (body as JsonArray).single().jsonObject
                assertEquals(JsonPrimitive(cn.worktool.open.feature.executor.exec.ExecutorErrorCodes.ACTION_REJECTED), result["errorCode"])
                assertTrue(result["errorReason"].toString().contains("capacity exhausted"))
            } else assertTrue(frames.isEmpty())
            assertEquals(0, backing.starts)
            assertEquals(0, ui.reads + ui.inputs + ui.clicks + effects.get())
            r.loop.stop()
        }
    }
}
