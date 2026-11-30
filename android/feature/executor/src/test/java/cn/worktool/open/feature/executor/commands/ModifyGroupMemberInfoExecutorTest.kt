/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fixture.MemberDetailFixture
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.GroupSettingsFixture
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fixture.MemberInfoWorld
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 225 MODIFY_GROUP_MEMBER_INFO 执行器场景（每执行器 ≥5：成功/节点缺失/超时/暂停/干跑）。
 * FR-53：改备注/标签未列入 L1/L2 清单 → L0。
 */
class ModifyGroupMemberInfoExecutorTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val registry = ExecutorRegistry.of(ModifyGroupMemberInfoExecutor(timeouts = timeouts))

    private fun runner(world: MemberInfoWorld) = CommandRunner(world.driver, world.gate)

    private fun intent(world: MemberInfoWorld) = CommandIntent.ModifyGroupMemberInfo(
        targetGroup = world.targetGroup,
        memberName = world.memberName,
        markName = "重点客户-王五",
        tagList = listOf("VIP", "已交付"),
    )

    // ---- ① 成功 ----

    @Test
    fun `成功-定位成员改备注设标签全步骤走通`() {
        val world = MemberInfoWorld()
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(0, report.errorCode)
        assertEquals(RiskLevel.L0, report.riskLevel)
        assertEquals(
            listOf(
                "open-conversation", "await-chat-ready", "open-group-settings",
                "open-member", "edit-member-mark", "set-member-tags",
                "confirm-member-edit", "verify-mark-saved", "back-to-chat",
            ),
            report.executedSteps.map { it.id },
        )
        assertEquals("备注已写入", "重点客户-王五", world.memberDetail.markInput?.textValue)
        assertEquals("标签已写入", "VIP,已交付", world.memberDetail.tagInput?.textValue)
    }

    @Test
    fun `真机形态-详情页无输入框-点「设置备注和描述」行进二级页-保存后两步返回聊天页`() {
        // 2026-11-30 真机树：ContactDetailBaseContentActivity 只有不可点文字「设置备注和描述」（可点的是外层 RelativeLayout），
        // 二级页 ContactRemarkColleagueEditActivity = EditText d67（预填显示名）+ 右上「保存」。
        val world = MemberInfoWorld(withMarkInput = false, withConfirm = false, membersInGroup = null)
        val entryText = fakeNode(text = "设置备注和描述", cls = TEXT_VIEW, clickable = false)
        val entryRow = fakeNode(cls = VIEW_GROUP, clickable = true) { add(entryText) }
        world.memberDetail.screen.root.add(entryRow)
        val markInput = fakeNode(resId = "com.tencent.wework:id/d67", text = "王五", cls = EDIT_TEXT, editable = true)
        val save = fakeNode(resId = "com.tencent.wework:id/o70", text = "保存", cls = TEXT_VIEW, clickable = true)
        val editor = FakeScreen("member-remark-editor", fakeNode(cls = VIEW_GROUP) { add(markInput); add(save) })
        val saved = FakeScreen("member-detail-saved", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "重点客户-王五", cls = TEXT_VIEW)); add(fakeNode(text = "王五", cls = TEXT_VIEW)) })
        world.driver.onClick(world.memberDetail.screen, entryRow) { push(editor) }
        world.driver.onClick(editor, save) { pop(); push(saved) }
        val report = runner(world).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = world.memberName, markName = "重点客户-王五", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(
            listOf("open-conversation", "await-chat-ready", "open-group-settings", "open-member", "edit-member-mark", "confirm-member-edit", "verify-mark-saved", "back-to-chat"),
            report.executedSteps.map { it.id },
        )
        assertEquals("备注已写入（替换预填的显示名）", "重点客户-王五", markInput.textValue)
        assertTrue("点的是可点行而不是不可点文字", world.driver.actionLog.any { it.startsWith("click(") && it.contains("RelativeLayout") || it.startsWith("click(") && it.contains("ViewGroup") })
        assertEquals("savedDetail → 成员详情 → 群设置 → 聊天页：三次返回", 3, world.driver.actionLog.count { it == "back" })
        assertEquals(world.chat.screen.name, world.driver.current?.name)
    }

    @Test
    fun `机器人成员-详情页既无输入框也无备注入口-如实失败不乱点`() {
        val world = MemberInfoWorld(withMarkInput = false, withConfirm = false)
        val before = world.driver.actionLog.size
        val report = runner(world).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = world.memberName, markName = "x", tagList = emptyList()),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_TIMEOUT, report.errorCode)
        assertEquals("edit-member-mark", report.errorStepId)
        assertTrue(world.driver.actionLog.drop(before).none { it.startsWith("click(") && it.contains("设置备注") })
    }

    @Test
    fun `成员格子受理却打开了别人的页-拒绝改写如实失败`() {
        // 2026-11-30 真机实证：网格重排瞬间点到相邻格子。开错页就是改错人——必须看到该成员的名字才继续。
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        val chat = ChatFixture(title = "外部群测试群")
        val settings = GroupSettingsFixture(groupName = "外部群测试群", members = listOf("王五", "赵六"))
        val other = MemberDetailFixture(memberName = "赵六", withMarkInput = true, withConfirm = true)
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群测试群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            onClick(settings.screen, settings.memberNodes.getValue("王五")) { push(other.screen) } // 点王五却开了赵六的页
        }
        val report = CommandRunner(driver, FakePauseGate()).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = "外部群测试群", memberName = "王五", markName = "x", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.FAILED, report.status)
        assertEquals("open-member", report.errorStepId)
        assertTrue("不得到达 edit 步", report.executedSteps.none { it.id == "edit-member-mark" })
        assertEquals("别人的备注框不得被写", null, other.markInput?.textValue)
    }

    @Test
    fun `长备注在格子里被截断-用前缀唯一命中定位-页面上按同一规则核对`() {
        // 2026-11-30 真机：格子标签 "[WT-E2E] 225 复验 1130"（后半截被无障碍树截掉）；详情页显示完整备注
        val world = MemberInfoWorld(membersInGroup = listOf("重点客户-王五-非常长的备注文本", "赵六"))
        val truncated = "[WT-E2E] 225 复验 1130"
        val gridLabel = world.settings.memberNodes.getValue("重点客户-王五-非常长的备注文本")
        // 真机形态：网格标签被无障碍树截断、详情页显示完整备注——调用方传的是截断标签的前缀
        gridLabel.textValue = "$truncated-153349"
        val remarkLine = fakeNode(text = "$truncated-153349", cls = TEXT_VIEW)
        world.memberDetail.screen.root.add(remarkLine)
        world.driver.onClick(world.settings.screen, gridLabel) { push(world.memberDetail.screen) }
        val report = runner(world).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = truncated, markName = "重点客户-王五", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals("重点客户-王五", world.memberDetail.markInput?.textValue)
    }

    @Test
    fun `前缀命中不唯一-不猜-如实失败`() {
        val world = MemberInfoWorld(membersInGroup = listOf("重点客户-王五-A", "重点客户-王五-B"))
        val report = runner(world).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = "重点客户-王五", markName = "x", tagList = emptyList()),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-member", report.errorStepId)
        assertTrue("歧义时不得点击任何格子", world.driver.actionLog.none { it.startsWith("click(") && (it.contains("重点客户-王五-A") || it.contains("重点客户-王五-B")) })
    }

    @Test
    fun `两个成员标签同名-精确命中不唯一-不猜不点`() {
        // 审计二轮（高）：截断后同名 / 本就同名 → 此前取先序第一个并写穿
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        val chat = ChatFixture(title = "外部群测试群")
        val settings = GroupSettingsFixture(groupName = "外部群测试群", members = listOf("赵六"))
        val twinA = fakeNode(text = "王五", cls = TEXT_VIEW, clickable = true)
        val twinB = fakeNode(text = "王五", cls = TEXT_VIEW, clickable = true)
        settings.screen.root.add(twinA) // GroupSettingsFixture.members 会按名去重，同名格子手工加
        settings.screen.root.add(twinB)
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群测试群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
        }
        val report = CommandRunner(driver, FakePauseGate()).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = "外部群测试群", memberName = "王五", markName = "x", tagList = emptyList()),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-member", report.errorStepId)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertTrue("同名不得点击任何格子", driver.actionLog.none { it.startsWith("click(") && it.contains("王五") })
    }

    @Test
    fun `成员格子受理但不导航-补点一次后进页`() {
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        val chat = ChatFixture(title = "外部群测试群")
        val settings = GroupSettingsFixture(groupName = "外部群测试群", members = listOf("王五", "赵六"))
        val detail = MemberDetailFixture(memberName = "王五")
        val saved = FakeScreen("member-detail-saved", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "重点客户-王五", cls = TEXT_VIEW)); add(fakeNode(text = "王五", cls = TEXT_VIEW)) })
        var n = 0
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群测试群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            onClick(settings.screen, settings.memberNodes.getValue("王五")) { if (n++ == 0) Unit else push(detail.screen) } // 第 1 次受理不动
            onClick(detail.screen, detail.confirmNode!!) { pop(); push(saved) }
        }
        val world = MemberInfoWorld()
        val report = CommandRunner(driver, world.gate).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = world.memberName, markName = "重点客户-王五", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertTrue("补点后到达 edit", report.executedSteps.any { it.id == "edit-member-mark" })
        assertEquals("格子共点两次（初次 + 补点）", 2, driver.actionLog.count { it.startsWith("click(") && it.contains("王五") })
    }

    @Test
    fun `成员格子受理但始终不导航-补点后仍不是本人页-拒绝改写零写入`() {
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        val chat = ChatFixture(title = "外部群测试群")
        val settings = GroupSettingsFixture(groupName = "外部群测试群", members = listOf("王五", "赵六"))
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群测试群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            // 点格子：受理但什么都不发生（停在群设置页——页面上有「查看全部群成员」和同名标签）
        }
        val report = CommandRunner(driver, FakePauseGate()).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = "外部群测试群", memberName = "王五", markName = "x", tagList = emptyList()),
            registry,
        )
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-member", report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue("不得到达 edit", report.executedSteps.none { it.id == "edit-member-mark" })
        assertEquals("格子恰好点两次（初次 + 补点），不多点", 2, driver.actionLog.count { it.startsWith("click(") && it.contains("王五") })
    }

    @Test
    fun `保存受理但详情页未显示新备注-如实 VERIFY_FAILED`() {
        // 审计二轮（中）：成功判据是写入后验，不是「保存」点击受理
        val home = HomeFixture(conversations = listOf("外部群测试群"))
        val chat = ChatFixture(title = "外部群测试群")
        val settings = GroupSettingsFixture(groupName = "外部群测试群", members = listOf("王五", "赵六"))
        val detail = MemberDetailFixture(memberName = "王五")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群测试群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            onClick(settings.screen, settings.memberNodes.getValue("王五")) { push(detail.screen) }
            onClick(detail.screen, detail.confirmNode!!) { pop() } // 受理、回到群设置页，但没有新备注
        }
        val world = MemberInfoWorld()
        val report = CommandRunner(driver, world.gate).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = "外部群测试群", memberName = "王五", markName = "重点客户-王五", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.FAILED, report.status)
        assertEquals("verify-mark-saved", report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
    }

    @Test
    fun `备注已写入但回不到群聊页-仍算成功`() {
        // 审计二轮（中）：归位失败不改判
        val world = MemberInfoWorld()
        val other = FakeScreen("somewhere-else", fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "别的页面", cls = TEXT_VIEW)) })
        world.driver.onClick(world.memberDetail.screen, world.memberDetail.confirmNode!!) { pop(); push(world.savedDetail); push(other); push(other) }
        val report = runner(world).execute(
            CommandIntent.ModifyGroupMemberInfo(targetGroup = world.targetGroup, memberName = world.memberName, markName = "重点客户-王五", tagList = emptyList()),
            registry,
        )
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertTrue(report.executedSteps.any { it.id == "verify-mark-saved" })
        assertTrue("按满有界返回次数后停手", world.driver.actionLog.count { it == "back" } <= 4)
    }

    // ---- ② 节点缺失 ----

    @Test
    fun `节点缺失-群内无目标成员则定位失败`() {
        val world = MemberInfoWorld(membersInGroup = listOf("赵六"))
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-member", report.errorStepId)
        assertEquals("备注未被写入", null, world.memberDetail.markInput?.textValue)
    }

    // ---- ③ 超时 ----

    @Test
    fun `超时-成员详情无备注输入框则等待超时`() {
        val world = MemberInfoWorld(withMarkInput = false)
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.STEP_TIMEOUT, report.errorCode)
        assertEquals("edit-member-mark", report.errorStepId)
        assertTrue(world.clock.now >= timeouts.awaitNodeMs)
    }

    // ---- ④ 暂停拦截（FR-52） ----

    @Test
    fun `暂停拦截-执行前已暂停则零副作用返回PAUSED`() {
        val world = MemberInfoWorld()
        world.gate.paused = true
        world.gate.source = "console"
        val report = runner(world).execute(intent(world), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(ExecutorErrorCodes.PAUSED_BY_USER_TAKEOVER, report.errorCode)
        assertEquals("console", report.pausedBySource)
        assertEquals(0, world.driver.actionLog.size)
        assertEquals(0, report.executedSteps.size)
        assertEquals("verify-mark-saved 加入后 9 步", 9, report.skippedStepIds.size)
    }

    // ---- ⑤ 干跑（FR-54） ----

    @Test
    fun `干跑-报告含成员与标签且零界面动作`() {
        val world = MemberInfoWorld()
        val dry = runner(world).dryRun(intent(world), registry)

        assertEquals(RiskLevel.L0, dry.riskLevel)
        assertEquals("${world.targetGroup}/${world.memberName}", dry.target)
        assertTrue(dry.paramsSummary.contains("member=王五"))
        assertTrue(dry.plannedSteps.any { it.startsWith("edit-member-mark:") && it.contains("重点客户-王五") })
        assertTrue(dry.plannedSteps.any { it.startsWith("set-member-tags:") && it.contains("VIP") })
        assertEquals(0, world.driver.actionLog.size)
        assertEquals(null, world.memberDetail.markInput?.textValue)
    }
}
