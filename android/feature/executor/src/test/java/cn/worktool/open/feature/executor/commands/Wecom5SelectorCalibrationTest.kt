/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.FakeUiDriver
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G5 选择器校准集成（2026-11-12，WeCom 5.0.13(84802)，CALIB-FINDINGS.md/
 * CALIB-STRUCTURES.json 脱敏结构）：合成 fixture 按真实 dump 的 resource-id/
 * class/bounds/clickable 抽取相关节点子树构建（标签白名单外文本以合成名代替）。
 *
 * 正例：ibi+文本经底栏容器（ibe）限定命中底栏 Tab（顶栏 o6j「消息」同文可点不误中）；
 * hlo 族通讯录列表（l_8 容器/lqg 行/hlo 名）；m0f 搜索输入 + 结果按文本定位。
 * 反例：同 id（ibi）无匹配文本 = 如实 NOT_FOUND（不猜坐标、不虚构选择器）；
 * 额外窗口（无底栏容器）不放宽——Tab/会话域门保持拒绝。
 */
class Wecom5SelectorCalibrationTest {

    private val rules = WeworkScreenRules()
    private val gate = FakePauseGate()
    private val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)

    // ---- 真实脱敏结构（01-message-main 抽取子树；bounds/resId/class 如实）----

    private fun tabItem(label: String?, x: Int): FakeExecutorNode = fakeNode(cls = VIEW_GROUP) {
        add(fakeNode(resId = "com.tencent.wework:id/lw7", cls = "android.widget.ImageView",
            bounds = NodeRect(x + 75, 2226, x + 141, 2292)))
        // dump 如实 ibi click=false（真机靠手势派发）；Fake 无手势通道，夹具置 clickable 走注册跳转。
        if (label != null) {
            add(fakeNode(text = label, resId = "com.tencent.wework:id/ibi", cls = TEXT_VIEW, clickable = true,
                bounds = NodeRect(x, 2300, x + 216, 2337)))
        } else {
            add(fakeNode(resId = "com.tencent.wework:id/ibi", cls = TEXT_VIEW, clickable = true,
                bounds = NodeRect(x, 2300, x + 216, 2337)))
        }
    }

    private fun bottomBar(): FakeExecutorNode = fakeNode(
        cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ibe",
        bounds = NodeRect(0, 2201, 1080, 2356),
    ) {
        add(fakeNode(cls = VIEW_GROUP, resId = "com.tencent.wework:id/na2",
            bounds = NodeRect(0, 2202, 1080, 2356)) {
            add(tabItem("消息", 0))
            add(tabItem(null, 216)) // 中位 Tab 文本未入白名单（如实：无标签）
            add(tabItem("工作台", 648))
            add(tabItem("通讯录", 864))
        })
    }

    /** 消息主页（01-message-main）：顶栏（o6j/o7a/o70 + 横幅浮层 n8x/sv）+ 列表（n45/ibi/gnv）+ 底栏。 */
    private fun messageMain(conversationTitles: List<String> = listOf("会话甲", "会话乙")): FakeExecutorNode =
        fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
            // 顶栏
            add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/o7u",
                bounds = NodeRect(0, 0, 1080, 227)) {
                add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/o6f",
                    bounds = NodeRect(0, 95, 788, 227)) {
                    add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/o6i",
                        bounds = NodeRect(138, 95, 788, 227)) {
                            add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/o6r",
                                bounds = NodeRect(493, 95, 587, 227)) {
                                add(fakeNode(text = "消息", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW,
                                    clickable = true, bounds = NodeRect(493, 129, 587, 193)))
                            })
                        })
                })
                add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/o7g",
                    bounds = NodeRect(816, 95, 1080, 227)) {
                    // o7a：本版 desc 未入白名单、clickable=false（dump 如实；真机靠手势派发，
                    // 实证可点开搜索页）——Fake 无手势通道，夹具置 clickable 走注册跳转。
                    add(fakeNode(resId = "com.tencent.wework:id/o7a", cls = TEXT_VIEW, clickable = true,
                        bounds = NodeRect(816, 95, 948, 227)))
                    add(fakeNode(resId = "com.tencent.wework:id/o70", cls = TEXT_VIEW,
                        clickable = true, bounds = NodeRect(948, 95, 1080, 227)) {
                        add(fakeNode(resId = "com.tencent.wework:id/o73", cls = TEXT_VIEW,
                            clickable = true, bounds = NodeRect(1039, 112, 1058, 153)))
                    })
                })
                // 顶部常驻运营浮层（jj3 家族子树；不拦 Tab/列表，覆盖搜索栏热区）
                add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/pcl",
                    bounds = NodeRect(253, 154, 948, 253)) {
                    add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/n81",
                        bounds = NodeRect(297, 154, 948, 253)) {
                        add(fakeNode(cls = VIEW_GROUP, resId = "com.tencent.wework:id/n8y",
                            bounds = NodeRect(297, 154, 608, 220)) {
                            add(fakeNode(resId = "com.tencent.wework:id/n8x", cls = TEXT_VIEW,
                                clickable = true, bounds = NodeRect(297, 154, 447, 220)))
                        })
                    })
                    add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/sv",
                        clickable = true, bounds = NodeRect(652, 154, 948, 253)))
                })
            })
            // 会话列表（n45 标题 / ibi 时间 / gnv 预览——三族跨版本稳定）
            add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = "com.tencent.wework:id/db5",
                scrollable = true, bounds = NodeRect(0, 227, 1080, 2201)) {
                conversationTitles.forEach { title ->
                    add(fakeNode(cls = VIEW_GROUP, clickable = true) {
                        add(fakeNode(text = title, resId = "com.tencent.wework:id/ibi", cls = TEXT_VIEW))
                        add(fakeNode(text = "12:00", resId = "com.tencent.wework:id/ibi", cls = TEXT_VIEW))
                        add(fakeNode(text = "预览", resId = "com.tencent.wework:id/gnv", cls = TEXT_VIEW))
                    })
                }
            })
            add(bottomBar())
        }

    /** 通讯录页（02-contacts 抽取）：l_8 容器 + lqg 行（可点）+ kh5 头像 + ic0/ich + hlo 名 + 底栏。 */
    private fun contactsPage(names: List<String> = listOf("联系人甲", "联系人乙")): FakeExecutorNode =
        fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
            add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", resId = "com.tencent.wework:id/l_8",
                scrollable = true, bounds = NodeRect(0, 227, 1080, 2201)) {
                add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
                names.forEachIndexed { index, name ->
                    add(fakeNode(cls = VIEW_GROUP, resId = "com.tencent.wework:id/lqg", clickable = true,
                        bounds = NodeRect(0, 227 + 166 * (index + 1), 1080, 392 + 166 * index)) {
                        add(fakeNode(resId = "com.tencent.wework:id/kh5", cls = "android.widget.ImageView",
                            bounds = NodeRect(44, 260 + 166 * index, 143, 359 + 166 * index)))
                        add(fakeNode(cls = VIEW_GROUP, resId = "com.tencent.wework:id/ic0") {
                            add(fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ich") {
                                add(fakeNode(text = name, resId = "com.tencent.wework:id/hlo", cls = TEXT_VIEW))
                            })
                        })
                    })
                }
            })
            add(bottomBar())
        }

    /** 搜索页（19/22 抽取）：o62 返回 + m0f SearchView + scope chips + pnv 结果区（合成结果文本）。 */
    private fun searchPage(resultNames: List<String>): FakeExecutorNode =
        fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
            add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/o7u",
                bounds = NodeRect(0, 95, 1080, 227)) {
                add(fakeNode(resId = "com.tencent.wework:id/o62", cls = TEXT_VIEW,
                    clickable = true, bounds = NodeRect(0, 95, 121, 227)))
                add(fakeNode(cls = "android.widget.RelativeLayout", resId = "com.tencent.wework:id/o7n",
                    bounds = NodeRect(154, 95, 1080, 227)) {
                    add(fakeNode(text = "搜索", resId = "com.tencent.wework:id/m0f",
                        cls = "androidx.appcompat.widget.SearchView", clickable = true, editable = true,
                        bounds = NodeRect(154, 129, 1080, 193)))
                })
            })
            add(fakeNode(cls = "android.widget.HorizontalScrollView", resId = "com.tencent.wework:id/ly9",
                bounds = NodeRect(6, 227, 1074, 348)) {
                listOf("全部", "联系人", "群聊", "面聊", "聊天记录", "邮件", "文档").forEachIndexed { i, chip ->
                    add(fakeNode(text = chip, cls = TEXT_VIEW, clickable = true,
                        bounds = NodeRect(6 + 144 * i, 227, 150 + 144 * i, 348)))
                }
            })
            add(fakeNode(cls = "androidx.viewpager.widget.ViewPager", resId = "com.tencent.wework:id/pnv",
                bounds = NodeRect(0, 349, 1080, 1410)) {
                resultNames.forEachIndexed { index, name ->
                    add(fakeNode(cls = VIEW_GROUP, clickable = true) {
                        // dump 如实名称 TextView 不可点（行持有点击）；Fake 无手势通道，夹具置 clickable。
                        add(fakeNode(text = name, cls = TEXT_VIEW, clickable = true))
                    })
                }
            })
        }

    /** 额外窗口（22 dump 输入法/弹窗子树抽取）：无底栏容器、无 Tab。 */
    private fun dialogWindow(): FakeExecutorNode = fakeNode(cls = VIEW_GROUP, bounds = NodeRect(0, 0, 1080, 2400)) {
        add(fakeNode(cls = "android.widget.LinearLayout", resId = "android:id/parentPanel",
            bounds = NodeRect(0, 1410, 1080, 2356)) {
            add(fakeNode(cls = "android.widget.FrameLayout", resId = "android:id/inputArea",
                bounds = NodeRect(0, 1410, 1080, 2236)) {
                add(fakeNode(resId = "android:id/input_bottom_button_right", cls = "android.widget.ImageView",
                    clickable = true, bounds = NodeRect(925, 2265, 1009, 2349)))
            })
        })
    }

    private fun barLabel(root: FakeExecutorNode, text: String): FakeExecutorNode {
        val bar = root.children.first { it.viewIdResourceName == "com.tencent.wework:id/ibe" }
        val strip = bar.children.single()
        return strip.children.flatMap { it.children.toList() }
            .single { it.viewIdResourceName == "com.tencent.wework:id/ibi" && it.text == text }
    }

    // ---- ① 正例：底栏 Tab 文本锚定（ibi+文本，容器限定），顶栏同文标题不误中 ----

    @Test
    fun `正例-消息Tab命中底栏标签而非顶栏同文可点标题`() {
        val root = messageMain()
        val tab = rules.bottomBarTab(root, WeworkSelectorIds.MESSAGE_TAB)
        assertSame("应命中底栏 ibi 标签", barLabel(root, "消息"), tab)
        assertTrue("命中底栏几何带（非顶栏 o6j）", tab!!.bounds.top >= 2200)
        assertEquals("底栏内唯一命中", 1, rules.bottomBarTabs(root, WeworkSelectorIds.MESSAGE_TAB).size)
    }

    @Test
    fun `正例-通讯录Tab命中底栏标签且openContactsTab可点`() {
        val root = contactsPage()
        val driver = FakeUiDriver(FakeClock()).apply { show(FakeScreen("contacts-real", root)) }
        var clicked: FakeExecutorNode? = null
        driver.onClick(FakeScreen("contacts-real", root), barLabel(root, "通讯录")) { clicked = barLabel(root, "通讯录") }
        val outcome = CommonSteps.openContactsTab(rules).action(driver)
        assertTrue("actual=$outcome", outcome is StepOutcome.Success)
        assertSame(barLabel(root, "通讯录"), clicked)
    }

    @Test
    fun `正例-openMessageTab点击底栏消息Tab`() {
        val root = messageMain()
        val screen = FakeScreen("home-real", root)
        val driver = FakeUiDriver(FakeClock()).apply { show(screen) }
        var clicked: FakeExecutorNode? = null
        driver.onClick(screen, barLabel(root, "消息")) { clicked = barLabel(root, "消息") }
        val outcome = CommonSteps.openMessageTab(rules).action(driver)
        assertTrue("actual=$outcome", outcome is StepOutcome.Success)
        assertSame("点击的是底栏 Tab，不是顶栏 o6j 标题", barLabel(root, "消息"), clicked)
    }

    // ---- ② 反例：同 id（ibi）无匹配文本 = 如实失败（NOT_FOUND，不猜坐标）----

    @Test
    fun `反例-同id无匹配文本Tab如实NOT_FOUND`() {
        val noLabelRoot = messageMain()
        // 构造底栏无「通讯录」文本的变体：把通讯录标签文本移除（ibi id 仍在场）。
        val bar = noLabelRoot.children.first { it.viewIdResourceName == "com.tencent.wework:id/ibe" }
        val strip = bar.children.single() as FakeExecutorNode
        val contactsItem = strip.children.first { item ->
            item.children.any { it.viewIdResourceName == "com.tencent.wework:id/ibi" && it.text == "通讯录" }
        }
        (contactsItem.children.first { it.text == "通讯录" } as FakeExecutorNode).textValue = null
        assertNull("同 id 无匹配文本 = 不命中（NOT_CALIBRATED 语义，不猜坐标）",
            rules.bottomBarTab(noLabelRoot, WeworkSelectorIds.CONTACTS_TAB))
        val driver = FakeUiDriver(FakeClock()).apply { show(FakeScreen("home-nolabel", noLabelRoot)) }
        val outcome = CommonSteps.openContactsTab(rules).action(driver)
        assertTrue(outcome is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, (outcome as StepOutcome.Failure).errorCode)
    }

    // ---- ③ 正例：hlo 族通讯录列表（l_8 容器 / lqg 行 / hlo 名）----

    @Test
    fun `正例-hlo族通讯录列表容器行名三层可解析`() {
        val root = contactsPage(names = listOf("联系人甲", "联系人乙"))
        val container = rules.find(root, WeworkSelectorIds.CONTACTS_LIST_CONTAINER)
        assertTrue("l_8 容器命中且可滚动", container!!.isScrollable)
        val names = rules.findAll(container, WeworkSelectorIds.CONTACT_LIST_ITEM)
        assertEquals(listOf("联系人甲", "联系人乙"), names.map { it.text })
        val rows = rules.findAll(root, WeworkSelectorIds.CONTACT_ITEM_ROW)
        assertEquals("lqg 行数=联系人数", 2, rows.size)
        assertTrue("行可点（条目行锚）", rows.all { it.isClickable })
        assertTrue("hlo 名不可点（名称锚，点击语义落在行）", names.all { !it.isClickable })
    }

    // ---- ④ 正例：搜索兜底（结构入口 o7a + m0f 输入 + 结果按文本定位）----

    @Test
    fun `正例-顶栏结构搜索入口唯一命中o7a浮层与加号内节点被排除`() {
        val root = messageMain()
        val entry = rules.topBarSearchEntry(root)
        assertEquals("o7a", entry?.viewIdResourceName?.substringAfterLast('/'))
        assertEquals(NodeRect(816, 95, 948, 227), entry?.bounds)
    }

    @Test
    fun `正例-搜索兜底经结构入口m0f输入结果按文本命中`() {
        val target = "远端群(3)"
        val home = messageMain(conversationTitles = listOf("会话甲", "会话乙")) // 目标不在列表 → 搜索兜底
        val homeScreen = FakeScreen("home-real", home)
        val searchRoot = searchPage(resultNames = listOf(target))
        val searchScreen = FakeScreen("search-real", searchRoot)
        val chat = fakeNode(cls = VIEW_GROUP) // 进入聊天页（最小形态）
        val chatScreen = FakeScreen("chat-real", chat)

        fun findByResId(root: FakeExecutorNode, resId: String): FakeExecutorNode {
            var found: FakeExecutorNode? = null
            fun visit(node: FakeExecutorNode) {
                if (found === null && node.viewIdResourceName == resId) found = node
                if (found === null) node.children.forEach { visit(it) }
            }
            visit(root)
            return found!!
        }

        val driver = FakeUiDriver(FakeClock()).apply {
            show(homeScreen)
            onClick(homeScreen, findByResId(home, "com.tencent.wework:id/o7a")) { push(searchScreen) }
            val input = findByResId(searchRoot, "com.tencent.wework:id/m0f")
            input.textValue = null
            val result = searchRoot.children.last().children.first().children.first() as FakeExecutorNode
            onClick(searchScreen, result) { push(chatScreen) }
        }
        val outcome = CommonSteps.openConversationViaSearch(rules, target, timeouts = timeouts).action(driver)
        assertTrue("actual=$outcome", outcome is StepOutcome.Success)
        assertSame("应已进入目标聊天页", chatScreen, driver.current)
        assertTrue("应点击结构定位的 o7a 入口",
            driver.actionLog.any { it.startsWith("click(com.tencent.wework:id/o7a") })
        assertTrue("应在 m0f 输入会话名",
            driver.actionLog.any { it.startsWith("input(") && it.contains("m0f") })
    }

    // ---- ⑤ 反例：额外窗口不放宽（无底栏容器 → Tab/会话域门拒绝）----

    @Test
    fun `反例-额外窗口无底栏容器Tab与最近会话域门均拒绝`() {
        val root = dialogWindow()
        assertNull(rules.bottomBarTab(root, WeworkSelectorIds.MESSAGE_TAB))
        assertNull(rules.bottomBarTab(root, WeworkSelectorIds.CONTACTS_TAB))
        assertNull("最近会话读取域门不放宽（标题/列表/Tab 证据不全）", RecentListScope.read(root, rules))
        val driver = FakeUiDriver(FakeClock()).apply { show(FakeScreen("dialog-real", root)) }
        val outcome = CommonSteps.openMessageTab(rules).action(driver)
        assertTrue(outcome is StepOutcome.Failure)
        assertEquals(ExecutorErrorCodes.NODE_NOT_FOUND, (outcome as StepOutcome.Failure).errorCode)
        assertEquals("零动作（不猜坐标）", 0, driver.actionLog.size)
    }

    /** G5 root 选取缺陷修复：饿死形态的 Tab 缺失失败信息附带驱动层窗口清单摘要（本地取证）。 */
    @Test
    fun `饿死形态失败信息附窗口清单摘要`() {
        val root = dialogWindow()
        val base = FakeUiDriver(FakeClock()).apply { show(FakeScreen("dialog-real", root)) }
        val driver = object : cn.worktool.open.feature.executor.runtime.UiDriver by base {
            override val mainRootSelectionDiagnostic =
                "main_root_selection_v1:windows=2;application=2;targetOwner=1;anchorHits=0;" +
                    "activeHasAnchor=false;kept=active;selectedWindowId=20"
        }
        val outcome = CommonSteps.openContactsTab(rules).action(driver)
        assertTrue(outcome is StepOutcome.Failure)
        val reason = (outcome as StepOutcome.Failure).reason
        assertTrue(reason.contains("「通讯录」Tab 缺失"))
        assertTrue("失败信息附带清单摘要", reason.contains("[main_root_selection_v1:"))
        assertTrue(reason.contains("kept=active"))
    }
}
