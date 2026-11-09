package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.feature.executor.commands.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.*
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CancellationException

/** Runs unchanged against old source via reflection: missing production observation is a red assertion. */
@RunWith(Parameterized::class)
class BatchCellObservationIntegrationTest(private val type: Int) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "command={0}")
        fun commands() = listOf(arrayOf(229), arrayOf(238))
    }
    private fun intent(targets: List<String>): CommandIntent = if (type == 229)
        CommandIntent.SendMultiMessage(listOf("t1", "t2").map { CommandIntent.OutboundMessage(1, it) }, targets)
        else CommandIntent.SendBatchText(targets, listOf("t1", "t2"))

    private fun executeCase(name: String, targets: List<String> = listOf("A", "B"),
        available: List<String> = listOf("A", "B"), reject: Int = -1,
        interrupt: Int = -1, cancel: Boolean = false, pauseAt: Int = -1,
        pauseBeforeSend: Boolean = false, foreground: Boolean = true,
        customIntent: CommandIntent? = null,
    ): Pair<ExecutionReport, JsonObject?> {
        val home = HomeFixture(conversations = available)
        val chats = available.associateWith { ChatFixture(title = it) }
        val fake = FakeUiDriver().apply {
            show(home.screen)
            available.forEach { n ->
                onClick(home.screen, home.conversationNodes.getValue(n)) { push(chats.getValue(n).screen) }
                onClick(chats.getValue(n).screen, chats.getValue(n).sendNode!!) { chats.getValue(n).commitInputAsMessage() }
            }
        }
        val sink = RecordingBatchSink()
        var sends = 0
        val driver = object : UiDriver by fake {
            override fun ensureTargetForeground(): Boolean = foreground
            override fun click(node: UiNode): Boolean {
                if (chats.values.any { it.sendNode === node }) {
                    sends++
                    if (sends == reject) return false
                    val result = fake.click(node)
                    if (sends == interrupt) {
                        if (cancel) throw CancellationException("synthetic cancel")
                        throw IllegalStateException("synthetic after effect")
                    }
                    return result
                }
                return fake.click(node)
            }
        }
        val gate = object : PauseManager {
            override fun isPaused(): Boolean = (pauseAt >= 0 && sends >= pauseAt) ||
                (pauseBeforeSend && fake.current?.name == chats.getValue("A").screen.name)
            override fun pauseSource(): String? = "synthetic"
        }
        val timeout = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
        val registry = ExecutorRegistry.of(SendMultiMessageExecutor(sink,timeouts=timeout),SendBatchTextExecutor(sink,timeouts=timeout))
        val report = CommandRunner(driver,gate).execute(customIntent ?: intent(targets),registry)
        // Full actual UI trace plus unchanged legacy report/sink projection, before any new-detail assertion.
        val trace = buildJsonObject {
            putJsonArray("actions") { fake.actionLog.forEach { add(it) } }
            put("sendCalls",sends); put("status",report.status.name); put("code",report.errorCode)
            put("reason",report.errorReason); put("errorStep",report.errorStepId)
            put("started",report.startedAtMillis); put("finished",report.finishedAtMillis)
            put("executed",report.executedSteps.toString()); put("skipped",report.skippedStepIds.toString())
            put("planned",report.plannedStepIds.toString()); put("sink",sink.batches.toString())
            put("messages",chats.mapValues { it.value.messageTexts() }.toString())
        }
        File("build/batch-cell-traces/$type-$name.json").apply { parentFile.mkdirs(); writeText(trace.toString()) }
        val field = report.javaClass.declaredFields.firstOrNull { it.name == "batchCellSnapshot" }
        val snapshot = field?.let { it.isAccessible=true; it.get(report) }
        val detail = snapshot?.javaClass?.getMethod("toCandidateDetails")?.invoke(snapshot) as? JsonObject
        return report to detail
    }
    private fun states(detail: JsonObject?): List<String> {
        assertNotNull("actual runner must produce a local positional snapshot", detail)
        assertFalse(detail.toString().contains("t1")); assertFalse(detail.toString().contains("synthetic"))
        assertEquals("COMPLETE", detail!!["coverage"]!!.jsonPrimitive.content)
        val cells=detail["cells"]!!.jsonArray
        val units=detail["unitCount"]!!.jsonPrimitive.int
        cells.forEachIndexed { i,c ->
            assertEquals(i / units,c.jsonObject["targetIndex"]!!.jsonPrimitive.int)
            assertEquals(i % units,c.jsonObject["unitIndex"]!!.jsonPrimitive.int)
        }
        return cells.map { it.jsonObject["state"]!!.jsonPrimitive.content }
    }
    @Test fun normalDifferentTargetsAndUnits() {
        val (r,d)=executeCase("normal")
        assertEquals(ExecutionStatus.SUCCEEDED,r.status)
        assertEquals(List(4){"LOCAL_COMPLETED"},states(d))
    }
    @Test fun duplicateNamesRemainDifferentCoordinates() {
        val (_,d)=executeCase("duplicate",targets=listOf("A","A"),available=listOf("A"))
        assertEquals(List(4){"LOCAL_COMPLETED"},states(d))
    }
    @Test fun partialFailureKeepsLaterCellsAndAggregate() {
        val (r,d)=executeCase("partial",reject=2)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED,r.errorCode)
        assertEquals(listOf("LOCAL_COMPLETED","LOCAL_FAILED","LOCAL_COMPLETED","LOCAL_COMPLETED"),states(d))
    }
    @Test fun navigationFailureIsProvenNotEntered() {
        val (_,d)=executeCase("navigation",available=listOf("B"))
        assertEquals(listOf("NOT_ATTEMPTED","NOT_ATTEMPTED","LOCAL_COMPLETED","LOCAL_COMPLETED"),states(d))
    }
    @Test fun prePauseRemainsUnknownWithoutReceipt() {
        val (r,d)=executeCase("prepause",pauseAt=0)
        assertEquals(ExecutionStatus.PAUSED,r.status)
        assertEquals(List(4){"UNKNOWN"},states(d))
    }
    @Test fun pauseBeforeFirstSendDoesNotInventObservation() {
        val (r,d)=executeCase("before-send",pauseBeforeSend=true)
        assertEquals(ExecutionStatus.PAUSED,r.status)
        assertEquals(List(4){"UNKNOWN"},states(d))
    }
    @Test fun pauseAfterActionKeepsCompletedCellWithoutReceipt() {
        val (r,d)=executeCase("after-send",pauseAt=1)
        assertEquals(ExecutionStatus.PAUSED,r.status)
        assertEquals(listOf("LOCAL_COMPLETED","UNKNOWN","UNKNOWN","UNKNOWN"),states(d))
    }
    @Test fun exceptionAfterSecondEffectDoesNotEraseFirstOrGuessSecond() {
        val (r,d)=executeCase("exception",interrupt=2)
        assertEquals(ExecutorErrorCodes.STEP_ERROR,r.errorCode)
        assertEquals(listOf("LOCAL_COMPLETED","UNKNOWN","UNKNOWN","UNKNOWN"),states(d))
    }
    @Test fun cancellationRetainsExistingRunnerBehaviorWithoutNewRetry() {
        val (r,d)=executeCase("cancel",interrupt=2,cancel=true)
        // Characterizes existing catch(Throwable), not a newly invented cancellation policy.
        assertEquals(ExecutionStatus.FAILED,r.status)
        assertEquals(ExecutorErrorCodes.STEP_ERROR,r.errorCode)
        assertEquals(listOf("LOCAL_COMPLETED","UNKNOWN","UNKNOWN","UNKNOWN"),states(d))
    }
    @Test fun foregroundFailureClosesOwnershipWithUnknownCells() {
        val (r,d)=executeCase("foreground",foreground=false)
        assertEquals(ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED,r.errorCode)
        assertEquals(List(4){"UNKNOWN"},states(d))
    }
    @Test fun realNormalizationAndValidationBoundaries() {
        val custom = if(type==238) {
            val bean=WeworkMessageBean(238,extras=mapOf("titleList" to JsonArray(listOf(JsonPrimitive("A"))),
                "receivedContent" to JsonPrimitive("""["",7,"t1",null," ","t2"]""")))
            (IntentNormalizer(setOf(238)).normalize(bean) as NormalizedIntent.Valid).intent
        } else CommandIntent.SendMultiMessage(listOf(CommandIntent.OutboundMessage(1,"t1"),CommandIntent.OutboundMessage(9,null)),listOf("A"))
        val (_,d)=executeCase("normalized",customIntent=custom)
        assertEquals(if(type==238) listOf("LOCAL_COMPLETED","LOCAL_COMPLETED") else listOf("LOCAL_COMPLETED","NOT_ATTEMPTED"),states(d))
    }
}
