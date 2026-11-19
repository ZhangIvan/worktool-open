package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.commands.RobotConfigUpdatedExecutor
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.Assert.assertEquals
import org.junit.Test

class RobotConfigRefreshProbeTest {
    @Test fun unconfiguredProductionExecutorCannotReportConfigurationApplied() {
        // 未配置（无活动会话凭据）的生产端口装配：拉取不可达→诚实失败（新实现
        // 替代旧恒 false 单例后，探针语义不变——未配置不得报已应用）。
        val unconfigured = DevicePortImpls.AppConfig(
            applyRuntimeWindow = { _, _, _, _ -> false },
            persistedRuntimeWindow = { null },
            authorization = { null },
        )
        val registry = ExecutorRegistry.of(RobotConfigUpdatedExecutor(unconfigured))
        val driver = object : UiDriver {
            override fun currentRoot(): UiNode? = error("307 must not access UI")
            override fun click(node: UiNode): Boolean = error("307 must not act on UI")
            override fun inputText(node: UiNode, text: String): Boolean = error("307 must not act on UI")
            override fun scroll(node: UiNode, direction: ScrollDirection): Boolean = error("307 must not act on UI")
            override fun goBack(): Boolean = error("307 must not act on UI")
            override fun sleep(ms: Long) = Unit
            override fun nowMillis(): Long = 0
        }
        val report = CommandRunner(driver, NeverPausedPauseManager())
            .execute(CommandIntent.RobotConfigUpdated(), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("完整配置未应用（保持旧配置，无自动重试帧）", report.errorReason)
    }
}
