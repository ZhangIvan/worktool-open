/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fixture.ContactsFixture
import cn.worktool.open.feature.executor.fixture.GroupDetailFixture
import cn.worktool.open.feature.executor.fixture.GroupQrFixture
import cn.worktool.open.feature.executor.fixture.GroupSettingsFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.MyCustomersFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 504/507/508 群·好友查询族执行器场景（docs/10 B2，L0）：
 * 504 主动群二维码（自拟兼容面）/ 504 入口缺失 / 507 我的客户分页全量 /
 * 507 入口缺失 / 508 群列表+逐群详情推送 / 暂停拦截 / 干跑。
 */
class GroupQueryExecutorsTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val clock = FakeClock()
    private val gate = FakePauseGate()
    private val structured = RecordingStructuredSink()

    // ---- 504 ----

    private fun qrWorld(withQrEntry: Boolean = true): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("测试群01"))
        val chat = ChatFixture(title = "测试群01")
        val settings = GroupSettingsFixture(groupName = "测试群01", members = listOf("张三"))
        val qr = GroupQrFixture(withEntry = withQrEntry)
        qr.qrEntry?.let { settings.screen.root.add(it) }
        return FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群01")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            qr.qrEntry?.let { entry -> onClick(settings.screen, entry) { push(qr.qrScreen) } }
        }
    }

    @Test fun wrongDetailTitleCannotBeAttributedToRequestedGroup() {
        val home=HomeFixture(conversations=listOf("synthetic"))
        val contacts=ContactsFixture(withNewFriendsEntry=false,withGroupChatEntry=true)
        val groups=cn.worktool.open.feature.executor.fixture.GroupListFixture(pages=listOf(listOf("requested")),itemClickable=true)
        val wrong=GroupDetailFixture(groupName="different",owner="private-wrong-owner")
        val driver=FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen,home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen,contacts.groupChatEntry!!) { push(groups.screen) }
            onClick(groups.screen,groups.listContainer.children.single()) { push(wrong.screen) }
            onScrollResult(groups.screen,groups.listContainer) { false }
        }
        val report=CommandRunner(driver,gate).execute(CommandIntent.GetAllGroupInfo(1),ExecutorRegistry.of(GetAllGroupInfoExecutor(structured,timeouts=timeouts)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false),structured.results.single().second["succeeded"])
        assertTrue(structured.results.none { it.second.toString().contains("private-wrong-owner") })
    }

    @Test fun replacementPageReadsEarlierItemBeforeScrolling() {
        val home=HomeFixture(conversations=listOf("synthetic"))
        val contacts=ContactsFixture(withNewFriendsEntry=false,withGroupChatEntry=true)
        val groups=cn.worktool.open.feature.executor.fixture.GroupListFixture(pages=listOf(listOf("first")),itemClickable=true)
        val second=cn.worktool.open.feature.executor.fake.fakeNode(text="second",resId="com.tencent.wework:id/group_list_item_name",clickable=true)
        val detail=GroupDetailFixture(groupName="second",owner="synthetic-owner")
        var moved=false
        val driver=FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen,home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen,contacts.groupChatEntry!!) { push(groups.screen) }
            onClick(groups.screen,groups.listContainer.children.single()) { push(GroupDetailFixture(groupName="first",owner="first-owner").screen) }
            onScrollResult(groups.screen,groups.listContainer) {
                if(moved) false else {
                    moved=true;groups.listContainer.children.toList().forEach { it.detachFromParent() }
                    groups.listContainer.add(second)
                    onClick(groups.screen,second) { push(detail.screen) }
                    true
                }
            }
        }
        val report=CommandRunner(driver,gate).execute(CommandIntent.GetAllGroupInfo(1),ExecutorRegistry.of(GetAllGroupInfoExecutor(structured,timeouts=timeouts)))
        assertEquals(ExecutionStatus.SUCCEEDED,report.status)
        assertEquals(2,structured.results.size)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("first-owner"),structured.results.first().second["groupOwner"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("first"),structured.results.first().second["groupName"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("second"),structured.results.last().second["groupName"])
    }

    @Test fun duplicateGroupNamesRemainTwoFailedObservationsWithoutChoosingTarget() {
        val home=HomeFixture(conversations=listOf("synthetic"))
        val contacts=ContactsFixture(withNewFriendsEntry=false,withGroupChatEntry=true)
        val groups=cn.worktool.open.feature.executor.fixture.GroupListFixture(pages=listOf(listOf("same","same")),itemClickable=true)
        val driver=FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen,home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen,contacts.groupChatEntry!!) { push(groups.screen) }
            onScrollResult(groups.screen,groups.listContainer) { groups.appendNextPage() }
        }
        val report=CommandRunner(driver,gate).execute(CommandIntent.GetAllGroupInfo(1),ExecutorRegistry.of(GetAllGroupInfoExecutor(structured,timeouts=timeouts)))
        assertEquals(ExecutionStatus.FAILED,report.status)
        assertEquals(2,structured.results.size)
        assertEquals(listOf("0","1"),structured.results.map { it.second["resultItemIndex"].toString() })
        assertTrue(structured.results.all { it.first==501 && it.second["succeeded"].toString()=="false" })
    }

    @Test fun legacy508DoesNotNavigateOrPublish() {
        val driver = customersWorld(listOf(listOf("synthetic")))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllGroupInfo(), ExecutorRegistry.of(GetAllGroupInfoExecutor(structured)))
        assertEquals(ExecutorErrorCodes.COMMAND_UNSUPPORTED, report.errorCode)
        assertTrue(driver.actionLog.isEmpty())
        assertTrue(structured.results.isEmpty())
    }

    @Test
    fun `504成功-读群二维码并推送主动面标记`() {
        val driver = qrWorld()
        val registry = ExecutorRegistry.of(GetGroupQrCodeExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetGroupQrCode(groupName = "测试群01"),
            registry,
        )

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        val (type, payload) = structured.results.single()
        assertEquals(CommandIntent.GetGroupQrCode("x").commandType, type)
        assertEquals("504", payload["extraText"]!!.toString().trim('"'))
        assertTrue(payload["qrcode"].toString().contains("qr"))
    }

    @Test
    fun `504负例-群二维码入口缺失`() {
        val driver = qrWorld(withQrEntry = false)
        val registry = ExecutorRegistry.of(GetGroupQrCodeExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetGroupQrCode(groupName = "测试群01"),
            registry,
        )

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals(0, structured.results.size)
    }

    // ---- 507 ----

    private fun customersWorld(pages: List<List<String>>): FakeUiDriver {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        val customers = MyCustomersFixture(names = pages.flatten(), pages = pages)
        customers.entryNode?.let { contacts.screen.root.add(it) }
        return FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            customers.entryNode?.let { onClick(contacts.screen, it) { push(customers.screen) } }
            customers.listContainer?.let { container ->
                onScrollResult(customers.screen, container) { customers.appendNextPage() }
            }
        }
    }

    @Test
    fun `507 preserves same name rows and overlapping page observations`() {
        val driver = customersWorld(listOf(listOf("same", "same"), listOf("same", "next")))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllFriendInfo(),
            ExecutorRegistry.of(GetAllFriendInfoExecutor(structured, timeouts = timeouts)))
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        // Fixture appends: first observation has two same names; second has three.
        // No name-based identity merge, and no assertion of unique customers or true end.
        assertEquals("[\"same\",\"same\",\"same\",\"same\",\"same\",\"next\"]",
            structured.results.single().second["nameList"].toString())
    }

    @Test
    fun `507成功-我的客户分页全量推送nameList`() {
        val driver = customersWorld(
            listOf(
                listOf("客户A", "客户B", "客户C"),
                listOf("客户D"),
            ),
        )
        val registry = ExecutorRegistry.of(GetAllFriendInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllFriendInfo(), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        val (_, payload) = structured.results.single()
        val names = payload["nameList"].toString()
        assertTrue("分页采集到 D", names.contains("客户D"))
        assertTrue(names.contains("客户A"))
    }

    @Test
    fun `507负例-我的客户入口缺失`() {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false)
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
        }
        val registry = ExecutorRegistry.of(GetAllFriendInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllFriendInfo(), registry)

        // Missing customer admission cannot authorize reading the contacts page.
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-my-customers", report.errorStepId)
        assertTrue(structured.results.isEmpty())
    }

    // ---- 508 ----

    @Test
    fun `508成功-群列表逐群详情每群一条推送`() {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false, withGroupChatEntry = true)
        val groupList = cn.worktool.open.feature.executor.fixture.GroupListFixture(
            pages = listOf(listOf("交付群", "客户群")),
            itemClickable = true,
        )
        // 逐群详情屏：点击群名条目进入 → 读字段 → 返回
        val details = listOf("交付群", "客户群").associateWith { name ->
            GroupDetailFixture(groupName = name, owner = "群主甲", announcement = "公告A", members = listOf("张三", "李四"))
        }
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, contacts.groupChatEntry!!) { push(groupList.screen) }
            onScrollResult(groupList.screen, groupList.listContainer) { groupList.appendNextPage() }
            details.forEach { (name, detail) ->
                val item = groupList.listContainer.children.first { it.textValue == name }
                onClick(groupList.screen, item) { push(detail.screen) }
            }
        }
        val registry = ExecutorRegistry.of(GetAllGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllGroupInfo(queryResultVersion = 1), registry)

        assertEquals(
            "errorStep=${report.errorStepId} reason=${report.errorReason} pushed=${structured.results.map { it.second["groupName"] }}",
            ExecutionStatus.SUCCEEDED,
            report.status,
        )
        assertEquals("每群独立一条推送", 2, structured.results.size)
        val first = structured.results.first().second
        assertEquals("交付群", first["groupName"]!!.toString().trim('"'))
        assertEquals(MessageTypes.GET_GROUP_INFO, structured.results.first().first)
        assertEquals(0, first["resultItemIndex"]!!.toString().toInt())
        assertEquals(1, structured.results.last().second["resultItemIndex"]!!.toString().toInt())
        assertEquals(2, (first["nameList"] as kotlinx.serialization.json.JsonArray).size)
        assertTrue("unknown total cannot be invented", first["groupNumber"] == null)
    }

    @Test
    fun `507干跑-零动作零推送`() {
        val driver = customersWorld(listOf(listOf("客户A")))
        val registry = ExecutorRegistry.of(GetAllFriendInfoExecutor(structured, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(CommandIntent.GetAllFriendInfo(), registry)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, structured.results.size)
        assertTrue(dry.plannedSteps.size > 3)
    }

    @Test
    fun `508负例-群聊列表为空失败`() {
        val home = HomeFixture(conversations = listOf("工作群"))
        val contacts = ContactsFixture(withNewFriendsEntry = false, withGroupChatEntry = true)
        val groupList = cn.worktool.open.feature.executor.fixture.GroupListFixture(pages = listOf(emptyList()))
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
            onClick(contacts.screen, contacts.groupChatEntry!!) { push(groupList.screen) }
        }
        val registry = ExecutorRegistry.of(GetAllGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.GetAllGroupInfo(queryResultVersion = 1), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals(0, structured.results.size)
    }

    @Test
    fun `508干跑-零动作零推送`() {
        val driver = customersWorld(listOf(listOf("客户A")))
        val registry = ExecutorRegistry.of(GetAllGroupInfoExecutor(structured, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(CommandIntent.GetAllGroupInfo(queryResultVersion = 1), registry)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, structured.results.size)
        assertTrue(dry.plannedSteps.size > 3)
    }

    // ---- 横切 ----

    @Test
    fun `暂停拦截-零副作用零推送`() {
        val driver = qrWorld()
        val registry = ExecutorRegistry.of(GetGroupQrCodeExecutor(structured, timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(
            CommandIntent.GetGroupQrCode(groupName = "测试群01"),
            registry,
        )
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, structured.results.size)
    }

    @Test
    fun `干跑-零动作`() {
        val driver = qrWorld()
        val registry = ExecutorRegistry.of(GetGroupQrCodeExecutor(structured, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(
            CommandIntent.GetGroupQrCode(groupName = "测试群01"),
            registry,
        )
        assertEquals(0, driver.actionLog.size)
        assertTrue(dry.plannedSteps.size >= 5)
    }
}
