package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.fixture.CalendarMeetingFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic screens exercise production collection and detail-selection steps. */
class MeetingSelectionSafetyTest {
    @Test fun duplicateCurrentPageCannotSelectUniqueNamesakeElsewhere() {
        val sink = RecordingStructuredSink()
        val plan = GetMeetingInfoExecutor(sink).buildPlan(CommandIntent.GetMeetingInfo("2026-11-05"))
        val unique = CalendarMeetingFixture(listOf("same-name"))
        val duplicate = CalendarMeetingFixture(listOf("same-name"))
        duplicate.listContainer.add(fakeNode(text = "same-name", resId = "com.tencent.wework:id/meeting_item_name", cls = "android.widget.TextView", clickable = true))
        val fake = FakeUiDriver().apply { show(unique.screen) }
        assertEquals(StepOutcome.Success, plan.steps.first { it.id == "collect-meetings-1" }.action(fake))
        fake.show(duplicate.screen)
        var scrolls = 0
        var clicks = 0
        val driver = object : UiDriver by fake {
            override fun scroll(node: UiNode, direction: ScrollDirection): Boolean {
                scrolls++; fake.show(unique.screen); return true
            }
            override fun click(node: UiNode): Boolean { clicks++; return true }
        }
        val result = plan.steps.last().action(driver)
        assertTrue(result is StepOutcome.Failure)
        assertEquals(0, scrolls)
        assertEquals(0, clicks)
        assertTrue(sink.results.isEmpty())
    }

    @Test fun changedPageAfterLocateDoesNotClickOldNode() {
        val sink = RecordingStructuredSink()
        val plan = GetMeetingInfoExecutor(sink).buildPlan(CommandIntent.GetMeetingInfo("2026-11-05"))
        val original = CalendarMeetingFixture(listOf("same-name"))
        val changed = CalendarMeetingFixture(listOf("same-name", "different-row"))
        val fake = FakeUiDriver().apply { show(original.screen) }
        assertEquals(StepOutcome.Success, plan.steps.first { it.id == "collect-meetings-1" }.action(fake))
        var reads = 0
        var clicks = 0
        val driver = object : UiDriver by fake {
            override fun currentRoot(): UiNode? = if (++reads == 1) original.screen.root else changed.screen.root
            override fun click(node: UiNode): Boolean { clicks++; return false }
        }
        val result = plan.steps.last().action(driver)
        assertTrue(result is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, (result as StepOutcome.Failure).errorCode)
        assertEquals(0, clicks)
        assertTrue(sink.results.isEmpty())
    }
}
