package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import org.junit.Assert.*
import org.junit.Test

/** Actual 512/515 first production steps; synthetic visible rows, not stable identities. */
class GroupQueryUniqueNavigationTest {
    private fun step(members: Boolean): PlanStep {
        val sink = RecordingStructuredSink()
        return if (members) GetGroupMemberInfoExecutor(sink)
            .buildPlan(CommandIntent.GetGroupMemberInfo("same")).steps.first()
        else GetGroupNameInfoExecutor(sink)
            .buildPlan(CommandIntent.GetGroupNameInfo("same")).steps.first()
    }

    @Test fun `both production queries reject duplicate visible conversations without click`() {
        for (members in listOf(true, false)) {
            val home = HomeFixture(conversations = listOf("same"))
            val first = home.conversationNodes.getValue("same")
            val second = fakeNode(text = "same", resId = first.viewIdResourceName, cls = TEXT_VIEW, clickable = true)
            home.screen.root.add(second)
            var clicked = 0
            val driver = FakeUiDriver().apply {
                show(home.screen)
                onClick(home.screen, first) { clicked++ }
                onClick(home.screen, second) { clicked++ }
            }
            val result = step(members).action(driver)
            assertTrue(result is StepOutcome.Failure)
            assertEquals(ExecutorErrorCodes.VERIFY_FAILED, (result as StepOutcome.Failure).errorCode)
            assertEquals(0, clicked)
            assertTrue(driver.actionLog.isEmpty())
        }
    }

    @Test fun `both production queries reject duplicate search hits but accept single hit`() {
        for (members in listOf(true, false)) for (duplicate in listOf(true, false)) {
            val home = HomeFixture(conversations = listOf("other"), withSearchEntry = true)
            val search = SearchPageFixture(results = listOf("same"))
            val first = search.resultNodes.getValue("same")
            val second = fakeNode(text = "same", resId = first.viewIdResourceName, cls = TEXT_VIEW, clickable = true)
            var clicked = 0
            val driver = FakeUiDriver().apply {
                show(home.screen)
                onClick(home.screen, home.searchEntryNode!!) { push(search.screen) }
                onClick(search.screen, search.inputNode) {
                    search.resultList.add(first)
                    if (duplicate) search.resultList.add(second)
                }
                onClick(search.screen, first) { clicked++ }
                onClick(search.screen, second) { clicked++ }
            }
            val result = step(members).action(driver)
            if (duplicate) {
                assertTrue(result is StepOutcome.Failure)
                assertEquals(ExecutorErrorCodes.VERIFY_FAILED, (result as StepOutcome.Failure).errorCode)
                assertEquals(0, clicked)
            } else {
                assertTrue(result is StepOutcome.Success)
                assertEquals(1, clicked)
            }
        }
    }

    @Test fun `default callers retain existing first match behavior`() {
        val home = HomeFixture(conversations = listOf("same"))
        val first = home.conversationNodes.getValue("same")
        home.screen.root.add(fakeNode(text = "same", resId = first.viewIdResourceName, cls = TEXT_VIEW, clickable = true))
        val chat = FakeScreen(
            name = "chat",
            root = fakeNode(cls = VIEW_GROUP) {
                add(fakeNode(text = "same", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW, clickable = true))
            },
        )
        val driver = FakeUiDriver().apply {
            show(home.screen)
            home.conversationNodes["same"]?.let { onClick(home.screen, it) { push(chat) } }
        }
        assertTrue(CommonSteps.openConversation(WeworkScreenRules(), "same").action(driver) is StepOutcome.Success)
    }
}
