package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MePageFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic validation only. These fixtures do not calibrate production selectors or prove device support. */
class MyInfoNameValidationTest {
    private fun checkProfile(name: String?, corp: String? = "Synthetic Corp",
        missingName: Boolean = false, missingCorp: Boolean = false, valid: Boolean = false) {
        val clock = FakeClock()
        val output = RecordingStructuredSink()
        val home = HomeFixture(conversations = listOf("Synthetic conversation"))
        val me = MePageFixture()
        me.nameNode.textValue = name
        me.corpNode.textValue = corp
        if (missingName) me.nameNode.detachFromParent()
        if (missingCorp) me.corpNode.detachFromParent()
        home.screen.root.children.last().add(me.meTab)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, me.meTab) { push(me.screen) }
        }
        val executor = GetMyInfoExecutor(output, timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100))
        val report = CommandRunner(driver, FakePauseGate()).execute(
            CommandIntent.GetMyInfo(), ExecutorRegistry.of(executor))
        if (!valid) {
            // Check absence before status: the old bug publishes a blank profile as success.
            assertTrue("Invalid name must not emit structured data", output.results.isEmpty())
            assertEquals(ExecutionStatus.FAILED, report.status)
            assertEquals(if (missingName) ExecutorErrorCodes.STEP_TIMEOUT else ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        } else {
            assertEquals(ExecutionStatus.SUCCEEDED, report.status)
            val (type, payload) = output.results.single()
            assertEquals(503, type)
            assertEquals(setOf("name", "corporation", "alias", "gender", "job", "phone", "showName", "sumInfo", "workSign"), payload.keys)
            assertEquals("$name ${if (missingCorp) "" else corp.orEmpty()}", payload.getValue("sumInfo").jsonPrimitive.content)
            assertEquals(name, payload.getValue("name").jsonPrimitive.content)
            assertEquals(if (missingCorp) "" else corp.orEmpty(), payload.getValue("corporation").jsonPrimitive.content)
            assertEquals(name, payload.getValue("showName").jsonPrimitive.content)
            for (field in listOf("alias", "gender", "job", "phone", "workSign"))
                assertEquals("", payload.getValue(field).jsonPrimitive.content)
        }
    }

    @Test fun nullNameDoesNotPublish() = checkProfile(null)
    @Test fun emptyNameDoesNotPublish() = checkProfile("")
    @Test fun spacesNameDoesNotPublish() = checkProfile("   ")
    @Test fun mixedWhitespaceNameDoesNotPublish() = checkProfile(" \t\n ")
    @Test fun ideographicSpaceNameDoesNotPublish() = checkProfile("\u3000")
    @Test fun nonBreakingSpaceNameDoesNotPublish() = checkProfile("\u00a0")
    @Test fun missingNameDoesNotPublish() = checkProfile("Synthetic User", missingName = true)
    @Test fun validNameWithEmptyCorpSucceeds() = checkProfile("Synthetic User", corp = "", valid = true)
    @Test fun validNameWithNullCorpSucceeds() = checkProfile("Synthetic User", corp = null, valid = true)
    @Test fun validNameWithMissingCorpSucceeds() = checkProfile("Synthetic User", missingCorp = true, valid = true)
    @Test fun validNameAndCorpSucceed() = checkProfile("Synthetic User", valid = true)
    @Test fun validNamePreservesOriginalWhitespace() = checkProfile(" Synthetic User ", valid = true)
}
