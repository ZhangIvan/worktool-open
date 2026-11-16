package cn.worktool.open.core.protocol.reliable

import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.crypto.*
import cn.worktool.open.core.protocol.canonical.Jcs
import cn.worktool.open.core.protocol.session.*
import cn.worktool.open.core.protocol.transport.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Actual ProtocolClient/FrameBuilder/FrameVerifier with synthetic collaborators. NOT SQLite durability evidence. */
class ReliableSessionTest {
    private val token=ByteArray(32) { 7 }
    private val scope=ReliableScope("synthetic-review","synthetic-device","11111111-1111-4111-8111-111111111111",1)
    private val now=1794009600000L
    private val codec=EnvelopeCodec(allowReliableWrappers=true)
    private val crypto=SessionCrypto.fromSharedSecret(ByteArray(32) { 9 },"synthetic-session")
    private class Wire : WsTransport {
        lateinit var listener: TransportListener
        val sent=mutableListOf<String>()
        override fun connect(url: String,listener: TransportListener) { this.listener=listener;listener.onOpen() }
        override fun send(text: String): Boolean { sent+=text;return true }
        override fun close(code: Int,reason: String) {}
    }
    private class Store(override val scope: ReliableScope): ReliableJournal {
        var commandRecord: DurableCommand?=null;var heldPayload: JsonArray?=null
        val rows=linkedMapOf<String,OutRecord>();var capacity=256;var fail=false
        override fun append(event: LogicalEvent): Boolean { check(!fail);if(rows.size>=capacity)return false;rows[event.id]=OutRecord(event,OutState.PENDING,0,0);return true }
        override fun get(id: String)=rows[id]
        override fun resultForCommand(commandId: String)=rows.values.map { it.event }.firstOrNull { it.commandId==commandId && it.body["purpose"]==JsonPrimitive("result") }
        override fun due(now: Long,limit: Int)=rows.values.filter { it.state in setOf(OutState.PENDING,OutState.WAIT_ACK) && it.nextAt<=now }.take(limit)
        override fun attempted(id: String,now: Long): Boolean { val r=rows[id]?:return false;if(r.state !in setOf(OutState.PENDING,OutState.WAIT_ACK)||r.nextAt>now)return false;rows[id]=r.copy(state=OutState.WAIT_ACK,attempts=r.attempts+1,nextAt=now+1000);return true }
        override fun confirm(id: String,ack: JsonObject): Boolean { val r=rows[id]?:return false;if(!r.event.ackMatches(ack)||r.state !in setOf(OutState.WAIT_ACK,OutState.CONFIRMED))return false;rows[id]=r.copy(state=OutState.CONFIRMED);return true }
        override fun command(id: String): DurableCommand?=commandRecord?.takeIf { it.id==id }
        override fun admit(command: DurableCommand)=error("unused")
        override fun claim(id: String)=false
        override fun unknown(id: String) { error("unused") }
        override fun complete(id: String,result: LogicalEvent)=false
        override fun holdResultRaw(id: String,payload: JsonArray,reason: String) { heldPayload=payload;commandRecord=commandRecord?.copy(state=CommandState.UNKNOWN) }
        override fun commands(limit: Int)=emptyList<DurableCommand>()
        override fun recoverStarted() {}
        override fun close() {}
    }
    private fun meta(command: String,id: String,seq: Long,digest: String): FrameMeta {
        val nonce=UUID.randomUUID().toString().replace("-","")
        return FrameMeta(2,now,nonce,FrameAuth.hmacHex(token,command,id,seq,now,nonce,digest),seq,id,command,1)
    }
    private fun helloAck(): String=buildJsonObject {
        put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1);put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
        put("meta",codec.metaElement(meta("",UUID.randomUUID().toString(),1,FrameAuth.payloadDigestOfList(null))))
    }.toString()
    private fun signed(body: JsonObject,seq: Long): String {
        val payload=JsonArray(listOf(body));val command=body["commandId"]?.jsonPrimitive?.content?:""
        return codec.encodeV2(V2Frame(3,"2026-11-07#00:00:00#77777777-7777-4777-8777-777777777777",meta(command,UUID.randomUUID().toString(),seq,FrameAuth.payloadDigestOfList(payload)),
            apiSend=1,listPresent=true,reliableRawList=payload))
    }
    private fun ready(hello: String)=JsonObject(scope.fields()+mapOf("kind" to JsonPrimitive("reliable_ready"),"helloEventId" to JsonPrimitive(hello)))
    private fun ack(event: LogicalEvent)=JsonObject(event.body.filterKeys { it !in setOf("kind","payload") }+mapOf("kind" to JsonPrimitive("reliable_ack"),"disposition" to JsonPrimitive("DURABLE_INGESTED")))
    private fun session(store: Store,wire: Wire,clock: ()->Long={now},scheduler: Scheduler=ManualScheduler(),cryptoArg: SessionCrypto?=crypto)=ProtocolClient.V2Session(
        DeviceCredentials(scope.deviceId,Hex.encode(token),1,wsPath="/synthetic"),"https://example.invalid",cryptoArg,null,scheduler,clock,
        ProtocolClient.Capabilities("synthetic",commands=listOf(203)),onCommand={_,_,_->error("Unexpected command")},onRejected={},
        transportFactory=object: WsTransport.Factory { override fun create(): WsTransport=wire },reliableMode=ReliableMode(store))

    @Test fun captureCannotBeEnqueuedInReliableMode() {
        val store = Store(scope)
        val wire = Wire()
        val session = session(store, wire)
        session.start()
        val capture = WeworkMessageBean(101, extras = mapOf("messageList" to JsonArray(emptyList())))
        assertFalse(session.sendReport(WeworkMessageBean(301), capture))
        assertFalse(session.sendExecResult("synthetic", capture))
        assertTrue(store.rows.isEmpty())
        assertEquals(1, wire.sent.size)
        assertTrue(session.sendReport(WeworkMessageBean(101)))
        assertEquals(1, store.rows.size)
        session.stop()
    }

    @Test fun helloAndLegacyReceiptDoNotReleaseOrConfirm() {
        val store=Store(scope);val wire=Wire();val session=session(store,wire);session.start()
        assertTrue(session.sendReport(WeworkMessageBean(101)))
        assertEquals(1,wire.sent.size);assertEquals(OutState.PENDING,store.rows.values.single().state)
        wire.listener.onMessage(helloAck());assertEquals(1,wire.sent.size)
        wire.listener.onMessage(signed(ready("wrong-current-hello"),2));assertEquals(1,wire.sent.size)
        session.stop()
    }
    @Test fun acceptedTransportWaitsForExactAuthenticatedAckAndFreshRetry() {
        val store=Store(scope);val wire=Wire();var clock=now;val session=session(store,wire,{clock});session.start()
        assertTrue(session.sendExecResult("33333333-3333-4333-8333-333333333333",WeworkMessageBean(203,errorCode=0)))
        val hello=(codec.decode(wire.sent.first()) as WireMessage.Control).control.meta.eventId
        wire.listener.onMessage(helloAck());wire.listener.onMessage(signed(ready(hello),2))
        assertEquals(2,wire.sent.size);val event=store.rows.values.single().event
        assertEquals(OutState.WAIT_ACK,store.get(event.id)!!.state)
        assertTrue(session.resendExecResult(event.commandId));assertEquals(event.id,session.lastResultEventId(event.commandId))
        assertTrue(session.sendExecResult(event.commandId,WeworkMessageBean(203,errorCode=0)));assertEquals(1,store.rows.size)
        val first=(codec.decode(wire.sent.last()) as WireMessage.V2).frame
        assertEquals(2,first.encryptType);assertEquals(JsonArray(listOf(event.body)),crypto.decryptList(first.encryptedList!!,first.meta.seq,first.meta.eventId,first.meta.ts))
        clock+=1001;session.flushReliable();val second=(codec.decode(wire.sent.last()) as WireMessage.V2).frame
        assertNotEquals(first.meta.eventId,second.meta.eventId);assertNotEquals(first.encryptedList,second.encryptedList)
        assertEquals(JsonArray(listOf(event.body)),crypto.decryptList(second.encryptedList!!,second.meta.seq,second.meta.eventId,second.meta.ts))
        wire.listener.onMessage(signed(JsonObject(ack(event)+("createdAt" to JsonPrimitive(now+1))),3))
        assertEquals(OutState.WAIT_ACK,store.get(event.id)!!.state)
        wire.listener.onMessage(signed(ack(event),4));assertEquals(OutState.CONFIRMED,store.get(event.id)!!.state)
        wire.listener.onMessage(signed(ack(event),5));assertEquals(OutState.CONFIRMED,store.get(event.id)!!.state)
        val count=wire.sent.size;session.stop();clock+=100000;session.flushReliable();assertEquals(count,wire.sent.size)
        assertFalse(session.sendReport(WeworkMessageBean(101)))
    }
    @Test fun capacityAndStorageFailureReturnNotAdmittedWithoutDiscardingOldRows() {
        val store=Store(scope);store.capacity=1;val wire=Wire();val session=session(store,wire);session.start()
        assertTrue(session.sendReport(WeworkMessageBean(101)));val id=store.rows.keys.single()
        assertFalse(session.sendReport(WeworkMessageBean(101)));assertEquals(id,store.rows.keys.single())
        store.fail=true;assertFalse(session.sendReport(WeworkMessageBean(101)));assertNotNull(session.reliableMode!!.heldReason)
        session.stop()
    }
    @Test fun absentCryptoDoesNotDowngrade() {
        val store=Store(scope);val wire=Wire();val session=session(store,wire,cryptoArg=null);session.start()
        session.sendReport(WeworkMessageBean(101));val hello=(codec.decode(wire.sent.first()) as WireMessage.Control).control.meta.eventId
        wire.listener.onMessage(helloAck());wire.listener.onMessage(signed(ready(hello),2));assertEquals(1,wire.sent.size)
        assertNotNull(session.reliableMode!!.heldReason);session.stop()
    }
    @Test fun sharedFixtureUsesActualCanonicalDigestCryptoAndExactAckBinding() {
        val fixture=Json.parseToJsonElement(javaClass.getResource("/shared-fixture-v1.json")!!.readText()).jsonObject
        val event=LogicalEvent(fixture.getValue("event").jsonObject)
        assertEquals(fixture.getValue("canonicalPayload").jsonPrimitive.content,Jcs.canonicalize(event.body.getValue("payload")))
        assertEquals(event.body.getValue("payloadDigest").jsonPrimitive.content,Digests.sha256Hex(Jcs.canonicalize(event.body.getValue("payload")).toByteArray()))
        val proof=fixture.getValue("ack").jsonObject;assertTrue(event.ackMatches(proof))
        proof.keys.forEach { key -> assertFalse("Missing $key must not confirm",event.ackMatches(JsonObject(proof-key))) }
        fixture.getValue("attempts").jsonArray.forEach { attempt -> val a=attempt.jsonObject;val id=a.getValue("eventId").jsonPrimitive.content
            assertEquals(a.getValue("nonceHex").jsonPrimitive.content,Hex.encode(SessionCrypto.gcmNonce(id)))
            assertEquals(a.getValue("aad").jsonPrimitive.content,SessionCrypto.aad(a.getValue("seq").jsonPrimitive.long,id,a.getValue("ts").jsonPrimitive.long).toString(Charsets.UTF_8)) }
    }
    @Test fun independentCryptoVectorsAndNegativeAckMatrix() {
        val fixture=Json.parseToJsonElement(javaClass.getResource("/shared-crypto-v1.json")!!.readText()).jsonObject
        fixture.getValue("vectors").jsonArray.forEach { vector ->
            val v=vector.jsonObject
            val constructor=SessionCrypto::class.java.getDeclaredConstructor(ByteArray::class.java).apply { isAccessible=true }
            val actual=constructor.newInstance(Hex.decode(v.getValue("syntheticKeyHex").jsonPrimitive.content))
            val encrypted=v.getValue("ciphertextHex").jsonPrimitive.content;val id=v.getValue("eventId").jsonPrimitive.content
            val seq=v.getValue("seq").jsonPrimitive.long;val ts=v.getValue("ts").jsonPrimitive.long
            assertEquals(fixture.getValue("canonicalPlaintext").jsonPrimitive.content,Jcs.canonicalize(actual.decryptList(encrypted,seq,id,ts,true)))
            assertThrows(Exception::class.java) { actual.decryptList(encrypted,seq+1,id,ts,true) }
            assertThrows(Exception::class.java) { crypto.decryptList(encrypted,seq,id,ts,true) }
        }
        val negative=Json.parseToJsonElement(javaClass.getResource("/shared-negative-acks-v1.json")!!.readText()).jsonArray
        val original=Json.parseToJsonElement(javaClass.getResource("/shared-fixture-v1.json")!!.readText()).jsonObject
        val event=LogicalEvent(original.getValue("event").jsonObject)
        negative.forEach { assertFalse(event.ackMatches(it.jsonObject.getValue("ack").jsonObject)) }
    }
    @Test fun strictJsonRejectsAmbiguityAndNonInteroperableNumbers() {
        listOf("{\"a\":1,\"a\":2}","[1.0]","[1e2]","[9007199254740992]","[\"\\uFFFD\"]","[\"\\uD800\"]").forEach {
            assertThrows(Exception::class.java) { ReliableJson.parse(it) }
        }
        ReliableJson.parse("{\"a\":[-9007199254740991,0,true,null,\"ok\"]}")
    }
    @Test fun strictTransportFencesOldCallbacksAndChecksFinalGeneratedPermit() {
        val first=Wire();val second=Wire();var creates=0;var received=0;val scheduler=ManualScheduler()
        val transport=ReconnectingWsClient(object: WsTransport.Factory { override fun create(): WsTransport=if(creates++==0)first else second },
            {"https://example.invalid"},onServerMessage={received++},heartbeatIntervalMillis=15000,backoff=BackoffPolicy.v2(),scheduler=scheduler,clock={now},strictSendLock=Any())
        transport.start();val old=first.listener;transport.stop();transport.start()
        old.onMessage("stale");old.onClosed(1000,"stale");assertEquals(0,received)
        second.listener.onMessage("current");assertEquals(1,received)
        assertFalse(transport.sendGenerated { transport.stop();"must-not-write" })
        assertTrue(second.sent.isEmpty());assertFalse(transport.sendGenerated { error("must-not-build") })
    }
    @Test fun stoppingInsideConnectionPreparationCannotInstallStaleTransport() {
        val wire=Wire();lateinit var transport: ReconnectingWsClient
        transport=ReconnectingWsClient(object: WsTransport.Factory { override fun create(): WsTransport { transport.stop();return wire } },
            {error("stale creation must not get URL")},onServerMessage={},heartbeatIntervalMillis=15000,backoff=BackoffPolicy.v2(),scheduler=ManualScheduler(),clock={now},strictSendLock=Any())
        transport.start();assertFalse(transport.send("must-not-write"));assertTrue(wire.sent.isEmpty())
    }

    @Test fun publicProducerRejectsUnsupportedShapeBeforeJournalAdmission() {
        val store=Store(scope);val wire=Wire();val session=session(store,wire);session.start()
        val command="33333333-3333-4333-8333-333333333333"
        assertFalse(session.sendExecResult(command,WeworkMessageBean(203)))
        assertFalse(session.sendExecResult(command,WeworkMessageBean(203,extras=mapOf("errorCode" to JsonNull))))
        assertFalse(session.sendReport(WeworkMessageBean(203)))
        assertFalse(session.sendReport(WeworkMessageBean(301,errorCode=0)))
        assertTrue(store.rows.isEmpty());assertEquals(1,wire.sent.size)
        session.stop()
    }
    @Test fun invalidPostEffectResultRetainsRawEvidenceAndUnknown() {
        val store=Store(scope);val wire=Wire();val session=session(store,wire);session.start()
        val command="33333333-3333-4333-8333-333333333333"
        store.commandRecord=DurableCommand(buildJsonObject { put("commandId",command);put("type",203);put("epoch",1) },CommandState.STARTED)
        assertFalse(session.sendExecResult(command,WeworkMessageBean(203)))
        assertEquals(CommandState.UNKNOWN,store.commandRecord!!.state);assertNotNull(store.heldPayload)
        assertTrue(store.rows.isEmpty());session.stop()
    }

}
