package cn.worktool.open.app

import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.crypto.*
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.pair.*
import cn.worktool.open.core.protocol.reliable.*
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.transport.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Actual Kotlin client and execution loop to actual Go/SQLite. Only journal/UI are synthetic. */
class ReliableUnionLoopbackTest {
    private val configFile = File(requireNotNull(System.getenv("RELIABLE_UNION_CONFIG")))
    private val config = Json.parseToJsonElement(configFile.readText()).jsonObject
    private val base = config.getValue("baseUrl").jsonPrimitive.content
    private val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
    @After fun closeHttp() { http.dispatcher.executorService.shutdown();http.connectionPool.evictAll() }
    private val evidence = File(configFile.parentFile, "kotlin-evidence.jsonl")
    private fun record(name: String, value: JsonElement) = synchronized(evidence) {
        evidence.appendText(buildJsonObject { put("name", name); put("value", value) }.toString()+"\n")
    }
    private fun control(path: String, body: JsonObject? = null): JsonObject {
        check(java.net.URI(base).host=="127.0.0.1")
        val builder = Request.Builder().url(base+"/__test/"+path).header("X-Synthetic-Control",config.getValue("controlKey").jsonPrimitive.content)
        if(body!=null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(builder.build()).execute().use {
            val text=it.body!!.string(); record("http:$path:${it.code}",JsonPrimitive(text))
            check(it.isSuccessful) { "HTTP ${it.code}: $text" };Json.parseToJsonElement(text).jsonObject
        }
    }
    private fun rows(state:JsonObject,key:String)=state.getValue(key).jsonArray.map { it.jsonObject }
    private fun inbox(state:JsonObject,id:String)=rows(state,"inbox").single { it.getValue("logical_event_id").jsonPrimitive.content==id }
    private fun await(label: String, predicate: () -> Boolean) {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
        while(System.nanoTime()<deadline) { if(predicate()) return; Thread.sleep(20) }
        fail("Timeout: $label; state=${control("state")}")
    }
    private class Tasks: Scheduler, AutoCloseable {
        private val executor=Executors.newSingleThreadScheduledExecutor()
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable {
            val f=executor.schedule({task()},delayMillis,TimeUnit.MILLISECONDS)
            return object:Cancellable { override fun cancel() { f.cancel(false) } }
        }
        override fun close() { executor.shutdownNow(); executor.awaitTermination(5,TimeUnit.SECONDS) }
    }
    /** Synchronized test double, no claim of Android persistence or at-rest encryption. */
    private class Store(override val scope: ReliableScope): ReliableJournal {
        private val out=linkedMapOf<String,OutRecord>()
        private val cmd=linkedMapOf<String,DurableCommand>()
        val proofs=CopyOnWriteArrayList<JsonObject>()
        val immutableAdmissionHits=ConcurrentHashMap<String,AtomicInteger>()
        @Volatile var withholdResultAcks=false
        @Synchronized fun all()=out.values.toList()
        @Synchronized override fun append(event: LogicalEvent): Boolean {
            out[event.id]?.let { check(it.event.canonical==event.canonical); return true }
            if(out.size+cmd.size>=256)return false
            out[event.id]=OutRecord(event,OutState.PENDING,0,0);return true
        }
        @Synchronized override fun get(id:String)=out[id]
        @Synchronized override fun resultForCommand(commandId:String)=out.values.firstOrNull { it.event.commandId==commandId && it.event.body["purpose"]==JsonPrimitive("result") }?.event
        @Synchronized override fun due(now:Long,limit:Int)=out.values.filter { it.state in setOf(OutState.PENDING,OutState.WAIT_ACK) && it.nextAt<=now }.take(limit)
        @Synchronized override fun attempted(id:String,now:Long):Boolean {
            val r=out[id]?:return false
            if(r.state !in setOf(OutState.PENDING,OutState.WAIT_ACK))return false
            out[id]=r.copy(state=OutState.WAIT_ACK,attempts=r.attempts+1,nextAt=now+1000);return true
        }
        @Synchronized override fun confirm(id:String,ack:JsonObject):Boolean {
            val r=out[id]?:return false
            check(r.event.ackMatches(ack)) { "Go ACK binding mismatch" }
            if(withholdResultAcks && r.event.body["purpose"]==JsonPrimitive("result"))return false
            out[id]=r.copy(state=OutState.CONFIRMED); proofs+=ack;return true
        }
        @Synchronized override fun command(id:String)=cmd[id]
        @Synchronized override fun admit(command:DurableCommand):DurableCommand {
            cmd[command.id]?.let { check(it.canonical==command.canonical);immutableAdmissionHits.computeIfAbsent(command.id) { AtomicInteger() }.incrementAndGet();return it }
            check(out.size+cmd.size<256);cmd[command.id]=command;return command
        }
        @Synchronized override fun claim(id:String):Boolean {
            val c=cmd[id]?:return false;if(c.state !in setOf(CommandState.ADMITTED,CommandState.DEFERRED))return false
            cmd[id]=c.copy(state=CommandState.STARTED);return true
        }
        @Synchronized override fun unknown(id:String) { cmd[id]=cmd.getValue(id).copy(state=CommandState.UNKNOWN) }
        @Synchronized override fun complete(id:String,result:LogicalEvent):Boolean {
            check(cmd.getValue(id).state==CommandState.STARTED);check(append(result));cmd[id]=cmd.getValue(id).copy(state=CommandState.COMPLETED,resultId=result.id);return true
        }
        @Synchronized override fun holdResultRaw(id:String,payload:JsonArray,reason:String) { unknown(id) }
        @Synchronized override fun commands(limit:Int)=cmd.values.take(limit)
        @Synchronized override fun recoverStarted() { cmd.keys.toList().forEach { if(cmd[it]!!.state==CommandState.STARTED) unknown(it) } }
        override fun close() {}
    }
    private class Driver: UiDriver {
        override fun currentRoot():cn.worktool.open.core.accessibility.tree.UiNode?=null
        override fun click(node:cn.worktool.open.core.accessibility.tree.UiNode)=true
        override fun inputText(node:cn.worktool.open.core.accessibility.tree.UiNode,text:String)=true
        override fun scroll(node:cn.worktool.open.core.accessibility.tree.UiNode,direction:cn.worktool.open.core.accessibility.tree.ScrollDirection)=true
        override fun goBack()=true
        override fun sleep(ms:Long) {}
        override fun nowMillis()=System.currentTimeMillis()
    }
    private class CountingExecutor(val effects:AtomicInteger):CommandExecutor {
        override val commandType=203
        override fun riskLevel(intent:CommandIntent)=cn.worktool.open.feature.executor.risk.RiskLevel.L1
        override fun buildPlan(intent:CommandIntent)=ExecutionPlan(commandType,riskLevel(intent),"synthetic room","synthetic",listOf(
            PlanStep("synthetic-effect","increment synthetic counter") { effects.incrementAndGet();StepOutcome.success() }))
    }
    private inner class RecordingTransport:WsTransport.Factory {
        val sent=CopyOnWriteArrayList<JsonObject>()
        val connectionFrames=CopyOnWriteArrayList<Pair<Int,JsonObject>>()
        val connections=AtomicInteger()
        @Volatile var onDrop:(()->Unit)?=null
        val deliveredCommands=CopyOnWriteArrayList<String>()
        val urls=CopyOnWriteArrayList<String>()
        val droppedFrames=CopyOnWriteArrayList<JsonObject>()
        val helloAcks=AtomicInteger()
        val dropped=AtomicInteger()
        val dropNext=AtomicBoolean(false)
        override fun create():WsTransport {
            val connection=connections.incrementAndGet()
            val actual=OkHttpWsTransport(http)
            return object:WsTransport {
                override fun connect(url:String,listener:TransportListener) {
                    record("connect",JsonPrimitive(url))
                    urls+=url
                    actual.connect(url,object:TransportListener {
                        override fun onOpen()=listener.onOpen()
                        override fun onMessage(text:String) {
                            record("received",JsonPrimitive(text))
                            if(dropNext.compareAndSet(true,false)) { droppedFrames+=Json.parseToJsonElement(text).jsonObject;record("dropped_actual_frame",JsonPrimitive(text));onDrop?.invoke();dropped.incrementAndGet();return }
                            listener.onMessage(text)
                            val frame=Json.parseToJsonElement(text).jsonObject
                            if(frame["type"]==JsonPrimitive("hello_ack"))helloAcks.incrementAndGet()
                            if(frame["socketType"]==JsonPrimitive(2)) frame["meta"]?.jsonObject?.get("commandId")?.jsonPrimitive?.content?.let { deliveredCommands+=it }
                        }
                        override fun onClosed(code:Int,reason:String)=listener.onClosed(code,reason)
                        override fun onFailure(t:Throwable?)=listener.onFailure(t)
                    })
                }
                override fun send(text:String):Boolean {
                    val o=Json.parseToJsonElement(text).jsonObject;sent+=o;connectionFrames+=connection to o
                    record("sent",buildJsonObject { put("connection",connection);put("frame",o) });return actual.send(text)
                }
                override fun close(code:Int,reason:String)=actual.close(code,reason)
            }
        }
    }
    @Test fun actualKotlinGoDurableAdmissionAndSessionResultRecovery() {
        assertTrue(java.net.ProxySelector.getDefault().select(java.net.URI(base)).all { it.type()==java.net.Proxy.Type.DIRECT })
        val ed=Ed25519.generateKeyPair();val x=X25519.generateKeyPair()
        val pair=PairingClient(base,http).pair(PairRequest(config.getValue("pairingCode").jsonPrimitive.content,
            config.getValue("deviceId").jsonPrimitive.content,"synthetic union",
            Hex.encode(Ed25519.publicRaw(ed.public)),Hex.encode(X25519.publicRaw(x.public))))
        val crypto=SessionCrypto.derive(x.private,Hex.decode(pair.serverX25519PublicKeyHex),pair.sessionId)
        val credentials=DeviceCredentials(pair.deviceId,pair.deviceTokenHex,pair.tokenVersion,sessionId=pair.sessionId,wsPath=pair.wsPath)
        if(!config.getValue("reliableEnabled").jsonPrimitive.boolean) { validateLegacy(credentials,crypto);return }
        val store=Store(ReliableScope(config.getValue("scope").jsonPrimitive.content,pair.deviceId,
            config.getValue("pairingIncarnation").jsonPrimitive.content,pair.tokenVersion))
        val mode=ReliableMode(store);val tasks=Tasks();val wire=RecordingTransport();val effects=AtomicInteger()
        val loop=DeviceSessionLoop(credentials,base,crypto,InMemoryJournalStore(),tasks,System::currentTimeMillis,
            ExecutorRegistry.of(CountingExecutor(effects)),{Driver()},NeverPausedPauseManager(),
            transportFactory=wire,reliableMode=mode,onEvent={ record("loop",JsonPrimitive(it)) })
        try {
            loop.start();await("authenticated reliable ready") { mode.canSend() }
            assertTrue(loop.sendReportBeans(listOf(WeworkMessageBean(101,extras=mapOf("receivedContent" to JsonPrimitive("synthetic report"))))))
            await("real report durable ACK") { store.all().singleOrNull()?.state==OutState.CONFIRMED }
            val report=store.all().single();assertTrue(report.event.ackMatches(store.proofs.single()))
            val before=control("state");record("ack_before_business",before)
            assertEquals(false,before["callbackWorkerPresent"]!!.jsonPrimitive.boolean)
            assertEquals("",before["globalCallbackURL"]!!.jsonPrimitive.content)
            assertEquals(0,before["callbackBindings"]!!.jsonArray.size)
            assertTrue(before["listenAddress"]!!.jsonPrimitive.content.startsWith("127.0.0.1:"))
            assertEquals("PENDING",inbox(before,report.event.id)["state"]!!.jsonPrimitive.content)
            assertEquals(0,rows(before,"outbox").size)
            val processed=control("process",buildJsonObject { put("limit",16) });record("report_processed",processed)
            assertEquals("",processed["error"]!!.jsonPrimitive.content)
            assertEquals("DONE",inbox(control("state"),report.event.id)["state"]!!.jsonPrimitive.content)
            // Actual unsupported producer refuses BEFORE journal append or socket admission.
            val count=store.all().size
            assertFalse(loop.sendReportBeans(listOf(WeworkMessageBean(999))))
            assertEquals(count,store.all().size)
            // Invalid producer holds this runtime; use fresh runtime only after preserving the evidence.
            record("unsupported_producer_hold",JsonPrimitive(mode.heldReason))
        } finally { loop.stop();tasks.close() }
        // New runtime over the same synthetic journal, real HTTP session creation and new X25519.
        val tasks2=Tasks();val mode2=ReliableMode(store);val wire2=RecordingTransport()
        val loop2=DeviceSessionLoop(credentials.copy(wsPath=null),base,crypto,InMemoryJournalStore(),tasks2,System::currentTimeMillis,
            ExecutorRegistry.of(CountingExecutor(effects)),{Driver()},NeverPausedPauseManager(),transportFactory=wire2,
            reliableMode=mode2,onEvent={record("loop2",JsonPrimitive(it))})
        try {
            loop2.start();await("second authenticated ready") { mode2.canSend() }
            wire2.onDrop={loop2.stop()}
            wire2.dropNext.set(true)
            assertTrue(loop2.sendReportBeans(listOf(WeworkMessageBean(101,extras=mapOf("receivedContent" to JsonPrimitive("lost ACK synthetic report"))))))
            await("drop actual report ACK") { wire2.dropped.get()==1 }
            val dropped=wire2.droppedFrames.single()
            assertEquals(JsonPrimitive(3),dropped["socketType"])
            assertEquals(JsonPrimitive(""),dropped["meta"]!!.jsonObject["commandId"])
            val pending=store.all().last();assertEquals(OutState.WAIT_ACK,pending.state)
            loop2.stop();assertEquals(OutState.WAIT_ACK,store.get(pending.event.id)!!.state)
            val beforeReconnect=wire2.connectionFrames.filter { it.second["encryptType"]==JsonPrimitive(2) && it.second["socketType"]==JsonPrimitive(2) }
            assertEquals(1,beforeReconnect.size)
            loop2.start();await("replacement connection ready") { mode2.canSend() }
            await("same logical event ACK after replacement") { store.get(pending.event.id)?.state==OutState.CONFIRMED }
            assertEquals(2,wire2.urls.size);assertNotEquals(wire2.urls[0],wire2.urls[1])
            assertEquals(pending.event.canonical,store.get(pending.event.id)!!.event.canonical)
            assertTrue(store.get(pending.event.id)!!.attempts>=2)
            val attempts=wire2.connectionFrames.filter { it.second["encryptType"]==JsonPrimitive(2) && it.second["socketType"]==JsonPrimitive(2) }
            val oldAttempt=beforeReconnect.single()
            val newAttempt=attempts.first { it.first!=oldAttempt.first }
            val a=oldAttempt.second;val b=newAttempt.second
            assertEquals(2,newAttempt.first)
            assertNotEquals(a["meta"]!!.jsonObject["eventId"],b["meta"]!!.jsonObject["eventId"])
            assertNotEquals(a["meta"]!!.jsonObject["nonce"],b["meta"]!!.jsonObject["nonce"])
            assertNotEquals(a["encryptedList"],b["encryptedList"])
            record("fresh_attempts_after_connection_replacement",JsonArray(listOf(a,b)))
            control("process",buildJsonObject { put("limit",16) })
            store.withholdResultAcks=true
            val dispatched=control("command",buildJsonObject { put("type",203);put("payload",buildJsonObject { put("type",203);put("roomType",1);put("targetRoom","synthetic room");put("receivedContent","synthetic command") }) })
            val id=dispatched.getValue("commandId").jsonPrimitive.content
            await("real DeviceSessionLoop persisted result") { store.resultForCommand(id)!=null }
            assertEquals(1,effects.get());val result=store.resultForCommand(id)!!
            await("real result durable server inbox") { rows(control("state"),"inbox").any { it["logical_event_id"]!!.jsonPrimitive.content==result.id } }
            val preResult=control("state");record("result_ingested_before_business_local_ack_withheld",preResult)
            assertEquals("PENDING",inbox(preResult,result.id)["state"]!!.jsonPrimitive.content)
            assertEquals(0,rows(preResult,"results").size)
            val beforeOutbox=rows(preResult,"outbox").size
            val admissionsBefore=store.immutableAdmissionHits[id]?.get()?:0
            assertEquals("",control("redeliver",buildJsonObject { put("commandId",id) })["error"]!!.jsonPrimitive.content)
            await("duplicate command exact canonical identity reached actual admission") { (store.immutableAdmissionHits[id]?.get()?:0)>admissionsBefore }
            assertEquals(1,effects.get());assertEquals(result.id,store.resultForCommand(id)!!.id)
            store.withholdResultAcks=false
            await("persisted result resend ACK") { store.get(result.id)?.state==OutState.CONFIRMED }
            val resultAttempts=wire2.sent.filter { it["meta"]?.jsonObject?.get("commandId")==JsonPrimitive(id) && it["socketType"]==JsonPrimitive(3) }
            assertTrue(resultAttempts.size>=2)
            val resultA=resultAttempts.first();val resultB=resultAttempts.last()
            assertNotEquals(resultA["meta"]!!.jsonObject["eventId"],resultB["meta"]!!.jsonObject["eventId"])
            assertTrue(resultB["meta"]!!.jsonObject["seq"]!!.jsonPrimitive.long>resultA["meta"]!!.jsonObject["seq"]!!.jsonPrimitive.long)
            assertNotEquals(resultA["encryptedList"],resultB["encryptedList"])
            record("same_session_result_fresh_attempt_seq_ciphertext",JsonArray(resultAttempts))
            control("fault",buildJsonObject { put("enabled",true) })
            val fault=control("process",buildJsonObject { put("limit",16) });record("fault_processing_result",fault)
            assertTrue(fault["error"]!!.jsonPrimitive.content.isNotEmpty())
            assertEquals(1,fault["processed"]!!.jsonPrimitive.int)
            val failed=control("state");record("pending_after_transaction_failure",failed)
            assertEquals("PENDING",inbox(failed,result.id)["state"]!!.jsonPrimitive.content)
            assertTrue(inbox(failed,result.id)["attempts"]!!.jsonPrimitive.content.toInt()>=1)
            assertEquals(0,rows(failed,"results").size)
            assertEquals(beforeOutbox,rows(failed,"outbox").size)
            assertEquals(rows(preResult,"commands"),rows(failed,"commands"))
            assertEquals(rows(preResult,"audit"),rows(failed,"audit"))
            control("fault",buildJsonObject { put("enabled",false) })
            await("pending result transaction recovery") {
                control("process",buildJsonObject { put("limit",16) })
                inbox(control("state"),result.id)["state"]!!.jsonPrimitive.content=="DONE"
            }
            val done=control("state");record("recovered_result",done)
            assertEquals(1,rows(done,"results").size)
            assertEquals(beforeOutbox+1,rows(done,"outbox").size)
            assertEquals(1,rows(done,"outbox").count { it["commandId"]==JsonPrimitive(id) && it["kind"]==JsonPrimitive("exec_result") })
            assertEquals("succeeded",rows(done,"commands").single { it["commandId"]==JsonPrimitive(id) }["state"]!!.jsonPrimitive.content)
            control("process",buildJsonObject { put("limit",16) })
            val again=control("state");record("idempotent_reprocessing",again)
            assertEquals(rows(done,"outbox"),rows(again,"outbox"))
            assertEquals(rows(done,"results"),rows(again,"results"))
            assertEquals(1,effects.get())
            record("summary",buildJsonObject { put("effects",effects.get());put("outgoing",store.all().size);put("proofs",store.proofs.size);put("resultLogicalId",result.id);put("resultCommandId",id);put("androidPersistence","synthetic synchronized memory journal only") })
        } finally {
            loop2.stop();tasks2.close();http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()
        }
    }
    private fun validateLegacy(credentials:DeviceCredentials,crypto:SessionCrypto) {
        val scheduler=Tasks();val wire=RecordingTransport();val hello=AtomicBoolean(false)
        val client=ProtocolClient.V2Session(credentials,base,crypto,null,scheduler,System::currentTimeMillis,
            ProtocolClient.Capabilities("synthetic-union",2,listOf(203)),onCommand={_,_,_->},onRejected={error("Legacy frame rejected: $it")},
            onHelloAck={hello.set(true)},httpClient=http,transportFactory=wire)
        try {
            client.start();await("legacy default hello") { hello.get() }
            val greeting=wire.sent.single { it["type"]==JsonPrimitive("hello") }
            assertFalse(greeting["capabilities"]!!.jsonObject.containsKey("reliableIngest"))
            assertTrue(client.sendReport(WeworkMessageBean(101,extras=mapOf("receivedContent" to JsonPrimitive("legacy synthetic report"))),encrypt=true))
            await("legacy report processed without new mode") { rows(control("state"),"outbox").isNotEmpty() }
            val state=control("state");assertFalse(state["reliableEnabled"]!!.jsonPrimitive.boolean);assertFalse(state.containsKey("inbox"));record("legacy_default_compatible",state)
        } finally { client.stop();scheduler.close() }
        val store=Store(ReliableScope(config["scope"]!!.jsonPrimitive.content,credentials.deviceId,config["pairingIncarnation"]!!.jsonPrimitive.content,credentials.tokenVersion))
        val mode=ReliableMode(store);val scheduler2=Tasks();val wire2=RecordingTransport()
        val enabled=ProtocolClient.V2Session(credentials.copy(wsPath=null),base,crypto,null,scheduler2,System::currentTimeMillis,
            ProtocolClient.Capabilities("synthetic-union",2,listOf(203)),onCommand={_,_,_->},onRejected={error("Unsupported server rejected: $it")},
            httpClient=http,transportFactory=wire2,reliableMode=mode)
        try {
            enabled.start();await("legacy hello must not upgrade reliable mode") { wire2.helloAcks.get()==1 }
            assertFalse(mode.canSend())
            assertTrue(enabled.sendReport(WeworkMessageBean(101,extras=mapOf("receivedContent" to JsonPrimitive("held synthetic report")))))
            assertEquals(OutState.PENDING,store.all().single().state)
            assertTrue(wire2.sent.none { it["socketType"]==JsonPrimitive(2) })
            assertFalse(mode.canSend());record("unsupported_server_holds_new_mode",JsonPrimitive(mode.heldReason))
        } finally { enabled.stop();scheduler2.close() }
    }
}
