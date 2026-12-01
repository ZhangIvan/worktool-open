/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.InitGroupWorld
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 206 INIT_GROUP 执行器场景（每执行器 ≥5：成功/节点缺失/超时/暂停/干跑）。
 * FR-53：建群 = L1 风险级（清单明列）。
 */
class InitGroupExecutorTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val registry = ExecutorRegistry.of(InitGroupExecutor(timeouts = timeouts))

    private fun runner(world: InitGroupWorld) = CommandRunner(world.driver, world.gate)

    private fun intent(world: InitGroupWorld, members: List<String> = listOf("张三", "李四")) = CommandIntent.InitGroup(
        groupName = world.groupName,
        members = members,
    )

    // ---- ① 成功（2026-11-30 真机形态：选人 → 完成直接建群 → 群设置改名） ----

    @Test
    fun `成功-勾选两人完成后直接建群并在群设置改群名`() {
        val world = InitGroupWorld(groupName = "客户交付群")
        val report = runner(world).execute(intent(world), registry)

        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(0, report.errorCode)
        assertEquals("建群应为 L1 风险级（FR-53）", RiskLevel.L1, report.riskLevel)
        assertEquals(
            listOf(
                "open-create-menu", "choose-init-group",
                "select-member:张三", "select-member:李四",
                "confirm-create", "verify-group-created",
                "rename-group", "verify-group-renamed",
            ),
            report.executedSteps.map { it.id },
        )
        assertEquals(listOf("张三", "李四"), world.selected)
        assertEquals("群名已写入编辑页并回写", "客户交付群", world.nameInput.textValue)
        assertEquals("客户交付群", world.nameValue.textValue)
        assertEquals("回到聊天页", world.chatAfterCreate.screen.name, world.driver.current?.name)
    }

    @Test
    fun `成员分散在通讯录与机器人两个子列表-回顶层再进另一个入口`() {
        val world = InitGroupWorld(groupName = "群聊(3)", contacts = listOf("张三"), bots = listOf("嘻嘻哈哈"))
        val report = runner(world).execute(intent(world, listOf("张三", "嘻嘻哈哈")), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(listOf("张三", "嘻嘻哈哈"), world.selected)
        assertTrue("默认群名不改名", report.executedSteps.none { it.id == "rename-group" })
    }

    @Test
    fun `只选一人-首步拒收不建群（真机：1 人=开单聊）`() {
        val world = InitGroupWorld()
        val report = runner(world).execute(intent(world, listOf("张三")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.PAYLOAD_INVALID, report.errorCode)
        assertEquals("require-enough-members", report.errorStepId)
        assertEquals(0, world.driver.actionLog.size)
    }

    // ---- ② 节点缺失 ----

    @Test
    fun `节点缺失-成员两个子列表都没有则该步失败且未建群`() {
        val world = InitGroupWorld(missingMembers = setOf("李四"))
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("select-member:李四", report.errorStepId)
        assertEquals("未走到确认建群步骤", 0, report.executedSteps.count { it.id == "confirm-create" })
        assertTrue("未进入新群聊天页", world.driver.current !== world.chatAfterCreate.screen)
    }

    @Test
    fun `节点缺失-主界面无加号入口则首步失败`() {
        val world = InitGroupWorld(withPlusButton = false)
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-create-menu", report.errorStepId)
    }

    @Test
    fun `勾选未计数-点成员行后底栏不是完成n-如实失败不建群`() {
        val world = InitGroupWorld(selectionCounted = false)
        val report = runner(world).execute(intent(world), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals("select-member:张三", report.errorStepId)
        assertTrue("未进入新群聊天页", world.driver.current !== world.chatAfterCreate.screen)
    }

    @Test
    fun `选人页两人同名-歧义不猜-零勾选`() {
        // 审计 12-01（高）：与 225 同类——同名取先序第一个会把另一个人拉进群，且「完成(n)」计数照样通过
        val world = InitGroupWorld()
        val twin = fakeNode(cls = VIEW_GROUP, clickable = true) { add(fakeNode(text = "李四", cls = TEXT_VIEW, clickable = false)) }
        world.contactsList.root.add(twin) // 企业通讯录里再放一个「李四」
        var twinClicked = 0
        world.driver.onClick(world.contactsList, twin) { twinClicked += 1 }
        val report = runner(world).execute(intent(world), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("select-member:李四", report.errorStepId)
        assertEquals("同名两行都不得点", 0, twinClicked + world.driver.actionLog.count { it.startsWith("click(") && it.contains("李四") })
        assertEquals("未建群", 0, world.driver.actionLog.count { it.startsWith("click(") && it.contains("完成(") })
    }

    @Test
    fun `名单有重复-首步拒收零动作`() {
        val world = InitGroupWorld()
        val report = runner(world).execute(intent(world, listOf("张三", "张三")), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.PAYLOAD_INVALID, report.errorCode)
        assertEquals("require-unique-members", report.errorStepId)
        assertEquals(0, world.driver.actionLog.size)
    }

    // ---- ③ 超时 ----

    @Test
    fun `超时-加号点击后菜单不出现则等待超时`() {
        val world = InitGroupWorld(menuOpens = false)
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_TIMEOUT, report.errorCode)
        assertEquals("choose-init-group", report.errorStepId)
        assertTrue(world.clock.now >= timeouts.awaitNodeMs)
    }

    @Test
    fun `群名确定受理但未回写-如实 VERIFY_FAILED`() {
        val world = InitGroupWorld(renameEffective = false)
        val report = runner(world).execute(intent(world), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals("verify-group-renamed", report.errorStepId)
    }

    // ---- ④ 暂停拦截（FR-52） ----

    @Test
    fun `暂停拦截-执行前已暂停则零副作用返回PAUSED`() {
        val world = InitGroupWorld()
        world.gate.paused = true
        world.gate.source = "auto-breaker"
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(ExecutorErrorCodes.PAUSED_BY_USER_TAKEOVER, report.errorCode)
        assertEquals("auto-breaker", report.pausedBySource)
        assertEquals(0, world.driver.actionLog.size)
        assertEquals(0, report.executedSteps.size)
        assertEquals("计划步骤全部跳过（默认世界：2 选人 + 改名 = 8 步）", 8, report.skippedStepIds.size)
    }

    // ---- ⑤ 干跑（FR-54） ----

    @Test
    fun `干跑-逐成员步骤出现在报告中且零界面动作`() {
        val world = InitGroupWorld()
        val dry = runner(world).dryRun(intent(world), registry)

        assertEquals(RiskLevel.L1, dry.riskLevel)
        assertEquals(world.groupName, dry.target)
        assertTrue(dry.paramsSummary.contains("members=2"))
        assertTrue("干跑报告逐条列出拉人对象", dry.plannedSteps.any { it.contains("select-member:张三") })
        assertTrue(dry.plannedSteps.any { it.contains("select-member:李四") })
        assertEquals(0, world.driver.actionLog.size)
        assertTrue("未勾选任何人", world.selected.isEmpty())
    }

    @Test
    fun `干跑-群名等于默认名则计划中无改名步骤`() {
        val world = InitGroupWorld(groupName = "群聊(3)")
        val dry = runner(world).dryRun(intent(world), registry)
        assertTrue(dry.plannedSteps.none { it.contains("rename-group") })
        assertEquals(6, dry.plannedSteps.size)
    }
}
