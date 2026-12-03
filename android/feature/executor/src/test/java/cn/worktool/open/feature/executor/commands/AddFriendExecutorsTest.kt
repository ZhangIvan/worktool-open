/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.Friend
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fixture.AddFriendPageFixture
import cn.worktool.open.feature.executor.fixture.AddCustomerPageFixture
import cn.worktool.open.feature.executor.fixture.RiskRestrictedDialogFixture
import cn.worktool.open.feature.executor.fixture.ContactDetailFixture
import cn.worktool.open.feature.executor.fixture.ContactsFixture
import cn.worktool.open.feature.executor.fixture.GroupSettingsFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 213/220 加好友族执行器场景（docs/10 B2，L1）：
 * 213 添加语义（搜索→发送申请）/ 213 搜索无结果 / 213 修改语义（备注）/
 * 220 群内添加 / 220 成员不在群 / 暂停拦截 / 干跑。
 */
class AddFriendExecutorsTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val clock = FakeClock()
    private val gate = FakePauseGate()

    // ---- 213 ----

    /**
     * 真机 2026-12-03 链：通讯录（「添加客户」）→ FriendAddTabActivity（「搜索手机号添加」）→ 手机号搜索页
     * （m0f + lqs 结果行）→ 资料页（bs7「添加为联系人」）→ 点后：风控弹窗 / 无变化 / 只有「发消息」。
     */
    private fun addWorld(
        searchResults: List<String> = listOf("13010001000"),
        restricted: Boolean = true,
        profileAddable: Boolean = true,
    ): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false, withAddCustomerEntry = true)
        val addCustomer = AddCustomerPageFixture()
        val addPage = AddFriendPageFixture(results = searchResults)
        val profile = ContactDetailFixture(name = "小白", withAddButton = profileAddable)
        val dialog = RiskRestrictedDialogFixture()
        return FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, contacts.addCustomerEntry!!) { push(addCustomer.screen) }
            onClick(addCustomer.screen, addCustomer.phoneSearchText!!) { push(addPage.screen) }
            searchResults.firstOrNull()?.let { phone ->
                onClick(addPage.screen, addPage.resultRows.getValue(phone)) { push(profile.screen) }
            }
            if (restricted && profileAddable) {
                onClick(profile.screen, profile.addFriendNode!!) { push(dialog.screen) }
            }
        }
    }

    private val addIntent = CommandIntent.AddFriendByPhone(
        phone = "13010001000",
        markName = "备注名",
        leavingMsg = "你好，我是机器人~",
    )

    @Test
    fun `213-点添加为联系人被风控拦下则ACTION_REJECTED关弹窗退回不重试`() {
        // 真机 2026-12-03（测试账号未实名）：弹窗 dnb「当前功能暂时被限制…」+「我知道了」；企业微信团队推送「需先进行安全验证」
        val driver = addWorld(restricted = true)
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(addIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(RiskLevel.L1, report.riskLevel)
        assertEquals("send-request", report.errorStepId)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals(
            listOf("open-contacts-tab", "open-add-friend", "open-phone-search", "input-phone", "await-contact-profile", "send-request"),
            report.executedSteps.map { it.id },
        )
        assertEquals("只点一次「添加为联系人」", 1, driver.actionLog.count { it.contains("添加为联系人") })
        assertEquals("关掉风控弹窗", 1, driver.actionLog.count { it.contains("我知道了") })
        assertTrue("退回到带底栏的主界面", driver.actionLog.count { it == "back" } >= 1)
        assertTrue("绝不点「查看详情」", driver.actionLog.none { it.contains("查看详情") })
    }

    @Test
    fun `213-无风控但按钮未变化则VERIFY_FAILED不算发出`() {
        // 点「添加为联系人」后既无风控弹窗、按钮也还在 → 申请没发出；不开表单、不盲点
        val driver = addWorld(restricted = false)
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(addIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("send-request", report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
    }

    @Test
    fun `213-资料页只有发消息则如实失败不点发消息`() {
        // 号码是本企业同事/已是联系人（真机：号码文件里是测试账号自己的号）→ 资料页底部「发消息」
        val driver = addWorld(profileAddable = false)
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(addIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("await-contact-profile", report.errorStepId)
        assertTrue("不点「发消息」", driver.actionLog.none { it.contains("发消息") })
    }

    @Test
    fun `213负例-搜索无结果`() {
        val driver = addWorld(searchResults = emptyList())
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(addIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("input-phone", report.errorStepId)
    }

    @Test
    fun `213修改语义-定位联系人写备注`() {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        // 通讯录直接可见联系人「小白」+ 详情页备注输入
        val contactNode = cn.worktool.open.feature.executor.fake.fakeNode(
            text = "小白",
            cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW,
            clickable = true,
        )
        contacts.screen.root.add(contactNode)
        val detail = ContactDetailFixture(name = "小白", withMarkInput = true)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, contactNode) { push(detail.screen) }
            detail.markConfirm?.let { onClick(detail.screen, it) { pop() } }
        }
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val intent = CommandIntent.AddFriendByPhone(
            phone = "13010001000",
            name = "小白",
            markName = "重点客户",
            tagList = listOf("VIP"),
        )
        val report = CommandRunner(driver, gate).execute(intent, registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(listOf("open-contacts-tab", "open-contact-detail", "write-mark", "confirm-mark"), report.executedSteps.map { it.id })
        assertEquals("重点客户", detail.markInput?.textValue)
    }

    @Test
    fun `213干跑-零动作`() {
        val driver = addWorld()
        val registry = ExecutorRegistry.of(AddFriendByPhoneExecutor(timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(addIntent, registry)
        assertEquals(MessageTypes.ADD_FRIEND_BY_PHONE, dry.commandType)
        assertEquals(0, driver.actionLog.size)
    }

    // ---- 220 ----

    private fun groupWorld(
        members: List<String> = listOf("张三", "李四"),
        restricted: Boolean = true,
        addable: Boolean = true,
    ): Triple<FakeUiDriver, ChatFixture, GroupSettingsFixture> {
        val home = HomeFixture(conversations = listOf("外部群10010"))
        val chat = ChatFixture(title = "外部群10010")
        val settings = GroupSettingsFixture(groupName = "外部群10010", members = members)
        val detail = ContactDetailFixture(name = "张三", withAddButton = addable)
        val dialog = RiskRestrictedDialogFixture()
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("外部群10010")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            settings.memberNodes["张三"]?.let { member ->
                onClick(settings.screen, member) { push(detail.screen) }
            }
            if (restricted && addable) {
                onClick(detail.screen, detail.addFriendNode!!) { push(dialog.screen) }
            }
        }
        return Triple(driver, chat, settings)
    }

    private val groupIntent = CommandIntent.AddFriendByGroup(
        groupName = "外部群10010",
        memberName = "张三",
        leavingMsg = "你好，我是机器人~",
    )

    @Test
    fun `220-点添加为联系人被风控拦下则如实ACTION_REJECTED不重试`() {
        // 真机 2026-12-03（外部群「111」成员右耳资料页）：点「添加为联系人」→ 风控弹窗，不是开表单也不是直发
        val (driver, _, _) = groupWorld(restricted = true)
        val registry = ExecutorRegistry.of(AddFriendByGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(groupIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(RiskLevel.L1, report.riskLevel)
        assertEquals(ExecutorErrorCodes.ACTION_REJECTED, report.errorCode)
        assertEquals("click-add-friend", report.errorStepId)
        assertEquals("open-member-detail 已执行（只读导航）", true, report.executedSteps.any { it.id == "open-member-detail" })
        assertEquals("只点一次「添加为联系人」", 1, driver.actionLog.count { it.contains("添加为联系人") })
        assertEquals("关掉风控弹窗", 1, driver.actionLog.count { it.contains("我知道了") })
    }

    @Test
    fun `220-资料页无添加为联系人按钮则NODE_NOT_FOUND不点发消息`() {
        val (driver, _, _) = groupWorld(restricted = false, addable = false)
        val registry = ExecutorRegistry.of(AddFriendByGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(groupIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("click-add-friend", report.errorStepId)
        assertTrue("不点「发消息」", driver.actionLog.none { it.contains("发消息") })
    }

    @Test
    fun `220负例-成员不在群`() {
        val (driver, _, _) = groupWorld(members = listOf("李四"))
        val registry = ExecutorRegistry.of(AddFriendByGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(groupIntent, registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-member-detail", report.errorStepId)
    }

    @Test
    fun `220暂停拦截-零副作用`() {
        val (driver, _, _) = groupWorld()
        val registry = ExecutorRegistry.of(AddFriendByGroupExecutor(timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(groupIntent, registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
    }

    @Test
    fun `220干跑-零动作`() {
        val (driver, _, _) = groupWorld()
        val registry = ExecutorRegistry.of(AddFriendByGroupExecutor(timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(groupIntent, registry)
        assertEquals(0, driver.actionLog.size)
        assertTrue(dry.plannedSteps.size >= 5)
    }
}
