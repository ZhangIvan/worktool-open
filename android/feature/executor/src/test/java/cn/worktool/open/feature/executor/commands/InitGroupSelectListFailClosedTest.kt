/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-4 端侧 fail-closed 落账实装（2026-11-14 WAVE4 AD-3·REC-D4 user-adjudicated
 * 按建议；WAVE5-T2a）：206 selectList 空名单首步拒收（PAYLOAD_INVALID）——
 * catalog Required 与 compat/prevalidate 双面必填、upstream api-23520350 必填，
 * 四面同归「selectList 必填」。此前解析层放行+计划零选人步直建（拉人语义静默
 * 丢失）——本测试为红前绿后对：基线（fbe34b9）上空名单可走到建群确认步。
 */
class InitGroupSelectListFailClosedTest {

    private val clock = FakeClock()
    private val gate = FakePauseGate()
    private val driver = FakeUiDriver(clock)

    @Test
    fun `206空名单首步拒收-PAYLOAD_INVALID零UI动作`() {
        val registry = ExecutorRegistry.of(InitGroupExecutor(timeouts = cn.worktool.open.feature.executor.runtime.StepTimeouts()))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.InitGroup(groupName = "交付群", members = emptyList()),
            registry,
        )
        assertEquals("空名单=载荷不合法（D-4 四面必填）", ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.PAYLOAD_INVALID, report.errorCode)
        assertEquals("首步即拒收（单步计划）", "require-select-list", report.errorStepId)
        assertEquals(1, report.plannedStepIds.size)
        assertEquals("零步执行（拒收步自身不计成功执行）", 0, report.executedSteps.count { it.succeeded })
        assertTrue(
            "拒收原因须指引补名单（REC-D4 口径）",
            report.errorReason.orEmpty().contains("selectList"),
        )
        // 计划构建零企微界面动作：FakeUiDriver 未被触达任何动作（fail-closed 前置）。
        assertTrue("拒收路径零 UI 动作（actionLog 须空）: ${driver.actionLog}", driver.actionLog.isEmpty())
    }

    @Test
    fun `206非空名单不受影响-正常计划`() {
        val registry = ExecutorRegistry.of(InitGroupExecutor(timeouts = cn.worktool.open.feature.executor.runtime.StepTimeouts()))
        val plan = registry.executorFor(206)!!
            .buildPlan(CommandIntent.InitGroup(groupName = "交付群", members = listOf("成员甲", "成员乙")))
        assertTrue(
            "非空名单计划含逐成员选择步（既有语义不变）",
            plan.steps.any { it.id.startsWith("select-member:") },
        )
    }

    @Test
    fun `206只有一人-首步拒收（真机：1 人=开单聊不建群）`() {
        // 2026-11-30 真机实证：发起群聊只选 1 人点「完成」直接开单聊，不建群——端侧 fail-closed。
        val registry = ExecutorRegistry.of(InitGroupExecutor(timeouts = cn.worktool.open.feature.executor.runtime.StepTimeouts()))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.InitGroup(groupName = "交付群", members = listOf("成员甲")),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.PAYLOAD_INVALID, report.errorCode)
        assertEquals("require-enough-members", report.errorStepId)
        assertTrue(driver.actionLog.isEmpty())
    }
}
