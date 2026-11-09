package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.transport.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class QueryOutputAdmissionTest {
    private val tokenHex="5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val now=1793664000000L
    private class Wire: WsTransport {
        lateinit var listener:TransportListener
        val sent=mutableListOf<String>()
        var block: (() -> Unit)?=null
        override fun connect(url:String,listener:TransportListener) { this.listener=listener;listener.onOpen() }
        override fun send(text:String):Boolean { if(text.contains("\"socketType\":2")) block?.invoke();sent.add(text);return true }
        override fun close(code:Int,reason:String) { listener.onClosed(code,reason) }
    }
    private fun hello(fresh: Boolean = false):String {
        val event=if(fresh) "11111111-aaaa-4bbb-8ccc-000000000098" else "11111111-aaaa-4bbb-8ccc-000000000099"
        val nonce=if(fresh) "7e3b98e90a47796c8e86633fddac8d8e" else "7e3b98e90a47796c8e86633fddac8d8f"
        val auth=FrameAuth.hmacHex(Hex.decode(tokenHex),"",event,1,now,nonce,FrameAuth.payloadDigestOfList(null))
        return buildJsonObject {
            put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1)
            put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
            put("meta",EnvelopeCodec().metaElement(FrameMeta(2,now,nonce,auth,1,event,"",1)))
        }.toString()
    }
    private fun session(w:Wire,j:InMemoryJournalStore, origin:String="wss://example.com", reject:()->Unit={})=ProtocolClient.V2Session(
        credentials=DeviceCredentials(deviceId="synthetic",deviceTokenHex=tokenHex,tokenVersion=1,wsPath="/synthetic"),
        baseUrl=origin,sessionCrypto=null,journal=j,
        scheduler=object:Scheduler { override fun schedule(delayMillis:Long,task:()->Unit)=object:Cancellable { override fun cancel() {} } },clock={now},
        capabilities=ProtocolClient.Capabilities("test",0,listOf(507)),lastEpoch={0L},lastReceivedSeq={0L},
        onCommand={_,_,_->},onRejected={reject()},transportFactory=object:WsTransport.Factory { override fun create()=w })
    @Test fun requiresHelloAndRejectsDisconnectedStoppedAndOldGeneration() {
        val w=Wire();val j=InMemoryJournalStore();val s=session(w,j)
        assertNull(s.logUploadAuthorization())
        s.start();assertNull(s.logUploadAuthorization());val g=s.queryOutputGeneration();val bean=WeworkMessageBean(type=507)
        assertFalse(s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000001",bean))
        w.listener.onMessage(hello());assertTrue(s.canPublishQueryOutput(g))
        val upload = s.logUploadAuthorization()!!
        assertEquals("wss://example.com", upload.baseUrl)
        assertEquals("synthetic", upload.deviceId)
        assertEquals(tokenHex, upload.tokenHex)
        assertTrue(upload.isCurrent())
        w.listener.onClosed(1006,"synthetic")
        assertNull(s.logUploadAuthorization());assertFalse(upload.isCurrent())
        assertFalse(s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000001",bean))
        w.listener.onOpen();w.listener.onMessage(hello(fresh = true))
        assertTrue(s.queryOutputGeneration()!=g)
        assertFalse(s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000001",bean))
        // A closed transport cannot reopen itself through late callbacks.
        assertNull(s.logUploadAuthorization())
        assertFalse(upload.isCurrent())
        s.stop();assertNull(s.logUploadAuthorization());assertFalse(upload.isCurrent())
        assertFalse(s.canPublishQueryOutput(s.queryOutputGeneration()))
        assertFalse(s.sendQueryExecResult(g,"11111111-aaaa-4bbb-8ccc-000000000001",WeworkMessageBean(type=502,rawMsg="[]")))
        assertTrue(j.entries().isEmpty())
    }
    @Test fun announcedRotationInvalidatesOldUploadSnapshot() {
        val w=Wire();val s=session(w,InMemoryJournalStore())
        s.start();w.listener.onMessage(hello())
        val upload=s.logUploadAuthorization()!!
        s.invalidateLogUploadAuthorization()
        assertFalse(upload.isCurrent());assertNull(s.logUploadAuthorization())
        s.stop()
    }
    @Test fun replacementSessionDoesNotRebindOldUploadOriginOrToken() {
        val oldWire=Wire();val old=session(oldWire,InMemoryJournalStore())
        old.start();oldWire.listener.onMessage(hello());val before=old.logUploadAuthorization()!!
        old.stop()
        val newWire=Wire();val replacement=session(newWire,InMemoryJournalStore(), origin="https://replacement.invalid")
        replacement.start();newWire.listener.onMessage(hello())
        assertFalse(before.isCurrent());assertNull(old.logUploadAuthorization())
        assertTrue(replacement.logUploadAuthorization()!!.isCurrent())
        assertEquals("https://replacement.invalid",replacement.logUploadAuthorization()!!.baseUrl)
        assertEquals("wss://example.com",before.baseUrl)
        replacement.stop()
    }
    @Test fun localAdmissionAndStopHaveOneLinearizationBoundary() {
        val w=Wire();val j=InMemoryJournalStore();val s=session(w,j)
        s.start();w.listener.onMessage(hello());val g=s.queryOutputGeneration()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val stopped=CountDownLatch(1);val stopStarted=CountDownLatch(1)
        w.block={ entered.countDown();check(release.await(3,TimeUnit.SECONDS)) }
        var admitted=false
        val sender=Thread { admitted=s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000001",WeworkMessageBean(type=507)) }
        sender.start();assertTrue(entered.await(3,TimeUnit.SECONDS))
        val stopper=Thread { stopStarted.countDown();s.stop();stopped.countDown() };stopper.start()
        assertTrue(stopStarted.await(3,TimeUnit.SECONDS))
        assertFalse(stopped.await(100,TimeUnit.MILLISECONDS));release.countDown()
        sender.join(3000);stopper.join(3000);assertFalse(sender.isAlive);assertFalse(stopper.isAlive)
        assertTrue(admitted);assertEquals(1,j.entries().size)
        assertFalse(s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000002",WeworkMessageBean(type=507)))
        assertEquals(1,j.entries().size)
    }

    private fun fatalRejection(throws: Boolean) {
        val w=Wire();val j=InMemoryJournalStore();var rejected=false
        val s=session(w,j) { rejected=true;if(throws) error("synthetic observer") }
        s.start();w.listener.onMessage(hello());val g=s.queryOutputGeneration()
        assertTrue(s.canPublishQueryOutput(g))
        runCatching { w.listener.onMessage("{}") };assertTrue(rejected)
        val report=s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000003",WeworkMessageBean(type=507))
        val raw=s.sendQueryExecResult(g,"11111111-aaaa-4bbb-8ccc-000000000003",WeworkMessageBean(type=502,rawMsg="[]"))
        assertEquals("fatal rejection report/raw admission",false to false,report to raw)
        assertTrue(j.entries().isEmpty());s.stop()
    }
    @Test fun malformedFrameRevokesBothOutputs() = fatalRejection(false)
    @Test fun malformedFrameRevokesBothOutputsWhenObserverThrows() = fatalRejection(true)
    @Test fun disconnectedOldListenerHelloCannotRestoreEitherOutput() {
        val w=Wire();val j=InMemoryJournalStore();val s=session(w,j)
        s.start();w.listener.onClosed(1006,"synthetic");val g=s.queryOutputGeneration()
        w.listener.onMessage(hello())
        val ready=s.canPublishQueryOutput(g)
        val report=s.sendQueryReport(g,"11111111-aaaa-4bbb-8ccc-000000000004",WeworkMessageBean(type=507))
        val raw=s.sendQueryExecResult(g,"11111111-aaaa-4bbb-8ccc-000000000004",WeworkMessageBean(type=502,rawMsg="[]"))
        assertEquals("disconnected hello readiness/report/raw",listOf(false,false,false),listOf(ready,report,raw))
        assertTrue(j.entries().isEmpty());s.stop()
    }
}
