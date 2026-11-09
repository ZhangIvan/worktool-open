package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.intent.CommandIntent
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*
import cn.worktool.open.feature.executor.diagnostic.TerminalDetailsCandidate as C

class TerminalDetailsCandidateTest {
    private fun plan() = C.plan(CommandIntent.SendBatchText(listOf("PRIVATE", "PRIVATE"), listOf("BODY", "https://secret")))!!
    @Test fun normalizedPositionsPreserveDuplicateTargets() {
        assertEquals(listOf(C.Position(0,0), C.Position(0,1), C.Position(1,0), C.Position(1,1)), plan().positions)
    }
    @Test fun omittedObservationMeansUnknownNotNotAttempted() {
        val result = C.map(plan(), listOf(C.Observation(C.Position(0,0), C.State.LOCAL_COMPLETED,0)))!!
        val cells = result["cells"]!!.jsonArray
        assertEquals("UNKNOWN", cells[1].jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals("COMPLETE",result["coverage"]!!.jsonPrimitive.content)
        assertFalse(result.toString().contains("PRIVATE")); assertFalse(result.toString().contains("BODY")); assertFalse(result.toString().contains("https"))
    }
    @Test fun preservesAllFourStatesWithoutDeliveryClaim() {
        val result=C.map(plan(), C.State.values().mapIndexed { i,s -> C.Observation(plan().positions[i],s,if(s==C.State.LOCAL_FAILED) 201001 else 0) })!!
        assertEquals(C.State.values().map { it.name },result["cells"]!!.jsonArray.map { it.jsonObject["state"]!!.jsonPrimitive.content })
    }
    @Test fun rejectsDuplicateRangeAndContradictoryCodes() {
        val o=C.Observation(C.Position(0,0),C.State.UNKNOWN,0)
        assertNull(C.map(plan(),listOf(o,o)))
        assertNull(C.map(plan(),listOf(o.copy(position=C.Position(2,0)))))
        assertNull(C.map(plan(),listOf(o.copy(errorCode=-1))))
        assertNull(C.map(plan(),listOf(o.copy(state=C.State.LOCAL_FAILED))))
        assertNull(C.map(plan(),listOf(o.copy(state=C.State.LOCAL_COMPLETED,errorCode=1))))
    }
    @Test fun rejectsOverLimitPlanWithoutTruncation() {
        assertNull(C.plan(CommandIntent.SendBatchText(List(257){"A"}, listOf("a"))))
        assertNull(C.plan(CommandIntent.SendBatchText(List(17){"A"}, List(16){"a"})))
        assertNull(C.plan(CommandIntent.SendBatchText(emptyList(),listOf("a"))))
        val p=C.plan(CommandIntent.SendBatchText(List(16){"A"},List(16){"a"}))!!
        assertEquals(256,C.map(p,emptyList())!!["cells"]!!.jsonArray.size)
    }
    @Test fun supports229WithoutExportingPayloadOrRawMsg() {
        val intent=CommandIntent.SendMultiMessage(listOf(CommandIntent.OutboundMessage(1, "PRIVATE BODY")),listOf("SECRET"))
        val result=C.map(C.plan(intent)!!,emptyList())!!
        assertEquals(229,result["commandType"]!!.jsonPrimitive.int)
        assertEquals(setOf("version","commandType","targetCount","unitCount","coverage","cells"),result.keys)
    }

    @Test fun realNormalizerDefinesUnitIndicesNotRawRequestArray() {
        val bean=cn.worktool.open.core.protocol.WeworkMessageBean(238,extras=mapOf(
            "titleList" to JsonArray(listOf(JsonPrimitive("A"),JsonPrimitive("A"))),
            "receivedContent" to JsonPrimitive("""["",7,"first",null," ","second"]""")
        ))
        val normalized=cn.worktool.open.feature.executor.intent.IntentNormalizer(setOf(238)).normalize(bean)
            as cn.worktool.open.feature.executor.intent.NormalizedIntent.Valid
        val intent=normalized.intent as CommandIntent.SendBatchText
        assertEquals(listOf("first","second"),intent.texts)
        val p=C.plan(intent)!!
        assertEquals(listOf(C.Position(0,0),C.Position(0,1),C.Position(1,0),C.Position(1,1)),p.positions)
    }
    @Test fun candidateMapsToSharedBackendFixture() {
        val states=listOf(C.State.LOCAL_COMPLETED,C.State.LOCAL_FAILED,C.State.NOT_ATTEMPTED,C.State.UNKNOWN)
        val codes=listOf(0,201001,201002,0)
        val mapped=C.map(plan(),plan().positions.mapIndexed { i,p -> C.Observation(p,states[i],codes[i]) })!!
        val fixture=javaClass.getResource("/terminal-details-v1.json")!!.readText()
        assertEquals(Json.parseToJsonElement(fixture),mapped)
    }

    @Test fun maximumNumericErrorIsPreservedWithoutSuccessInference() {
        val rows=plan().positions.map { C.Observation(it,C.State.UNKNOWN,Int.MAX_VALUE) }
        val mapped=C.map(plan(),rows)!!
        assertTrue(mapped["cells"]!!.jsonArray.all { it.jsonObject["errorCode"]!!.jsonPrimitive.int==Int.MAX_VALUE })
        assertTrue(mapped["cells"]!!.jsonArray.all { it.jsonObject["state"]!!.jsonPrimitive.content=="UNKNOWN" })
    }
}
