/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 进会话前的首页确认（2026-11-29 真机 B 批回归实证）：
 * 上一条指令停在群设置页（512/515/214 读完成员不回列表）或企业抽屉（506 读完不收）时，
 * [CommonSteps.openConversation] 此前直接在当前页面找会话 → 必然落到搜索兜底并报「消息 Tab 缺失」，
 * 之后整批指令连环失败。现在：既无底栏 Tab 又无会话列表的页面先逐层返回；回不到首页如实失败。
 */
class CommonStepsEnsureHomeTest {

    private val rules = WeworkScreenRules()
    private val pkg = "com.tencent.wework:id/"

    /** 群设置页（512/515/214 读完后停留的页面）：有可滚动列表与行标签，但没有底栏 Tab、没有会话项。 */
    private fun groupSettingsScreen() = FakeScreen(
        name = "group-settings",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "聊天信息(4)", resId = pkg + "o6j", cls = TEXT_VIEW))
            add(fakeNode(cls = "android.widget.ListView", scrollable = true) {
                add(fakeNode(text = "群聊名称", cls = TEXT_VIEW))
                add(fakeNode(text = "群公告", cls = TEXT_VIEW))
            })
        },
    )

    /**
     * 企业抽屉打开态（506 读完后曾停留的页面）。真机树实证（2026-11-29）：抽屉打开时会话行与底栏 Tab
     * 都不在树里（节点 99 vs 关闭时 207），抽屉容器 d88 则开/关两态都在——所以只能靠「Tab 与会话行缺席」识别。
     */
    /** 抽屉打开态的入口按钮：从左上 [0,95][138,227] 缩到右缘 [992,95][1080,227]（真机实测）。 */
    private val drawerEntryAtEdge = fakeNode(resId = pkg + "o7p", cls = TEXT_VIEW, clickable = true, bounds = NodeRect(992, 95, 1080, 227))

    private fun drawerScreen(): FakeScreen = FakeScreen(
        name = "drawer",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = pkg + "d88", scrollable = true) {
                add(fakeNode(text = "斗金金", cls = TEXT_VIEW))
            })
            add(fakeNode(text = "我的名片", cls = TEXT_VIEW))
            add(drawerEntryAtEdge)
        },
    )

    /** 最小聊天页：标题=会话名（满足进页校验）+ 输入框 iu5。 */
    private fun chatScreen(name: String) = FakeScreen(
        name = "chat-$name",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = name, resId = pkg + "o6j", cls = TEXT_VIEW))
            add(fakeNode(resId = pkg + "iu5", cls = EDIT_TEXT, editable = true, clickable = true))
        },
    )

    private fun world(): Triple<FakeUiDriver, HomeFixture, FakeScreen> {
        val home = HomeFixture(conversations = listOf("群聊(4)"))
        val chat = chatScreen("群聊(4)")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("群聊(4)")) { push(chat) }
        }
        return Triple(driver, home, chat)
    }

    private fun backs(driver: FakeUiDriver) = driver.actionLog.count { it == "back" }
    private fun clicks(driver: FakeUiDriver) = driver.actionLog.count { it.startsWith("click(") }

    @Test
    fun `已在消息列表-不按返回直接进会话`() {
        val (driver, _, chat) = world()
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("已在首页不得多按返回", 0, backs(driver))
    }

    @Test
    fun `上一条指令停在群设置页-先回消息首页再定位进会话`() {
        val (driver, home, chat) = world()
        driver.push(groupSettingsScreen()) // 512/515/214 读完后留下的页面
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals("必须先进到群聊(4)", chat.name, driver.current?.name)
        assertEquals("设置页 → 首页只按一次返回", 1, backs(driver))
        assertTrue("回到的必须是消息首页", driver.actionLog.any { it.startsWith("click(") })
        assertTrue(home.conversationNodes.containsKey("群聊(4)"))
    }

    @Test
    fun `企业抽屉打开-先收抽屉再定位`() {
        val (driver, _, chat) = world()
        driver.push(drawerScreen()) // 506 读完后留下的抽屉
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("收抽屉只按一次返回", 1, backs(driver))
    }

    @Test
    fun `抽屉打开-点右缘入口收抽屉（驱动的返回键关不掉它）`() {
        // 抽屉下面没有可返回的页面：返回键在这台机器上关不掉抽屉（真机 2026-11-29 实证），只能点右缘入口。
        val home = HomeFixture(conversations = listOf("群聊(4)"))
        val chat = chatScreen("群聊(4)")
        val drawer = drawerScreen()
        val driver = FakeUiDriver(FakeClock()).apply {
            show(drawer)
            onClick(drawer, drawerEntryAtEdge) { show(home.screen) }
            onClick(home.screen, home.conversationNodes.getValue("群聊(4)")) { push(chat) }
        }
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("不按返回，只点入口 + 会话行", 0, backs(driver))
        assertEquals(2, clicks(driver))
    }

    @Test
    fun `已在目标聊天页-不等待会话项也不补返回-直接定位成功`() {
        val (driver, _, chat) = world()
        driver.push(chat) // 上一条指令（如 224 发送）结束时停在聊天页
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("回列表只按一次返回；聊天页没有会话项，不得再补一次返回", 1, backs(driver))
        assertEquals("重进会话只点一次会话行", 1, clicks(driver))
    }

    @Test
    fun `回不到首页时按满有界次数后如实失败（不会更多）`() {
        val driver = FakeUiDriver(FakeClock()).apply { // 三层都不像首页：按满 3 次后停
            show(groupSettingsScreen()); push(groupSettingsScreen()); push(groupSettingsScreen())
        }
        val outcome = ChatFlowSteps.goHome(driver, rules, maxBacks = 3)
        assertTrue("$outcome", outcome is StepOutcome.Failure)
        assertEquals(3, backs(driver))
    }

    @Test
    fun `底栏 Tab 不可见但抽屉入口贴左缘-也判到家不按返回`() {
        // 首页的第二个到家凭证：抽屉入口 o7p 贴左缘（真机树 [0,95][138,227]）；底栏形态漂移时兜底
        val home = HomeFixture(conversations = listOf("群聊(4)"), withContactsTab = false)
        home.screen.root.add(fakeNode(resId = pkg + "o7p", cls = TEXT_VIEW, clickable = true, bounds = NodeRect(0, 95, 138, 227)))
        val driver = FakeUiDriver(FakeClock()).apply { show(home.screen) }
        assertEquals(StepOutcome.Success, ChatFlowSteps.goHome(driver, rules))
        assertEquals(0, backs(driver))
    }

    @Test
    fun `键盘弹出时活动窗口是输入法-主根已到家即判到家`() {
        // currentActiveRoot 返回 IME 窗口（不是企微），currentRoot 已是首页 → 必须判到家、不按返回
        val home = HomeFixture(conversations = listOf("群聊(4)"))
        val ime = fakeNode(cls = "android.inputmethodservice.SoftInputWindow") { add(fakeNode(text = "a", cls = TEXT_VIEW)) } // 形态上像输入法窗口：没有任何企微节点
        val fake = FakeUiDriver(FakeClock()).apply { show(home.screen) }
        val driver = object : UiDriver by fake {
            override fun currentActiveRoot(): UiNode? = ime
        }
        assertEquals(StepOutcome.Success, ChatFlowSteps.goHome(driver, rules))
        assertEquals(0, backs(fake))
    }

    @Test
    fun `停在通讯录 Tab-点底栏消息 Tab 切回列表再定位（不按返回）`() {
        // 2026-11-29 真机：207 从通讯录页出发，底栏 Tab 栏在，被当成首页 → 找不到会话行
        val home = HomeFixture(conversations = listOf("群聊(4)"))
        val contactsPage = FakeScreen(
            name = "contacts-tab",
            root = fakeNode(cls = VIEW_GROUP) {
                add(fakeNode(text = "通讯录", resId = pkg + "o6j", cls = TEXT_VIEW))
                add(
                    fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true) {
                        add(fakeNode(text = "哒哒哒", cls = TEXT_VIEW))
                    },
                )
                add(
                    fakeNode(cls = "android.widget.LinearLayout", resId = pkg + "ibe") {
                        add(fakeNode(text = "消息", cls = TEXT_VIEW, clickable = true, bounds = NodeRect(0, 2300, 216, 2337)))
                        home.contactsTab?.let { add(it) }
                    },
                )
            },
        )
        val chat = chatScreen("群聊(4)")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            push(contactsPage)
            onClick(contactsPage, contactsPage.root.children.last().children.first()) { pop() } // 点「消息」= 回消息页
            onClick(home.screen, home.conversationNodes.getValue("群聊(4)")) { push(chat) }
        }
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("主界面上不得按返回", 0, backs(driver))
    }

    @Test
    fun `回不到消息首页-如实失败且不点击任何东西`() {
        val driver = FakeUiDriver(FakeClock()).apply { show(groupSettingsScreen()) } // 设置页下面没有首页
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertTrue("$outcome", outcome is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, (outcome as StepOutcome.Failure).errorCode)
        assertEquals(0, clicks(driver))
    }

    @Test
    fun `读完归位-从设置页回到消息首页`() {
        val (driver, home, _) = world()
        driver.push(groupSettingsScreen())
        CommonSteps.returnHomeQuietly(driver, rules)
        assertEquals(home.screen.name, driver.current?.name)
    }

    @Test
    fun `读完归位-回不到首页也不抛（结果不依赖它）`() {
        val driver = FakeUiDriver(FakeClock()).apply { show(groupSettingsScreen()) }
        CommonSteps.returnHomeQuietly(driver, rules) // 不抛即通过
        assertEquals("group-settings", driver.current?.name)
    }

    // ---- 点击受理但未导航（W9 实证）/ 进页慢：仍在列表时补点一次，两次都没进页如实失败 ----

    private fun clickCountingWorld(vararg effects: (FakeUiDriver.() -> Unit)?) : Triple<FakeUiDriver, HomeFixture, FakeScreen> {
        val home = HomeFixture(conversations = listOf("群聊(4)"))
        val chat = chatScreen("群聊(4)")
        val driver = FakeUiDriver(FakeClock()).apply { show(home.screen) }
        var n = 0
        driver.onClick(home.screen, home.conversationNodes.getValue("群聊(4)")) {
            val effect = effects.getOrNull(n++)
            effect?.invoke(this)
        }
        return Triple(driver, home, chat)
    }

    @Test
    fun `点击受理但未导航-仍在列表时补点一次后进页`() {
        val chat = chatScreen("群聊(4)")
        val (driver, _, _) = clickCountingWorld(null, { push(chat) })
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("第一次受理未导航，补点一次", 2, clicks(driver))
    }

    @Test
    fun `两次都没进聊天页-如实VERIFY_FAILED且不带主页态继续`() {
        val (driver, home, _) = clickCountingWorld(null, null)
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertTrue("$outcome", outcome is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, (outcome as StepOutcome.Failure).errorCode)
        assertEquals("只补点一次，不无限点", 2, clicks(driver))
        assertEquals(home.screen.name, driver.current?.name)
    }
}
