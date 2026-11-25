package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.CommandExecutor
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.QueryWindowDriverFactory
import cn.worktool.open.feature.executor.runtime.QueryWindowGuard
import cn.worktool.open.feature.executor.runtime.QueryWindowObservation
import cn.worktool.open.feature.executor.runtime.QueryWindowRejection
import cn.worktool.open.feature.executor.runtime.QueryWindowRejected
import cn.worktool.open.feature.executor.runtime.UiDriver
import org.junit.Assert.assertEquals
import org.junit.Test

/** PlanStep.bestEffort（2026-11-25）：尽力而为步不做步前/步后窗口守卫复核。 */
class CommandRunnerBestEffortStepTest {
    private class OneStepExecutor(private val bestEffort: Boolean) : CommandExecutor {
        override val commandType = 503 // 查询族才会开窗口守卫(runner 仅对 502/503/505~508/511 开 guard)
        override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
        override fun buildPlan(intent: CommandIntent) = ExecutionPlan(
            commandType, RiskLevel.L0, target = "", paramsSummary = "",
            steps = listOf(PlanStep("cleanup", "best-effort", bestEffort = bestEffort) { StepOutcome.Success }),
        )
    }

    /** 守卫观测器:首次成功,其后每次抛 WINDOW_CONTEXT_CHANGED(模拟 Back 后窗口切换动画期)。 */
    private fun runner(driver: FakeUiDriver, gate: FakePauseGate): CommandRunner {
        var observations = 0
        return CommandRunner(object : UiDriver by driver, QueryWindowDriverFactory {
            override fun openQueryWindowDriver(): QueryWindowGuard = QueryWindowGuard(driver, {
                if (++observations > 1) throw QueryWindowRejected(QueryWindowRejection.WINDOW_CONTEXT_CHANGED)
                driver.currentRoot()?.let { QueryWindowObservation(it, 1) }
            }, { error("unused") })
        }, gate)
    }

    private fun world(): Triple<FakeUiDriver, FakePauseGate, FakeClock> {
        val clock = FakeClock(); val gate = FakePauseGate()
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        return Triple(FakeUiDriver(clock).apply { show(home.screen) }, gate, clock)
    }

    @Test fun `普通步-步后守卫拒绝即STEP_ERROR`() {
        val (driver, gate, _) = world()
        val report = runner(driver, gate).execute(CommandIntent.GetMyInfo(), ExecutorRegistry.of(OneStepExecutor(false)))
        assertEquals(ExecutionStatus.FAILED, report.status)
    }

    @Test fun `尽力而为步-步后守卫拒绝不影响命令结果`() {
        val (driver, gate, _) = world()
        val report = runner(driver, gate).execute(CommandIntent.GetMyInfo(), ExecutorRegistry.of(OneStepExecutor(true)))
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
    }
}
