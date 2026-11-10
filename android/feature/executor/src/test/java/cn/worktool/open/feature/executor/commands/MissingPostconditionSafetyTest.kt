package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.fake.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.Assert.*
import org.junit.Test

class MissingPostconditionSafetyTest {
    private fun driver(root: UiNode?, back: Boolean = true): UiDriver = object : UiDriver by FakeUiDriver() {
        override fun currentRoot(): UiNode? = root
        override fun goBack() = back
    }
    private fun checks(): List<Pair<PlanStep, UiNode>> = listOf(
        DismissGroupExecutor().buildPlan(CommandIntent.DismissGroup("target")).steps.last() to
            fakeNode(resId="com.tencent.wework:id/db5", cls="androidx.recyclerview.widget.RecyclerView"),
        ExitGroupExecutor().buildPlan(CommandIntent.ExitGroup("target")).steps.last() to
            fakeNode(resId="com.tencent.wework:id/db5", cls="androidx.recyclerview.widget.RecyclerView"),
        DeleteContactExecutor().buildPlan(CommandIntent.DeleteContact("target")).steps.last() to
            fakeNode(resId="com.tencent.wework:id/l_8"),
    )
    @Test fun unavailableWrongOrAmbiguousPageCannotProveAbsence() {
        checks().forEach { (step, list) ->
            assertTrue(step.action(driver(null)) is StepOutcome.Failure)
            assertTrue(step.action(driver(fakeNode())) is StepOutcome.Failure)
            assertTrue(step.action(driver(list, false)) is StepOutcome.Failure)
        }
    }
    @Test fun emptyShellLoadingAndOtherPageNeverProveTargetDeletion() {
        checks().forEach { (step, list) ->
            assertTrue(step.action(driver(list)) is StepOutcome.Failure)
            (list as FakeExecutorNode).add(fakeNode(text="加载中"))
            assertTrue(step.action(driver(list)) is StepOutcome.Failure)
            list.add(fakeNode(text="unrelated-other-page-person"))
            assertTrue(step.action(driver(list)) is StepOutcome.Failure)
        }
    }
    @Test fun missingRequestRootFailsBothReadingAndFinalVerification() {
        val p=PassFriendExecutor().buildPlan(CommandIntent.PassFriend())
        assertTrue(p.steps.first { it.id == "accept-request-1" }.action(driver(null)) is StepOutcome.Failure)
        assertTrue(p.steps.last().action(driver(null)) is StepOutcome.Failure)
        assertTrue(p.steps.last().action(driver(fakeNode())) is StepOutcome.Failure)
    }
    @Test fun batchSelectionNeverPublishesSuccessBeforePostcondition() {
        for (state in listOf("missing", "empty", "loading", "other-page")) {
            val sink=RecordingBatchSink()
            val plan=DeleteSingleDirectionalContactExecutor(sink).buildPlan(CommandIntent.DeleteSingleDirectionalContact(listOf("target")))
            val selectable=fakeNode(text="target",clickable=true)
            val selectDriver=object: UiDriver by driver(selectable) { override fun click(node:UiNode)=true }
            plan.steps.first{it.id=="select-target"}.action(selectDriver)
            plan.steps.first{it.id=="record-target"}.action(selectDriver)
            assertTrue(sink.batches.isEmpty())
            val root=if(state != "missing") fakeNode(resId="com.tencent.wework:id/my_customers_container",cls="android.view.ViewGroup") else null
            if (state == "loading") root!!.add(fakeNode(text="加载中"))
            if (state == "other-page") root!!.add(fakeNode(text="unrelated-person"))
            plan.steps.first{it.id=="verify-batch-deleted"}.action(driver(root))
            val outcome=plan.steps.last().action(driver(root))
            assertFalse(sink.batches.single().second.single().succeeded)
            assertTrue(outcome is StepOutcome.Failure)
        }
    }
}
