/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.HomeFixture
import cn.worktool.open.feature.executor.fixture.Wecom5ChatSkeleton
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChatFlowSteps.openConversationViaHome] 捷径进页校验（2026-11-29；W9 真机实证「行文本节点
 * 点击受理但不导航」）：旧口径「点击受理即判成功」会让 224/210/211/204 等带着主页态进入后续步骤。
 * 现口径：点击后以 CHAT_INPUT 出现（短超时）为进页凭证；超时/被拒 → goHome → CommonSteps.openConversation
 * 稳健路径；两路都不进页 → 如实失败。已在聊天页时不走捷径（CHAT_INPUT 恒在，凭证无法区分）。
 *
 * 进页与否一律以**驱动当前屏**断言（不是只看 outcome）。
 */
class ChatFlowOpenConversationViaHomeTest {

    private val rules = WeworkScreenRules()
    private val small = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
    private val pkg = "com.tencent.wework:id/"

    /** 5.0.13 聊天页骨架：顶栏标题 o6j + 消息 ListView j62 + 底栏输入框 iu5（[withInput]=false 模拟只读会话）。 */
    private fun chatScreen(name: String, withInput: Boolean = true, message: String? = null): FakeScreen = FakeScreen(
        name = "chat-$name",
        root = fakeNode(cls = "android.widget.FrameLayout") {
            add(
                fakeNode(cls = "android.widget.RelativeLayout", resId = pkg + "o7u") {
                    add(fakeNode(text = name, resId = pkg + "o6j", cls = TEXT_VIEW, clickable = true))
                },
            )
            add(
                Wecom5ChatSkeleton.listView().apply {
                    message?.let { add(Wecom5ChatSkeleton.outgoingRow(body = it, textClickable = true).node) }
                },
            )
            if (withInput) {
                add(
                    fakeNode(cls = "android.widget.LinearLayout", resId = pkg + "iu4") {
                        add(
                            fakeNode(cls = "android.widget.FrameLayout", resId = pkg + "d6w", clickable = true) {
                                add(fakeNode(resId = pkg + "iu5", cls = EDIT_TEXT, editable = true, clickable = true))
                            },
                        )
                    },
                )
            }
        },
    )

    private fun onChatPage(driver: FakeUiDriver, name: String): Boolean =
        driver.current?.name == "chat-$name" && rules.find(driver.current!!.root, WeworkSelectorIds.CHAT_INPUT) != null

    private fun clicks(driver: FakeUiDriver) = driver.actionLog.count { it.startsWith("click(") }
    private fun backs(driver: FakeUiDriver) = driver.actionLog.count { it == "back" }

    // ---- ① 捷径进页成功 ----

    @Test
    fun `捷径-点击行文本后输入框出现即成功且不走回首页`() {
        val home = HomeFixture(conversations = listOf("测试群A"))
        val chat = chatScreen("测试群A")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群A")) { push(chat) }
        }

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "测试群A", small)

        assertEquals(StepOutcome.Success, outcome)
        assertTrue("凭证=真的进了聊天页（输入框在）", onChatPage(driver, "测试群A"))
        assertEquals("只点一次（无稳健路径二次点击）", 1, clicks(driver))
        assertEquals("无回首页动作", 0, backs(driver))
    }

    // ---- ② 受理但不导航 → 回退稳健路径 ----

    @Test
    fun `捷径-受理但不导航时回退稳健路径进页`() {
        val home = HomeFixture(conversations = listOf("测试群A"))
        val chat = chatScreen("测试群A")
        var attempts = 0
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            // W9 实证形态：首次点击受理（返回 true）但无导航；稳健路径再点一次才进页
            onClick(home.screen, home.conversationNodes.getValue("测试群A")) { if (++attempts >= 2) push(chat) }
        }

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "测试群A", small)

        assertEquals(StepOutcome.Success, outcome)
        assertTrue(onChatPage(driver, "测试群A"))
        assertEquals("捷径 1 次 + 稳健路径 1 次", 2, attempts)
        assertEquals(2, clicks(driver))
        assertEquals("仍在首页，goHome 空过（无返回键）", 0, backs(driver))
    }

    @Test
    fun `捷径-点击被拒时回退稳健路径上溯可点祖先进页`() {
        // 会话名文本不可点（真机 ibi click=false），可点的是行容器
        val nameNode = fakeNode(text = "测试群A", resId = pkg + "ibi", cls = TEXT_VIEW, clickable = false)
        val row = fakeNode(cls = VIEW_GROUP, resId = pkg + "synthetic_row", clickable = true) {
            add(nameNode)
            add(fakeNode(text = "最近一条消息", cls = TEXT_VIEW))
        }
        val home = FakeScreen(
            name = "home",
            root = fakeNode(cls = VIEW_GROUP) {
                add(fakeNode(text = "消息", cls = TEXT_VIEW, clickable = true))
                add(fakeNode(cls = VIEW_GROUP, scrollable = true) { add(row) })
                add(
                    fakeNode(cls = "android.widget.LinearLayout", resId = pkg + "ibe") {
                        add(fakeNode(text = "消息", cls = TEXT_VIEW, clickable = true))
                        add(fakeNode(text = "通讯录", cls = TEXT_VIEW, clickable = true))
                    },
                )
            },
        )
        val chat = chatScreen("测试群A")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home)
            onClick(home, row) { push(chat) }
        }

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "测试群A", small)

        assertEquals(StepOutcome.Success, outcome)
        assertTrue(onChatPage(driver, "测试群A"))
        assertTrue(
            "稳健路径点的是可点行容器",
            driver.actionLog.any { it.startsWith("click($pkg" + "synthetic_row") },
        )
    }

    // ---- ③ 捷径进了页但没有输入框 → goHome + 稳健路径（标题凭证）----

    @Test
    fun `捷径-进页但无输入框时回首页后由稳健路径按标题判进页`() {
        val home = HomeFixture(conversations = listOf("测试群A"))
        val readOnlyChat = chatScreen("测试群A", withInput = false)
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("测试群A")) { push(readOnlyChat) }
        }

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "测试群A", small)

        assertEquals(StepOutcome.Success, outcome)
        assertEquals("chat-测试群A", driver.current?.name)
        assertEquals("捷径超时 → goHome 真实按了返回键回首页", 1, backs(driver))
        assertEquals(2, clicks(driver))
    }

    // ---- ④ 两路都不进页 → 如实失败 ----

    @Test
    fun `两路都不进页-如实VERIFY_FAILED且零输入动作`() {
        val home = HomeFixture(conversations = listOf("测试群A"))
        val driver = FakeUiDriver(FakeClock()).apply { show(home.screen) } // 点击恒受理、恒不导航

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "测试群A", small)

        assertTrue("受理≠生效：必须失败，实际=$outcome", outcome is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.VERIFY_FAILED, (outcome as StepOutcome.Failure).errorCode)
        assertTrue(outcome.reason.contains("聊天页未出现"))
        assertEquals("home", driver.current?.name)
        // 捷径 1 次 + 稳健路径 1 次 + 稳健路径进页校验未过时补点 1 次（2026-11-29：受理≠生效/进页慢），之后停止
        assertEquals("有界补点后停止", 3, clicks(driver))
        assertTrue("绝不带主页态进入输入", driver.actionLog.none { it.startsWith("input(") })
    }

    // ---- ⑤ 已在聊天页：捷径凭证失效（CHAT_INPUT 恒在）→ 不点会话页内同文本，回首页走稳健路径 ----

    @Test
    fun `已在聊天页时不走捷径-回首页后稳健路径进目标会话`() {
        val home = HomeFixture(conversations = listOf("群A", "群B"))
        val chatA = chatScreen("群A", message = "群B") // 群A 里恰有一条正文=「群B」的消息
        val chatB = chatScreen("群B")
        val driver = FakeUiDriver(FakeClock()).apply {
            show(home.screen)
            onClick(home.screen, home.conversationNodes.getValue("群A")) { push(chatA) }
            onClick(home.screen, home.conversationNodes.getValue("群B")) { push(chatB) }
            // 群A 内「群B」消息气泡：点击受理但不跳转（任何聊天页都有 iu5，不能拿它当进页凭证）
            chatA.root.let { root ->
                rules.findByText(root, "群B")?.let { bubble -> onClick(chatA, bubble as FakeExecutorNode) { } }
            }
            push(chatA) // 上一目标结束时停在群A 聊天页
        }

        val outcome = ChatFlowSteps.openConversationViaHome(driver, rules, "群B", small)

        assertEquals(StepOutcome.Success, outcome)
        assertEquals("必须进的是群B，而非停在群A", "chat-群B", driver.current?.name)
        assertEquals("回首页一次", 1, backs(driver))
        assertTrue(
            "不得点击群A 内的同文本消息气泡",
            driver.actionLog.none { it.startsWith("click(") && it.contains(pkg + "ith") },
        )
    }
}
