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
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import cn.worktool.open.feature.executor.commands.GetDeviceResourceExecutor
import cn.worktool.open.feature.executor.ports.DeviceResourcePort
import cn.worktool.open.feature.executor.ports.DeviceResourceSnapshot
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic executors through the real protocol, session loop, runner and output scope. */
class QueryStopSessionWiringTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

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

    private fun helloAckText(builder: FrameBuilder): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "7e3b98e90a47796c8e86633fddac8d8f"
        val ts = now
        val hmac = FrameAuth.hmacHex(token, "", eventId, 1, ts, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            kotlinx.serialization.json.buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", ts)
                put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, ts, nonce, hmac, 1, eventId, "", 1)))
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
                    // U4：载荷 ts = 指令原创建时间（server flushQueued 注入点；帧 meta.ts
                    // 恒新鲜——FrameVerifier ±30s 冻结规则，TTL 判定源不可用帧时间戳）
                    payloadTs?.let { put("ts", JsonPrimitive(it)) }
                    objectName?.let { put("objectName", JsonPrimitive(it)) }
                },
            ),
        ),
    ).text

    private fun newLoop(
        transport: FakeTransport,
        journal: cn.worktool.open.core.protocol.delivery.JournalStore,
        registry: ExecutorRegistry,
        pause: PauseManager,
        events: MutableList<String>,
        onDeferred: ((String, Int, Long) -> Unit)? = null,
        ttlMillis: (() -> Long?)? = null,
        retryCount: (() -> Int)? = null,
        driver: UiDriver = StubDriver(),
        dryRun: (() -> Boolean)? = null,
        onResult: ((String, Int, Int, Boolean) -> Unit)? = null,
        queryFactory: ((cn.worktool.open.feature.executor.query.QueryResultSink, StructuredResultSink) -> ExecutorRegistry)? = null,
        batchHook: (() -> List<cn.worktool.open.feature.executor.ports.TargetOutcome>)? = null,
        eventHook: ((String) -> Unit)? = null,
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
            onEvent = { events.add(it); eventHook?.invoke(it) },
            onDeferred = onDeferred,
            expiredTtlMillis = ttlMillis,
            retryCountProvider = retryCount,
            dryRunGate = dryRun,
            onExecResult = onResult,
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )
    }


    private fun exercise(type:Int=507, rejectCommit:Boolean=false, throwObserver:Boolean=false,
        dry:Boolean=false, pause:Boolean=false, failAfterRead:Boolean=false, stale:Int=0, sequential:Boolean=false):List<String> {
        val wire=FakeTransport()
        val stored=InMemoryJournalStore()
        var rejectedWrites=0
        val journal=object:cn.worktool.open.core.protocol.delivery.JournalStore by stored {
            override fun append(entry:cn.worktool.open.core.protocol.delivery.JournalEntry) {
                if(rejectCommit && entry.frameText.contains("\"socketType\":2")) {
                    rejectedWrites++;error("synthetic admission failure")
                }
                stored.append(entry)
            }
        }
        val attempts=AtomicInteger();var snapshots=0
        val events=mutableListOf<String>();val results=mutableListOf<Boolean>()
        lateinit var loop:DeviceSessionLoop
        fun executor(query:cn.worktool.open.feature.executor.query.QueryResultSink,
            structured:StructuredResultSink)=object:CommandExecutor {
            override val commandType=type
            override fun riskLevel(intent:CommandIntent)=RiskLevel.L0
            override fun buildPlan(intent:CommandIntent):ExecutionPlan {
                var reads=0
                return ExecutionPlan(type,RiskLevel.L0,"private-target","private-params",
                    listOf(PlanStep("read", "synthetic read") {
                        val ordinal=attempts.incrementAndGet();reads=if(sequential && ordinal==2) 2 else 1
                        if (failAfterRead) StepOutcome.Failure(201001,"private-failure")
                        else {
                            if(type==502) query.onQueryResult(502,cn.worktool.open.feature.executor.query.QueryResult.FriendList(listOf("private-person")))
                            else structured.onStructuredResult(type,buildJsonObject { put("nameList",kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("private-person")))) })
                            if(stale!=0) {
                                loop.stop()
                                if(stale==2) {loop.start();wire.serverMessage(helloAckText(serverBuilder(now)))}
                            }
                            StepOutcome.Success
                        }
                    },PlanStep("boundary", "synthetic boundary") {StepOutcome.Success}),queryStopDiagnostics={ snapshots++
                        cn.worktool.open.feature.executor.runtime.QueryStopDiagnostics(
                            if(reads==0) cn.worktool.open.feature.executor.runtime.QueryStopReason.NOT_REACHED else if(reads==2) cn.worktool.open.feature.executor.runtime.QueryStopReason.EMPTY_REGION else cn.worktool.open.feature.executor.runtime.QueryStopReason.SCROLL_REJECTED,reads)
                    })
            }
        }
        val fallback=ExecutorRegistry.of(executor(cn.worktool.open.feature.executor.query.QueryResultSink {_,_->error("unbound")},StructuredResultSink {_,_->error("unbound")}))
        loop=newLoop(wire,journal,fallback,
            if(pause) AlwaysPausedPauseManager() else cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),events,
            retryCount={5},dryRun={dry},onResult={_,_,_,success->results.add(success)},
            queryFactory={q,s->ExecutorRegistry.of(executor(q,s))},
            eventHook={if(throwObserver && it.startsWith("列表读取观察：")) throw AssertionError("private-observer")})
        val builder=serverBuilder(now)
        loop.start();wire.serverMessage(helloAckText(builder))
        wire.serverMessage(commandFrame(builder,"11111111-aaaa-4bbb-8ccc-000000000071",type=type))
        if(sequential) wire.serverMessage(commandFrame(builder,"11111111-aaaa-4bbb-8ccc-000000000072",type=type))
        val diagnostics=events.filter {it.startsWith("列表读取观察：")}
        if(dry) {assertEquals(0,snapshots);assertEquals(0,attempts.get());assertTrue(diagnostics.isEmpty())}
        else if(stale!=0) {
            assertTrue(diagnostics.isEmpty());assertEquals(1,attempts.get());assertEquals(1,snapshots)
            assertTrue(wire.sent.none {it.contains("private-person")})
        } else {
            assertEquals(if(sequential) 2 else 1,snapshots)
            assertEquals(if(pause) 0 else if(sequential) 2 else 1,attempts.get())
            val state=if(pause) "暂停" else if(rejectCommit || failAfterRead) "失败" else "成功"
            val expected=mutableListOf("列表读取观察：$type；读取${if(pause) 0 else 1}次；停止信号：${if(pause) "尚未观察到停止信号（NOT_REACHED）" else "滚动未获接受（边界信号）（SCROLL_REJECTED）"}；本次执行：$state；列表完整性未知")
            if(sequential) expected.add("列表读取观察：$type；读取2次；停止信号：空区域（EMPTY_REGION）；本次执行：成功；列表完整性未知")
            assertEquals(expected,diagnostics)
            if(!pause) assertEquals(List(if(sequential) 2 else 1) {!rejectCommit && !failAfterRead},results)
        }
        assertTrue(wire.sent.none {it.contains("queryStopDiagnostics") || it.contains("停止信号") || it.contains("列表完整性")})
        if(!dry && !pause && !failAfterRead && stale==0) {
            assertEquals(if(rejectCommit) 0 else if(sequential) 2 else 1,wire.sent.count {it.contains(if(type==507) "\"socketType\":2" else "private-person")})
        }
        if(rejectCommit) {
            val receipt=wire.sent.single {it.contains("\"socketType\":3")}
            val bean=codec.beans(Json.parseToJsonElement(receipt).jsonObject["list"]!!).single()
            assertEquals(ExecutorErrorCodes.STEP_ERROR,bean.errorCode)
        }
        assertEquals(if(rejectCommit) 1 else 0,rejectedWrites)
        loop.stop();return diagnostics
    }
    @Test fun synthetic507UsesRealLoopAfterCommitAndDoesNotLeakDiagnosticOnWire() {exercise()}
    @Test fun synthetic502UsesRealLoopAndDoesNotLeakDiagnosticOnWire() {exercise(type=502)}
    @Test fun finalCommitFailureKeepsObservedSignalButReportsFailedAttempt() {exercise(rejectCommit=true)}

    /** 成功回执的 metaJson 携带 queryPagination v1：partial 恒 true + 停止原因 + 位置（观察页数）。 */
    private fun receiptMeta(type:Int):kotlinx.serialization.json.JsonObject {
        val wire=FakeTransport()
        val stored=InMemoryJournalStore()
        val events=mutableListOf<String>()
        lateinit var loop:DeviceSessionLoop
        fun executor(query:cn.worktool.open.feature.executor.query.QueryResultSink,
            structured:StructuredResultSink)=object:CommandExecutor {
            override val commandType=type
            override fun riskLevel(intent:CommandIntent)=RiskLevel.L0
            override fun buildPlan(intent:CommandIntent)=ExecutionPlan(type,RiskLevel.L0,"private-target","private-params",
                listOf(PlanStep("read","synthetic read") {
                    if(type==502) query.onQueryResult(502,cn.worktool.open.feature.executor.query.QueryResult.FriendList(listOf("private-person")))
                    else structured.onStructuredResult(type,buildJsonObject { put("nameList",kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("private-person")))) })
                    StepOutcome.Success
                },PlanStep("boundary","synthetic boundary") {StepOutcome.Success}),
                queryStopDiagnostics={ cn.worktool.open.feature.executor.runtime.QueryStopDiagnostics(
                    cn.worktool.open.feature.executor.runtime.QueryStopReason.SCROLL_REJECTED,1) })
        }
        loop=newLoop(wire,stored,ExecutorRegistry.of(executor(
            cn.worktool.open.feature.executor.query.QueryResultSink {_,_->error("unbound")},
            StructuredResultSink {_,_->error("unbound")})),
            cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager(),events,
            queryFactory={q,s->ExecutorRegistry.of(executor(q,s))})
        val builder=serverBuilder(now)
        loop.start();wire.serverMessage(helloAckText(builder))
        wire.serverMessage(commandFrame(builder,"11111111-aaaa-4bbb-8ccc-000000000081",type=type))
        val receipt=wire.sent.single {it.contains("\"socketType\":3")}
        val bean=codec.beans(Json.parseToJsonElement(receipt).jsonObject["list"]!!).single()
        return Json.parseToJsonElement(bean.metaJson ?: "{}").jsonObject
    }
    @Test fun success502ReceiptCarriesQueryPaginationPartialSemantics() {
        val meta=receiptMeta(502)
        val pagination=meta["queryPagination"]!!.jsonObject
        assertEquals(JsonPrimitive(1),pagination["version"])
        assertEquals(JsonPrimitive(true),pagination["partial"])
        assertEquals(JsonPrimitive("SCROLL_REJECTED"),pagination["stopReason"])
        assertEquals(JsonPrimitive(1),pagination["observedPages"])
    }
    @Test fun success507ReceiptCarriesQueryPaginationPartialSemantics() {
        val meta=receiptMeta(507)
        val pagination=meta["queryPagination"]!!.jsonObject
        assertEquals(JsonPrimitive(1),pagination["version"])
        assertEquals(JsonPrimitive(true),pagination["partial"])
        assertEquals(JsonPrimitive("SCROLL_REJECTED"),pagination["stopReason"])
        assertEquals(JsonPrimitive(1),pagination["observedPages"])
    }
    @Test fun nonPaginatedTypeReceiptHasNoQueryPagination() {
        val meta=receiptMeta(503)
        assertTrue("非分页查询指令不携带 queryPagination",!meta.containsKey("queryPagination"))
    }
    @Test fun observerFailureDoesNotChangeSuccessOrRepeatAdmission() {exercise(throwObserver=true)}
    @Test fun observerFailureDoesNotReplaceCommitFailureOrRepeatAdmission() {exercise(rejectCommit=true,throwObserver=true)}
    @Test fun laterExecutionFailureIsNotMisreportedAsNormalStop() {exercise(failAfterRead=true)}
    @Test fun dryRunDoesNotSampleOrEmitObservedData() {exercise(dry=true)}
    @Test fun pausedBeforeStartReportsZeroReadsAndNotReached() {exercise(pause=true)}
    @Test fun stoppedAttemptDoesNotAppendDiagnosticToRecentEvents() {exercise(stale=1)}
    @Test fun restartedConnectionDoesNotAppendOldAttemptDiagnostic() {exercise(stale=2)}
    @Test fun consecutiveSameTypeAttemptsHaveSeparateFinalObservations() {exercise(sequential=true)}
}
