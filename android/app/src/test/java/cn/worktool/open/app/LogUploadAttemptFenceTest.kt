package cn.worktool.open.app

import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.transport.*
import cn.worktool.open.feature.executor.commands.UploadLogFileExecutor
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.*
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Actual V2 session + actual 510 executor + actual Android upload port, synthetic transport only. */
class LogUploadAttemptFenceTest {
    private val now=1793664000000L
    private val token="ab".repeat(32)
    private val driver = java.lang.reflect.Proxy.newProxyInstance(UiDriver::class.java.classLoader,
        arrayOf(UiDriver::class.java)) { _, _, _ -> error("510 must not use UI") } as UiDriver
    private class Wire : WsTransport {
        lateinit var listener: TransportListener
        override fun connect(url:String, listener:TransportListener) { this.listener=listener;listener.onOpen() }
        override fun send(text:String)=true
        override fun close(code:Int, reason:String) { listener.onClosed(code,reason) }
    }
    private fun session(w:Wire)=ProtocolClient.V2Session(
        credentials=DeviceCredentials("synthetic-device",token,1,wsPath="/synthetic"),baseUrl="https://synthetic.invalid/",
        sessionCrypto=null,journal=null,scheduler=object:Scheduler {
            override fun schedule(delayMillis:Long,task:()->Unit)=object:Cancellable { override fun cancel() {} }
        },clock={now},capabilities=ProtocolClient.Capabilities("synthetic",0,listOf(510)),
        onCommand={_,_,_->},onRejected={},transportFactory=object:WsTransport.Factory { override fun create()=w })
    private fun hello(index:Int):String {
        val event="11111111-aaaa-4bbb-8ccc-"+index.toString().padStart(12,'0')
        val nonce=index.toString(16).padStart(32,'0')
        val mac=FrameAuth.hmacHex(Hex.decode(token),"",event,1,now,nonce,FrameAuth.payloadDigestOfList(null))
        return buildJsonObject {
            put("type","hello_ack");put("serverTime",now);put("resumeFromSeq",1)
            put("heartbeatIntervalSeconds",15);put("sessionTimeoutSeconds",45)
            put("meta",EnvelopeCodec().metaElement(FrameMeta(2,now,nonce,mac,1,event,"",1)))
        }.toString()
    }
    private fun logs(collect:(String)->ByteArray?)=object:LogStorePort {
        override fun collectDayLogZip(logDate:String)=collect(logDate)
        override fun recentLogText(maxChars:Int)=""
        override fun recentErrorText(maxChars:Int)=""
        override fun findSnippetByMessageId(targetMessageId:String):LogSnippet?=null
        override fun findSnippetByRange(startTime:String,endTime:String):LogSnippet?=null
    }
    private fun client(seen:MutableList<String>)=DevicePortImpls.PortHttpClients.logUpload.newBuilder().addInterceptor { chain ->
        val body=Buffer();chain.request().body!!.writeTo(body);seen.add(body.readUtf8())
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
            .body("{\"code\":0}".toResponseBody()).build()
    }.build()

    @Test fun collectionCannotBorrowReplacementConnectionAuthorization() {
        for (rotation in listOf(false,true)) {
            val w=Wire();val s=session(w);s.start();w.listener.onMessage(hello(1))
            val sent=mutableListOf<String>();var snapshots=0
            val port=DevicePortImpls.LogUpload({ snapshots++;s.logUploadAuthorization() },client(sent))
            val executor=UploadLogFileExecutor(logs {
                if(rotation) s.invalidateLogUploadAuthorization()
                else { w.listener.onClosed(1006,"synthetic");w.listener.onOpen();w.listener.onMessage(hello(2)) }
                "old-attempt".toByteArray()
            },port)
            val plan=executor.buildPlan(CommandIntent.UploadLogFile("2026-11-08"))
            assertEquals(0,snapshots)
            assertTrue(plan.steps[0].action(driver) is StepOutcome.Success)
            assertTrue(plan.steps[1].action(driver) is StepOutcome.Failure)
            assertEquals(1,snapshots);assertTrue(sent.isEmpty());s.stop()
        }
    }

    @Test fun sameGenerationTwoPlansKeepSeparateBytesAndSingleUseLeases() {
        val w=Wire();val s=session(w);s.start();w.listener.onMessage(hello(1))
        val sent=mutableListOf<String>();var begins=0
        val port=DevicePortImpls.LogUpload({ begins++;s.logUploadAuthorization() },client(sent))
        val exec=UploadLogFileExecutor(logs { it.toByteArray() },port)
        val a=exec.buildPlan(CommandIntent.UploadLogFile("2026-11-07"))
        val b=exec.buildPlan(CommandIntent.UploadLogFile("2026-11-08"))
        assertEquals(0,begins)
        assertTrue(a.steps[0].action(driver) is StepOutcome.Success)
        assertTrue(b.steps[0].action(driver) is StepOutcome.Success)
        assertTrue(b.steps[1].action(driver) is StepOutcome.Success)
        assertTrue(a.steps[1].action(driver) is StepOutcome.Success)
        assertTrue(a.steps[1].action(driver) is StepOutcome.Failure)
        assertTrue(b.steps[1].action(driver) is StepOutcome.Failure)
        assertEquals(2,begins);assertEquals(2,sent.size)
        assertTrue(sent[0].contains("2026-11-08"));assertFalse(sent[0].contains("2026-11-07"))
        assertTrue(sent[1].contains("2026-11-07"));assertFalse(sent[1].contains("2026-11-08"))
        s.stop()
    }

    @Test fun missingAuthoritySkipsCollectionAndFailureOrCleanupCannotRetainBytes() {
        val sent=mutableListOf<String>();var collected=0
        val absent=UploadLogFileExecutor(logs { collected++;byteArrayOf(1) },DevicePortImpls.LogUpload({null},client(sent)))
        val rejected=absent.buildPlan(CommandIntent.UploadLogFile("2026-11-08"))
        assertTrue(rejected.steps[0].action(driver) is StepOutcome.Failure);assertEquals(0,collected)
        val w=Wire();val s=session(w);s.start();w.listener.onMessage(hello(1))
        var shouldFail=false
        val exec=UploadLogFileExecutor(logs { if(shouldFail) error("synthetic collection failed") else byteArrayOf(1) },
            DevicePortImpls.LogUpload({s.logUploadAuthorization()},client(sent)))
        val plan=exec.buildPlan(CommandIntent.UploadLogFile("2026-11-08"))
        assertTrue(plan.steps[0].action(driver) is StepOutcome.Success)
        shouldFail=true
        try { plan.steps[0].action(driver);fail("expected collection failure") } catch (_:IllegalStateException) {}
        assertTrue(plan.steps[1].action(driver) is StepOutcome.Failure)
        shouldFail=false;assertTrue(plan.steps[0].action(driver) is StepOutcome.Success)
        plan.cleanup!!.invoke();assertTrue(plan.steps[1].action(driver) is StepOutcome.Failure)
        assertTrue(sent.isEmpty());s.stop()
    }
}
