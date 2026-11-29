/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 进会话前的首页确认（2026-11-29 真机 B 批回归实证）：
 * 上一条指令停在群设置页（512/515/214 读完成员不回列表）或企业抽屉（506 读完不收）时，
 * [CommonSteps.openConversation] 此前直接在当前页面找会话 → 必然落到搜索兜底并报「消息 Tab 缺失」，
 * 之后整批指令连环失败。现在：抽屉打开先收抽屉；既无底栏 Tab 又无会话列表的页面先逐层返回；回不到首页如实失败。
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
     * 企业抽屉（506 读完后停留的页面）：抽屉企业列表容器 `d88` 可见。
     * 真机上抽屉盖住会话列表，但底栏 Tab 在 a11y 树里仍可见——夹具把底栏也放进去，证明只看 Tab 会误判「已在首页」。
     */
    private fun drawerScreen(home: HomeFixture) = FakeScreen(
        name = "drawer",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = pkg + "d88", scrollable = true) {
                add(fakeNode(text = "斗金金", cls = TEXT_VIEW))
            })
            add(
                fakeNode(cls = "android.widget.LinearLayout", resId = pkg + "ibe") {
                    add(home.messageTab)
                    home.contactsTab?.let { add(it) }
                },
            )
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
    fun `企业抽屉打开-先收抽屉再定位（底栏 Tab 可见也不算已到首页）`() {
        val (driver, home, chat) = world()
        driver.push(drawerScreen(home)) // 506 读完后留下的抽屉
        val outcome = CommonSteps.openConversation(rules, "群聊(4)").action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(chat.name, driver.current?.name)
        assertEquals("收抽屉只按一次返回", 1, backs(driver))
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
    fun `归位步-从设置页回到消息首页`() {
        val (driver, home, _) = world()
        driver.push(groupSettingsScreen())
        val outcome = CommonSteps.returnHomeBestEffort(rules).action(driver)
        assertEquals(StepOutcome.Success, outcome)
        assertEquals(home.screen.name, driver.current?.name)
    }

    @Test
    fun `归位步-回不到首页也不失败（命令结果不依赖它）`() {
        val driver = FakeUiDriver(FakeClock()).apply { show(groupSettingsScreen()) }
        assertEquals(StepOutcome.Success, CommonSteps.returnHomeBestEffort(rules).action(driver))
    }
}
