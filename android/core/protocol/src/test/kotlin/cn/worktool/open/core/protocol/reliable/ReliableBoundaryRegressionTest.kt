package cn.worktool.open.core.protocol.reliable

import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.session.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ReliableBoundaryRegressionTest {
    private val scope=ReliableScope("synthetic-review","synthetic-device","synthetic-pair",1)
    private val id="22222222-2222-4222-8222-222222222222"
    private fun event(payload: JsonArray)=LogicalEvent.create(scope,id,"","report",payload,1794009600000L)
    @Test fun receiverBatchAndFullWrapperDepthAreCheckedBeforeAdmission() {
        fun batch(n:Int)=JsonArray(List(n){buildJsonObject { put("type",101) }})
        event(batch(64));assertThrows(Exception::class.java) { event(batch(65)) }
        fun nested(n:Int): JsonArray {
            var value:JsonElement=JsonPrimitive("x");repeat(n) { value=JsonArray(listOf(value)) }
            return JsonArray(listOf(buildJsonObject { put("type",101);put("nested",value) }))
        }
        event(nested(28)) // list0/object1/payload2/item3/nested leaf4+28=32
        assertThrows(Exception::class.java) { event(nested(29)) }
        assertThrows(Exception::class.java) { event(JsonArray(listOf(JsonPrimitive(1)))) }
    }
    @Test fun logicalByteBudgetExcludesReceiverMetadataButIncludesEntireEvent() {
        fun payload(n:Int)=JsonArray(listOf(buildJsonObject { put("type",101);put("text","a".repeat(n)) }))
        val n=262144-event(payload(0)).bytes
        val max=event(payload(n));assertEquals(262144,max.bytes)
        assertThrows(Exception::class.java) { event(payload(n+1)) }
        val crypto=SessionCrypto.fromSharedSecret(ByteArray(32){9},"synthetic")
        val frame=FrameBuilder(EnvelopeCodec(),{ByteArray(32){7}},{1},crypto,{1794009600000L},SendSequencer())
            .build(2,encrypt=true,reliablePayload=JsonArray(listOf(max.body)))
        assertTrue(frame.text.toByteArray(Charsets.UTF_8).size<=1048576)
    }
    @Test fun scopeUsesUtf8BytesAndResultRequiresSingleBoundCommand() {
        ReliableScope("x".repeat(128),"synthetic-device","pair",1)
        assertThrows(Exception::class.java) { ReliableScope("x".repeat(129),"synthetic-device","pair",1) }
        assertThrows(Exception::class.java) { ReliableScope("界".repeat(43),"synthetic-device","pair",1) }
        assertThrows(Exception::class.java) { ReliableScope("scope","short","pair",1) }
        val payload=JsonArray(listOf(buildJsonObject { put("type",203) }))
        assertThrows(Exception::class.java) { LogicalEvent.create(scope,id,"","result",payload,1) }
        assertThrows(Exception::class.java) { LogicalEvent.create(scope,id,"bad-command","report",payload,1) }
        assertThrows(Exception::class.java) { LogicalEvent.create(scope,id,id,"result",JsonArray(payload+payload),1) }
        assertThrows(Exception::class.java) { LogicalEvent.create(scope,id,id,"result",payload,0) }
        LogicalEvent.create(scope,id,id,"result",payload,1)
    }
}
