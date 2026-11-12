package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Test-source-only preservation of dormant action regressions, NOT production acceptance.
 * No production switch or validator can bypass the new gate. Existing downstream assertions
 * remain executable here so a later approved implementation cannot silently regress them.
 */
internal fun dormantSendActionsRegistry(vararg executors: CommandExecutor): ExecutorRegistry =
    ExecutorRegistry.of(*executors.map { original ->
        object : CommandExecutor by original {
            override fun buildPlan(intent: CommandIntent): ExecutionPlan {
                val plan=original.buildPlan(intent)
                if (original.commandType !in setOf(205,208,209,218)) return plan
                check(plan.steps.first().id=="require-trusted-send-evidence")
                return ExecutionPlan(plan.commandType,plan.riskLevel,plan.target,plan.paramsSummary,
                    plan.steps.drop(1),cleanup=plan.cleanup)
            }
        }
    }.toTypedArray())

class SendEvidenceAdmissionTest {
    @Test fun actualFullRegistryRejectsAllFourBeforeAnySideEffects() {
        val intents=listOf<CommandIntent>(
            CommandIntent.RelayMessage(listOf("source"),"sender","body",1,listOf("target")),
            CommandIntent.PushMicroDiskImage(listOf("target"),"image"),
            CommandIntent.PushMicroDiskFile(listOf("target"),"file"),
            CommandIntent.PushFile(listOf("target"),"file","https://example.test/file","file"),
        )
        for(intent in intents) {
            val driver=FakeUiDriver(FakeClock())
            val remote=FakeRemoteFiles(setOf("https://example.test/file"))
            val batch=RecordingBatchSink()
            val registry=ExecutorRegistry.defaultFullBatch(testBindings(remoteFiles=remote,batch=batch))
            val runner=CommandRunner(driver,FakePauseGate())
            val report=runner.execute(intent,registry)
            assertEquals(ExecutionStatus.FAILED,report.status)
            assertEquals(ExecutorErrorCodes.VERIFY_FAILED,report.errorCode)
            assertEquals("require-trusted-send-evidence",report.errorStepId)
            assertTrue(report.errorReason.orEmpty().contains("未执行：缺可信发送后验"))
            assertTrue(driver.actionLog.isEmpty())
            assertTrue(remote.fetched.isEmpty())
            assertTrue(batch.batches.isEmpty())
            assertTrue(runner.dryRun(intent,registry).plannedSteps.first().contains("缺可信发送后验"))
            assertTrue(driver.actionLog.isEmpty())
        }
    }
}
