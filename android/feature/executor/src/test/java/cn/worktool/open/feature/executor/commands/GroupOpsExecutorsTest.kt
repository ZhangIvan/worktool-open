/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.RecordingStructuredSink
import cn.worktool.open.feature.executor.fixture.ChatFixture
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fixture.GroupDetailFixture
import cn.worktool.open.feature.executor.fixture.GroupSettingsFixture
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.CommandRunner
import cn.worktool.open.feature.executor.runtime.ExecutionStatus
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 219/244/214 群运营族执行器场景（docs/10 B3）：
 * 219 解散成功/确认弹窗缺失/L2 暂停/干跑；244 退出成功/群主拦截；
 * 214 读群信息推送/已退群失败。
 */
class GroupOpsExecutorsTest {

    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val clock = FakeClock()
    private val gate = FakePauseGate()
    private val structured = RecordingStructuredSink()

    /** 群设置世界：[dismissEntry]/[exitEntry] 控制入口可见性。 */
    private fun settingsWorld(
        dismissEntry: Boolean = false,
        exitEntry: Boolean = false,
        confirmDialog: Boolean = true,
        groupExists: Boolean = true,
        ownerBlock: Boolean = false,
    ): FakeUiDriver {
        val conversations = if (groupExists) listOf("测试群01", "其他群") else listOf("其他群")
        val home = HomeFixture(conversations = conversations)
        val chat = ChatFixture(title = "测试群01")
        val settings = GroupSettingsFixture(groupName = "测试群01", members = listOf("张三", "李四"))
        if (dismissEntry) {
            settings.screen.root.add(
                cn.worktool.open.feature.executor.fake.fakeNode(text = "解散群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true),
            )
        }
        if (exitEntry) {
            settings.screen.root.add(
                cn.worktool.open.feature.executor.fake.fakeNode(text = "退出群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true),
            )
        }
        val dialog = if (confirmDialog) {
            FakeScreen(
                name = "dismiss-confirm",
                root = cn.worktool.open.feature.executor.fake.fakeNode(cls = cn.worktool.open.feature.executor.fake.VIEW_GROUP) {
                    add(cn.worktool.open.feature.executor.fake.fakeNode(text = "确定", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true))
                    if (ownerBlock) add(cn.worktool.open.feature.executor.fake.fakeNode(text = "请转让群主后退出", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW))
                },
            )
        } else {
            null
        }
        return FakeUiDriver(clock).apply {
            show(home.screen)
            if (groupExists) {
                onClick(home.screen, home.conversationNodes.getValue("测试群01")) { push(chat.screen) }
                onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            }
            settings.screen.root.children
                .filter { it.textValue == "解散群聊" || it.textValue == "退出群聊" }
                .forEach { entry -> onClick(settings.screen, entry) { dialog?.let { push(it) } } }
            dialog?.root?.children?.firstOrNull()?.let { confirm ->
                onClick(dialog, confirm) {
                    home.conversationNodes["测试群01"]?.detachFromParent()
                    pop() // dialog → settings
                    pop() // settings → chat
                    pop() // chat → home
                }
            }
        }
    }

    // ---- 219（2026-11-30 真机形态：群设置「群管理」行 → 二级页「解散群聊」→ 弹窗「解散」→ 聊天页「你已解散群聊」） ----

    /** 真机形态的解散世界：非群主 = 群管理页只有「仅群主或群管理员可管理」。 */
    private fun dismissWorld(
        groupExists: Boolean = true,
        isOwner: Boolean = true,
        confirmDialog: Boolean = true,
        dismissEffective: Boolean = true,
    ): FakeUiDriver {
        val conversations = if (groupExists) listOf("测试群01", "其他群") else listOf("其他群")
        val home = HomeFixture(conversations = conversations)
        val chat = ChatFixture(title = "测试群01")
        val settings = GroupSettingsFixture(groupName = "测试群01", members = listOf("张三", "李四"))
        val manageRow = cn.worktool.open.feature.executor.fake.fakeNode(cls = cn.worktool.open.feature.executor.fake.VIEW_GROUP, clickable = true) {
            add(cn.worktool.open.feature.executor.fake.fakeNode(text = "群管理", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW))
        }
        settings.screen.root.add(manageRow)
        val dismissEntry = cn.worktool.open.feature.executor.fake.fakeNode(text = "解散群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true)
        val manage = FakeScreen(
            "group-manage",
            cn.worktool.open.feature.executor.fake.fakeNode(cls = cn.worktool.open.feature.executor.fake.VIEW_GROUP) {
                if (!isOwner) add(cn.worktool.open.feature.executor.fake.fakeNode(text = "仅群主或群管理员可管理", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW))
                if (isOwner) add(dismissEntry)
            },
        )
        val dialog = if (confirmDialog) {
            FakeScreen(
                "dismiss-confirm",
                cn.worktool.open.feature.executor.fake.fakeNode(cls = cn.worktool.open.feature.executor.fake.VIEW_GROUP) {
                    add(cn.worktool.open.feature.executor.fake.fakeNode(text = "解散群聊后，所有群成员都会被移出群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW))
                    add(cn.worktool.open.feature.executor.fake.fakeNode(text = "取消", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true))
                    add(cn.worktool.open.feature.executor.fake.fakeNode(text = "解散", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true))
                },
            )
        } else null
        val notice = cn.worktool.open.feature.executor.fake.fakeNode(text = "你已解散群聊，所有群成员被移出了群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW)
        return FakeUiDriver(clock).apply {
            show(home.screen)
            register(settings.screen) // 供用例改设置页的树（滚动兜底场景）
            if (groupExists) {
                onClick(home.screen, home.conversationNodes.getValue("测试群01")) { push(chat.screen) }
                onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            }
            onClick(settings.screen, manageRow) { push(manage) }
            if (isOwner) {
                onClick(manage, dismissEntry) { dialog?.let { push(it) } }
            }
            dialog?.root?.children?.lastOrNull()?.let { confirm ->
                onClick(dialog, confirm) {
                    if (dismissEffective) {
                        chat.titleNode.textValue = "群聊"
                        chat.screen.root.add(notice)
                    }
                    pop(); pop(); pop() // 对话框 → 群管理 → 群设置 → 聊天页
                }
            }
        }
    }

    @Test
    fun `219成功-群管理页解散后聊天页出现已解散提示`() {
        val driver = dismissWorld()
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L2, report.riskLevel)
        assertEquals(listOf("open-conversation", "await-chat-ready", "open-group-settings", "open-manage", "open-dismiss", "confirm-dismiss", "verify-dismissed"), report.executedSteps.map { it.id })
    }

    @Test
    fun `219群管理行在首屏之下-有界向下滚动后命中`() {
        // 真机 11-30/12-01：紧接建群的解散约一半首发失败——「群管理」行需要向下滚才可见
        val driver = dismissWorld()
        // 把「群管理」行从设置页根上摘下，第 2 次滚动后才出现；设置页主体是可滚动的 pnv
        val settings = driver.screenNamed("group-settings")!!
        val manageRow = settings.root.children.first { it.textValue == null && it.children.any { c -> c.textValue == "群管理" } }
        settings.root.children.remove(manageRow)
        val pager = cn.worktool.open.feature.executor.fake.fakeNode(cls = "android.view.View", resId = "com.tencent.wework:id/pnv", scrollable = true)
        settings.root.add(pager)
        var scrolls = 0
        driver.onScrollResult(settings, pager) { scrolls += 1; if (scrolls >= 2) settings.root.add(manageRow); true }
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(2, scrolls)
    }

    @Test
    fun `219群设置页无主体容器-如实报原因不伪装成非群主`() {
        val driver = dismissWorld()
        val settings = driver.screenNamed("group-settings")!!
        val manageRow = settings.root.children.first { it.textValue == null && it.children.any { c -> c.textValue == "群管理" } }
        settings.root.children.remove(manageRow)
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-manage", report.errorStepId)
        assertTrue(report.errorReason, report.errorReason.orEmpty().contains("主体容器"))
    }

    @Test
    fun `219点了解散但界面未生效-如实失败不宣称完成`() {
        val driver = dismissWorld(dismissEffective = false)
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals("verify-dismissed", report.errorStepId)
    }

    @Test
    fun `219负例-非群主群管理页无解散入口`() {
        val driver = dismissWorld(isOwner = false)
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-manage", report.errorStepId)
    }

    @Test
    fun `219负例-解散入口受理但无确认弹窗`() {
        val driver = dismissWorld(confirmDialog = false)
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals("open-dismiss", report.errorStepId)
    }

    @Test
    fun `219暂停拦截-L2零副作用`() {
        val driver = dismissWorld()
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(CommandIntent.DismissGroup("测试群01"), registry)

        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
    }

    @Test
    fun `219干跑-零动作`() {
        val driver = dismissWorld()
        val registry = ExecutorRegistry.of(DismissGroupExecutor(timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(CommandIntent.DismissGroup("测试群01"), registry)
        assertEquals(RiskLevel.L2, dry.riskLevel)
        assertEquals(0, driver.actionLog.size)
    }

    // ---- 244（2026-12-01 真机形态，非群主：设置页底部「退出群聊」行 → 底部弹层「即将退出群聊“…”」+ 按钮「退出」→ 聊天页「已退出」提示） ----

    private fun exitWorld(
        groupExists: Boolean = true,
        exitEntry: Boolean = true,
        sheet: Boolean = true,
        ownerBlock: Boolean = false,
        exitEffective: Boolean = true,
        belowFold: Boolean = false,
        sheetGroupName: String = "测试群01",
        extraSheetPrompt: Boolean = false,
        oldChatBubble: Boolean = false,
        chat: ChatFixture = ChatFixture(title = "测试群01"),
        returnedChat: ChatFixture = chat,
        exitNotice: String = "你已退出群聊",
    ): FakeUiDriver {
        val conversations = if (groupExists) listOf("测试群01", "其他群") else listOf("其他群")
        val home = HomeFixture(conversations = conversations)
        if (oldChatBubble) chat.screen.root.add(
            cn.worktool.open.feature.executor.fake.fakeNode(
                text = "你已退出群聊", resId = "com.tencent.wework:id/ith", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW,
            ),
        )
        val settings = GroupSettingsFixture(groupName = "测试群01", members = listOf("张三", "李四"))
        val exitRow = cn.worktool.open.feature.executor.fake.fakeNode(text = "退出群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true)
        val memberPage = cn.worktool.open.feature.executor.fake.fakeNode(
            resId = "com.tencent.wework:id/l_8", cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true,
        )
        if (belowFold) settings.screen.root.add(memberPage)
        if (exitEntry && !belowFold) settings.screen.root.add(exitRow)
        val sheetScreen = if (sheet) FakeScreen(
            "exit-sheet",
            cn.worktool.open.feature.executor.fake.fakeNode(cls = cn.worktool.open.feature.executor.fake.VIEW_GROUP) {
                add(cn.worktool.open.feature.executor.fake.fakeNode(text = if (ownerBlock) "当前身份为群主，请转让群主后退出" else "即将退出群聊“$sheetGroupName”", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW))
                if (extraSheetPrompt) add(cn.worktool.open.feature.executor.fake.fakeNode(
                    text = "即将退出群聊“其他群”", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW,
                ))
                add(cn.worktool.open.feature.executor.fake.fakeNode(text = "取消", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true))
                if (!ownerBlock) add(cn.worktool.open.feature.executor.fake.fakeNode(text = "退出", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW, clickable = true))
            },
        ) else null
        val notice = cn.worktool.open.feature.executor.fake.fakeNode(text = exitNotice, cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW)
        return FakeUiDriver(clock).apply {
            show(home.screen)
            if (groupExists) {
                onClick(home.screen, home.conversationNodes.getValue("测试群01")) { push(chat.screen) }
                onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            }
            if (belowFold && exitEntry) onScroll(settings.screen, memberPage) { memberPage.add(exitRow) }
            if (exitEntry) onClick(settings.screen, exitRow) { sheetScreen?.let { push(it) } }
            sheetScreen?.root?.children?.lastOrNull()?.let { confirm ->
                // 真机：退出后弹层关闭并回到聊天页（弹层叠在群设置页上，所以要退两层）
                onClick(sheetScreen, confirm) {
                    pop(); pop()
                    if (returnedChat !== chat) show(returnedChat.screen)
                    if (exitEffective) returnedChat.screen.root.add(notice)
                }
            }
        }
    }

    @Test
    fun `244成功-非群主退出-弹层点退出后聊天页出现已退出提示`() {
        val driver = exitWorld()
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals("step=${report.errorStepId}: ${report.errorReason}", ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L2, report.riskLevel)
        assertEquals(listOf("open-conversation", "await-chat-ready", "check-exit-target", "open-group-settings", "open-exit", "confirm-exit", "verify-exited"), report.executedSteps.map { it.id })
    }

    @Test
    fun `244双人群滚动到退出入口`() {
        val driver = exitWorld(belowFold = true)
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(1, driver.actionLog.count { it.startsWith("scroll(") && "id/l_8" in it })
    }

    @Test
    fun `244普通聊天气泡不能证明已退群`() {
        val driver = exitWorld(exitEffective = false, oldChatBubble = true)
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"),
            ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts)))
        assertEquals("verify-exited", report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
    }

    @Test
    fun `244同屏两个确认正文时不点退出`() {
        val driver = exitWorld(extraSheetPrompt = true)
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"),
            ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts)))
        assertEquals("confirm-exit", report.errorStepId)
        assertTrue(driver.actionLog.none { it.startsWith("click(") && "text=\"退出\"" in it })
    }

    @Test
    fun `244操作前已有系统提示时不点击退出`() {
        val chat = ChatFixture(title = "测试群01")
        chat.screen.root.add(cn.worktool.open.feature.executor.fake.fakeNode(
            text = "你已退出群聊", cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW,
        ))
        val driver = exitWorld(chat = chat)
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"),
            ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts)))
        assertEquals("check-exit-target", report.errorStepId)
        assertTrue(driver.actionLog.none { it.startsWith("click(") && "text=\"退出\"" in it })
    }

    @Test
    fun `244其他群提示或他人退出均不能证明本次退出`() {
        for (driver in listOf(exitWorld(returnedChat = ChatFixture(title = "测试群010")),
                exitWorld(exitNotice = "张三已退出群聊"))) {
            val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"),
                ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts)))
            assertEquals("verify-exited", report.errorStepId)
        }
    }

    @Test
    fun `244群标题允许人数后缀并且退出只点一次`() {
        for (title in listOf("测试群01 (2)", "测试群01（2）")) {
            val driver = exitWorld(chat = ChatFixture(title = title))
            val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"),
                ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts)))
            assertEquals(ExecutionStatus.SUCCEEDED, report.status)
            assertEquals(1, driver.actionLog.count { it.startsWith("click(") && "text=\"退出\"" in it })
        }
    }

    @Test
    fun `244确认框属于其他群时停止`() {
        val driver = exitWorld(sheetGroupName = "测试群010")
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals("confirm-exit", report.errorStepId)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertTrue(driver.actionLog.none { it.startsWith("click(") && "text=\"退出\"" in it })
    }

    @Test
    fun `244点了解除但界面未生效-如实失败`() {
        val driver = exitWorld(exitEffective = false)
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, report.errorCode)
        assertEquals("verify-exited", report.errorStepId)
    }

    @Test
    fun `244负例-群主身份被拦截不退出`() {
        val driver = exitWorld(ownerBlock = true)
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.ILLEGAL_OPERATION, report.errorCode)
        assertEquals("confirm-exit", report.errorStepId)
        assertTrue(report.errorReason.orEmpty().contains("群主"))
    }

    @Test
    fun `244负例-设置页无退出入口（群主或不是群聊）`() {
        val driver = exitWorld(exitEntry = false)
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-exit", report.errorStepId)
    }

    @Test
    fun `244负例-点了退出入口但弹层未出现`() {
        val driver = exitWorld(sheet = false)
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals("open-exit", report.errorStepId)
    }

    @Test
    fun `244暂停拦截-零副作用`() {
        val driver = exitWorld()
        val registry = ExecutorRegistry.of(ExitGroupExecutor(timeouts = timeouts))
        gate.paused = true
        val report = CommandRunner(driver, gate).execute(CommandIntent.ExitGroup("测试群01"), registry)
        assertEquals(ExecutionStatus.PAUSED, report.status)
        assertEquals(0, driver.actionLog.size)
    }

    // ---- 214 ----

    @Test
    fun `214成功-读群信息并推送501形态`() {
        val home = HomeFixture(conversations = listOf("技术交流群", "其他群"))
        val chat = ChatFixture(title = "技术交流群")
        val detail = GroupDetailFixture(
            groupName = "技术交流群",
            owner = "群主甲",
            announcement = "周五例会",
            members = listOf("张三", "李四", "王五"),
        )
        val settings = GroupSettingsFixture(groupName = "技术交流群", members = listOf("张三"))
        // 群设置页挂扩展读取位（群名标题/群主/公告/成员列表）
        detail.titleLabelNode.let { settings.screen.root.add(it) }
        detail.titleNode.let { settings.screen.root.add(it) }
        detail.ownerNode.let { settings.screen.root.add(it) }
        detail.announcementNode.let { settings.screen.root.add(it) }
        detail.memberContainer.let { settings.screen.root.add(it) }
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("技术交流群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
        }
        val registry = ExecutorRegistry.of(ShowGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ShowGroupInfo("技术交流群"), registry)

        assertEquals(ExecutionStatus.SUCCEEDED, report.status)
        assertEquals(RiskLevel.L0, report.riskLevel)
        val (_, payload) = structured.results.single()
        assertEquals("技术交流群", payload["groupName"]!!.toString().trim('"'))
        assertEquals("群主甲", payload["groupOwner"]!!.toString().trim('"'))
        assertTrue(payload["memberCount"].toString().contains("3"))
    }

    @Test
    fun `214负例-群不存在`() {
        val driver = settingsWorld(groupExists = false)
        val registry = ExecutorRegistry.of(ShowGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ShowGroupInfo("测试群01"), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, report.errorCode)
        assertEquals(0, structured.results.size)
    }

    @Test
    fun `214干跑-零动作零推送`() {
        val driver = settingsWorld()
        val registry = ExecutorRegistry.of(ShowGroupInfoExecutor(structured, timeouts = timeouts))
        val dry = CommandRunner(driver, gate).dryRun(CommandIntent.ShowGroupInfo("测试群01"), registry)
        assertEquals(0, driver.actionLog.size)
        assertEquals(0, structured.results.size)
        assertTrue(dry.plannedSteps.isNotEmpty())
    }

    /** 214 已退群分支（离线可测文本锚）：退群横幅 → GROUP_EXITED 失败，零结构化推送。 */
    @Test
    fun `214负例-已退群标记则GROUP_EXITED失败且零推送`() {
        val home = HomeFixture(conversations = listOf("技术交流群", "其他群"))
        val chat = ChatFixture(title = "技术交流群")
        val detail = GroupDetailFixture(groupName = "技术交流群", owner = "群主甲", members = listOf("张三"))
        val settings = GroupSettingsFixture(groupName = "技术交流群", members = listOf("张三"))
        detail.titleLabelNode.let { settings.screen.root.add(it) }
        detail.titleNode.let { settings.screen.root.add(it) }
        detail.ownerNode.let { settings.screen.root.add(it) }
        detail.announcementNode.let { settings.screen.root.add(it) }
        detail.memberContainer.let { settings.screen.root.add(it) }
        settings.screen.root.add(
            cn.worktool.open.feature.executor.fake.fakeNode(
                text = "无法在已退出的群聊中发送消息",
                cls = cn.worktool.open.feature.executor.fake.TEXT_VIEW,
            ),
        )
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("技术交流群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
        }
        val registry = ExecutorRegistry.of(ShowGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ShowGroupInfo("技术交流群"), registry)

        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.GROUP_EXITED, report.errorCode)
        assertEquals("已退群不得推送半份数据", 0, structured.results.size)
    }

    /**
     * 214 终验锚登记（Wave3 R4）：群主/公告/成员读取锚为占位 NOT_CALIBRATED
     * （SETTINGS_GROUP_OWNER / SETTINGS_ANNOUNCEMENT_VALUE / GROUP_MEMBER_LIST_ITEM
     * 无真机 dump 证据；仅群名标题锚 hn1/lm8 已校准 2026-11-04）——真机侧
     * 「读取字段=设备真实」终验锚 **BLOCKED（需实机群设置页 dump 校准三锚后补
     * 实机样本）**。本测试钉死当前降级行为：锚未命中=空串/空列表、仍 SUCCEEDED——
     * 若未来改为 fail-closed（锚缺失显式失败），本断言先红，防静默语义漂移。
     */
    @Test
    fun `214占位锚未命中-空字段降级推送且仍成功（终验锚BLOCKED现行为钉死）`() {
        val home = HomeFixture(conversations = listOf("技术交流群", "其他群"))
        val chat = ChatFixture(title = "技术交流群")
        val detail = GroupDetailFixture(groupName = "技术交流群")
        val settings = GroupSettingsFixture(groupName = "技术交流群", members = emptyList())
        // 仅挂已校准的群名标题锚（hn1/lm8）；owner/公告/成员节点全部缺位
        detail.titleLabelNode.let { settings.screen.root.add(it) }
        detail.titleNode.let { settings.screen.root.add(it) }
        val driver = FakeUiDriver(clock).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("技术交流群")) { push(chat.screen) }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
        }
        val registry = ExecutorRegistry.of(ShowGroupInfoExecutor(structured, timeouts = timeouts))
        val report = CommandRunner(driver, gate).execute(CommandIntent.ShowGroupInfo("技术交流群"), registry)

        assertEquals(
            "占位锚未命中=当前设计降级不失败（BLOCKED 登记见类注）",
            ExecutionStatus.SUCCEEDED,
            report.status,
        )
        val (_, payload) = structured.results.single()
        assertEquals("已校准锚正常读取", "技术交流群", payload["groupName"]!!.toString().trim('"'))
        assertEquals("未校准锚读空串", "\"\"", payload["groupOwner"].toString())
        assertEquals("未校准锚读空串", "\"\"", payload["groupAnnouncement"].toString())
        assertEquals("未校准锚读空列表", 0, payload["memberCount"].toString().toInt())
    }
}
