package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.delivery.*
import cn.worktool.open.feature.executor.commands.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Layered synthetic check only, NOT DeviceSessionLoop or reliable-session e2e.
 * V1 JSON codec and queue use no signing, FrameBuilder, refresh hook or canonicalizer.
 * snapshot() is an in-memory reload model, NOT SQLite or physical durability proof.
 */
class BatchTerminalProjectionTest {
    private val target = "PRIVATE_SYNTHETIC_NAME"
    private val bodies = listOf("PRIVATE_SYNTHETIC_BODY", "https://synthetic.invalid/body")
    private fun intent(type: Int, targets: List<String> = listOf(target)): CommandIntent =
        if (type == 229) CommandIntent.SendMultiMessage(bodies.map { CommandIntent.OutboundMessage(1,it) },targets)
        else CommandIntent.SendBatchText(targets,bodies)
    private data class Run(val intent: CommandIntent,val report: ExecutionReport,val actions: List<String>,val sends: Int)
    private fun execute(type: Int,reject: Int = -1,interrupt: Int = -1,pauseAt: Int = -1, inputOverride: CommandIntent? = null): Run {
        val input = inputOverride ?: intent(type)
        val home = HomeFixture(listOf(target))
        val chat = ChatFixture(target)
        val fake = FakeUiDriver().apply {
            show(home.screen)
            onClick(home.screen,home.conversationNodes.getValue(target)) { push(chat.screen) }
            onClick(chat.screen,chat.sendNode!!) { chat.commitInputAsMessage() }
        }
        var sends = 0
        val driver = object : UiDriver by fake {
            override fun click(node: UiNode): Boolean {
                if (node === chat.sendNode) {
                    sends++
                    if (sends == reject) return false
                    val result = fake.click(node)
                    if (sends == interrupt) throw IllegalStateException("PRIVATE_SYNTHETIC_EXCEPTION")
                    return result
                }
                return fake.click(node)
            }
        }
        val gate = object : PauseManager {
            override fun isPaused() = pauseAt >= 0 && sends >= pauseAt
            override fun pauseSource(): String = "synthetic"
        }
        val timeout = StepTimeouts(awaitNodeMs=300,pollMs=100)
        val registry = ExecutorRegistry.of(SendMultiMessageExecutor(RecordingBatchSink(),timeouts=timeout),
            SendBatchTextExecutor(RecordingBatchSink(),timeouts=timeout))
        val report = CommandRunner(driver,gate).execute(input,registry)
        return Run(input,report,fake.actionLog.toList(),sends)
    }
    private fun legacy(r: Run) = WeworkMessageBean(type=r.intent.commandType,errorCode=r.report.errorCode,
        errorReason=r.report.errorReason,runTime="2026-11-08 00:00:00",timeCost=r.report.finishedAtMillis-r.report.startedAtMillis,
        successList=listOf("legacy-success"),failList=listOf("legacy-failure"),metaJson="{\"dispatchId\":\"synthetic-command\"}",
        extras=mapOf("epoch" to JsonPrimitive(1)))
    private fun detail(r: Run): JsonObject {
        val d=r.report.terminalDetailsFor(r.intent)
        assertNotNull("actual executor report must bind its own normalized intent",d)
        return d!!
    }
    private fun states(d: JsonObject) = d["cells"]!!.jsonArray.map { it.jsonObject["state"]!!.jsonPrimitive.content }
    private fun encoded(bean: WeworkMessageBean) = EnvelopeCodec().encodeV1(V1Envelope(3,
        messageId="synthetic-command",list=listOf(bean),listPresent=true,encryptType=0))
    private fun decoded(frame: String): WeworkMessageBean =
        ((EnvelopeCodec().decode(frame) as WireMessage.V1).envelope).list.single()

    @Test fun actual229And238ThroughProjectionCodecQueueAndReload() {
        listOf(229,238).forEach { type ->
            val r=execute(type);val d=detail(r)
            assertEquals(2,r.sends)
            assertEquals(listOf("LOCAL_COMPLETED","LOCAL_COMPLETED"),states(d))
            val old=legacy(r);val attached=TerminalDetailsProjection.attach(old,d)
            assertEquals(old,attached.copy(extras=attached.extras-TerminalDetailsProjection.FIELD))
            val frame=encoded(attached)
            assertEquals(attached,decoded(frame))
            val journal=InMemoryJournalStore()
            val initial=mutableListOf<String>()
            AtLeastOnceQueue(journal,object : OutboundSink {
                override fun send(frameText: String): Boolean {
                    assertEquals(frameText,journal.entries().single().frameText)
                    initial+=frameText;return false
                }
            }).enqueue("synthetic-event",frame,10)
            assertEquals(listOf(frame),initial)
            val restored=journal.snapshot()
            assertEquals(journal.entries(),restored.entries())
            val sent=mutableListOf<String>()
            val reloaded=AtLeastOnceQueue(restored,object : OutboundSink {
                override fun send(frameText: String): Boolean { sent+=frameText;return true }
            })
            reloaded.flushPending()
            assertEquals(listOf(frame),sent)
            assertEquals(d,decoded(sent.single()).extras[TerminalDetailsProjection.FIELD])
            assertEquals(0,reloaded.pendingCount())
            // Existing queue DONE is local transport acceptance, not recipient delivery.
            assertEquals(JournalState.DONE,restored.entries().single().state)
        }
    }
    @Test fun sameShapeOtherIntentWrongTypeAndDimensionsAreRejected() {
        listOf(229,238).forEach { type ->
            val r=execute(type);val d=detail(r)
            assertNull(r.report.terminalDetailsFor(intent(type))) // equal values, different intent identity
            assertNull(r.report.terminalDetailsFor(intent(if(type==229)238 else 229)))
            assertNull(r.report.terminalDetailsFor(intent(type,listOf(target,target))))
            assertNull(TerminalDetailsProjection.accept(d,type,2,2))
            assertNull(TerminalDetailsProjection.accept(d,type,1,1))
            assertNull(TerminalDetailsProjection.accept(d,if(type==229)238 else 229,1,2))
        }
    }
    @Test fun pausedNeverProjectsTerminalDetails() {
        listOf(229,238).forEach { type ->
            listOf(0,1).forEach { count ->
                val r=execute(type,pauseAt=count)
                assertEquals(ExecutionStatus.PAUSED,r.report.status)
                assertEquals(count,r.sends)
                assertNull(r.report.terminalDetailsFor(r.intent))
            }
        }
    }
    @Test fun partialAndUncertainFailuresKeepLocalEvidenceDistinct() {
        listOf(229,238).forEach { type ->
            val partial=execute(type,reject=2);val uncertain=execute(type,interrupt=2)
            assertEquals(listOf("LOCAL_COMPLETED","LOCAL_FAILED"),states(detail(partial)))
            assertEquals(listOf("LOCAL_COMPLETED","UNKNOWN"),states(detail(uncertain)))
            assertEquals(ExecutorErrorCodes.ACTION_REJECTED,partial.report.errorCode)
            assertEquals(ExecutorErrorCodes.STEP_ERROR,uncertain.report.errorCode)
            listOf(partial,uncertain).forEach { r ->
                val result=decoded(encoded(TerminalDetailsProjection.attach(legacy(r),detail(r))))
                assertEquals(r.report.errorCode,result.errorCode)
                assertEquals(detail(r),result.extras[TerminalDetailsProjection.FIELD])
                assertEquals(2,r.sends)
            }
        }
    }
    @Test fun sameNameExtrasCannotOverrideAndDetailHasOnlyAllowlistedValues() {
        val r=execute(229);val d=detail(r)
        val poisoned=legacy(r).copy(extras=legacy(r).extras+(TerminalDetailsProjection.FIELD to JsonPrimitive("PRIVATE_FORGED")))
        val result=TerminalDetailsProjection.attach(poisoned,d)
        assertEquals(d,result.extras[TerminalDetailsProjection.FIELD])
        assertEquals(legacy(r),TerminalDetailsProjection.attach(poisoned,null))
        assertEquals(setOf("version","commandType","targetCount","unitCount","coverage","cells"),d.keys)
        d["cells"]!!.jsonArray.forEachIndexed { i,cell ->
            assertEquals(setOf("targetIndex","unitIndex","state","errorCode"),cell.jsonObject.keys)
            assertEquals(0,cell.jsonObject["targetIndex"]!!.jsonPrimitive.int)
            assertEquals(i,cell.jsonObject["unitIndex"]!!.jsonPrimitive.int)
        }
        (bodies+target+"PRIVATE_SYNTHETIC_EXCEPTION"+"PRIVATE_FORGED").forEach { assertFalse(d.toString().contains(it)) }
        val invalid=JsonObject(d+ ("freeText" to JsonPrimitive("PRIVATE_FORGED")))
        assertEquals(legacy(r),TerminalDetailsProjection.attach(poisoned,invalid))
    }
    @Test fun projectionDoesNotExecuteAgainOrAlterLegacyFieldsAndActions() {
        listOf(229,238).forEach { type ->
            val off=execute(type);val on=execute(type)
            val old=legacy(off)
            val projected=TerminalDetailsProjection.attach(legacy(on),detail(on))
            assertEquals(old,projected.copy(extras=projected.extras-TerminalDetailsProjection.FIELD))
            assertEquals(off.actions,on.actions);assertEquals(off.sends,on.sends)
            assertEquals(old,decoded(encoded(TerminalDetailsProjection.attach(old,null))))
        }
    }
    @Test fun duplicateEnqueueKeepsOriginalPersistedBytes() {
        val r=execute(238)
        val original=encoded(TerminalDetailsProjection.attach(legacy(r),detail(r)))
        val replacement=encoded(legacy(r).copy(errorCode=999))
        val journal=InMemoryJournalStore();val sent=mutableListOf<String>()
        val queue=AtLeastOnceQueue(journal,object : OutboundSink {
            override fun send(frameText: String): Boolean { sent+=frameText;return false }
        })
        queue.enqueue("same-event",original,10);queue.enqueue("same-event",replacement,20)
        assertEquals(listOf(original,original),sent)
        assertEquals(1,journal.entries().size)
        assertEquals(original,journal.entries().single().frameText)
        assertEquals(10L,journal.entries().single().createdAt)
        assertEquals(2,r.sends)
    }
    @Test fun repeatedSameIntentObjectKeepsIndependentFreshReportObservations() {
        listOf(229,238).forEach { type ->
            val shared = intent(type)
            val first = execute(type,inputOverride=shared)
            val firstDetail = detail(first)
            val second = execute(type,reject=2,inputOverride=shared)
            assertNotSame(first.report.batchCellSnapshot,second.report.batchCellSnapshot)
            assertEquals(listOf("LOCAL_COMPLETED","LOCAL_COMPLETED"),states(firstDetail))
            assertEquals(listOf("LOCAL_COMPLETED","LOCAL_FAILED"),states(detail(second)))
            assertEquals(firstDetail,detail(first))
            assertEquals(2,first.sends);assertEquals(2,second.sends)
            // Weak intent identity is not attempt authentication. The session must use
            // the fresh returned report directly, never look up or submit an older report.
        }
    }

}
