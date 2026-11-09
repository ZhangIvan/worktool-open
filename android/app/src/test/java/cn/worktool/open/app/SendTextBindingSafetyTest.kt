package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.commands.SendTextExecutor
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.core.task.ActionIntent
import org.junit.Assert.*
import org.junit.Test

class SendTextBindingSafetyTest {
    @Test fun `local mode binding cannot bypass production 203 refusal`() {
        var effects = 0
        val driver = object : UiDriver {
            override fun currentRoot(): UiNode? = error("203 must refuse without reading UI")
            override fun click(node: UiNode): Boolean { effects++; return true }
            override fun inputText(node: UiNode, text: String): Boolean { effects++; return true }
            override fun scroll(node: UiNode, direction: ScrollDirection): Boolean { effects++; return true }
            override fun goBack(): Boolean { effects++; return true }
            override fun sleep(ms: Long) = Unit
            override fun nowMillis() = 0L
        }
        val executor = FeatureExecutorBinding.RunnerActionExecutor(
            CommandRunner(driver, NeverPausedPauseManager()), ExecutorRegistry.defaultP0(), 203)
        val result = executor.execute(ActionIntent(commandType = 203,
            targetRoom = "synthetic-target", content = "synthetic-body"))
        assertFalse(result.success)
        assertEquals(ExecutorErrorCodes.COMMAND_NOT_IMPLEMENTED, result.errorCode)
        assertEquals(SendTextExecutor.BLOCKED_REASON, result.errorReason)
        assertEquals(0, effects)
    }
}
