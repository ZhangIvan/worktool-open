/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.NodeAction
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G5 root 选取缺陷修复（507 live 两连败同因：企微 AI 助手常驻悬浮窗占据
 * rootInActiveWindow → 执行器树无底栏）。合成双窗世界矩阵（纯核 MainRootSelection）：
 * 正例=浮窗 active + 主窗含 ibe → 选取主窗且选取结果可直接命中底栏 Tab（导航成功）；
 * 反例=UNKNOWN 属主窗在场仍拒绝（绝入候选，门不变）；active=主窗（含 ibe）零变化；
 * 单窗子页保持 active；主窗子页（无 ibe）凭节点数+≈全屏面积延续选取；半屏 Panel
 * 不夺走 active；确定性破平；唯一 TARGET 窗=浮窗时保持并附清单摘要。
 */
class MainRootSelectionTest {

    private val rules = WeworkScreenRules()

    /** 极简合成节点（app 测试自持，不依赖 feature:executor 测试夹具）。 */
    private class N(
        override val text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String? = "android.widget.TextView",
        private val rect: NodeRect = NodeRect(0, 0, 100, 100),
    ) : UiNode {
        val kids = mutableListOf<N>()
        fun add(child: N): N { kids += child; return this }
        fun addAll(children: List<N>): N { children.forEach { add(it) }; return this }
        override val packageName = "com.tencent.wework"
        override val windowId = 1
        override val isVisibleToUser = true
        override val isEnabled = true
        override val contentDescription: String? = null
        override val isClickable = false
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = kids.size
        override val bounds get() = rect
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = kids.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?) = false
    }

    private fun text(text: String) = N(text = text)

    private fun bottomBar(): N {
        val bar = N(viewIdResourceName = "com.tencent.wework:id/ibe",
            className = "android.widget.LinearLayout", rect = NodeRect(0, 2201, 1080, 2356))
        bar.add(N(text = "消息", viewIdResourceName = "com.tencent.wework:id/ibi"))
        bar.add(N(text = "通讯录", viewIdResourceName = "com.tencent.wework:id/ibi"))
        return bar
    }

    /** 主窗根：全屏 + 底栏（[withBar]=false 模拟主窗停在子页）。 */
    private fun mainRoot(withBar: Boolean = true, fill: Int = 12): N =
        N(className = "android.view.ViewGroup", rect = NodeRect(0, 0, 1080, 2400)).apply {
            addAll((0 until fill).map { text("行$it") })
            if (withBar) add(bottomBar())
        }

    /** AI 助手浮窗根：小面积、少节点、无底栏（live 诊断 ~89 节点）。 */
    private fun floatRoot(fill: Int = 6): N =
        N(className = "android.view.ViewGroup", rect = NodeRect(700, 1900, 1080, 2350)).apply {
            addAll((0 until fill).map { text("浮$it") })
        }

    private fun candidate(
        ordinal: Int, root: UiNode?, windowId: Int,
        application: Boolean = true, targetOwner: Boolean = true,
    ) = MainRootSelection.Candidate(ordinal, root, windowId, application, targetOwner)

    // ---- ① 正例：双窗世界（浮窗 active + 主窗含 ibe）→ 选取主窗，导航可达 ----

    @Test fun `正例-浮窗占据active时选取含ibe主窗且底栏可命中`() {
        val float = floatRoot()
        val main = mainRoot(withBar = true)
        val choice = MainRootSelection.select(float, activeWindowId = 20, candidates = listOf(
            candidate(0, float, 20), candidate(1, main, 31),
        ))
        assertTrue("应改选主窗根", choice.changedRoot)
        assertSame(main, choice.root)
        assertEquals(31, choice.windowId)
        val tab = rules.bottomBarTab(choice.root, WeworkSelectorIds.CONTACTS_TAB)
        assertEquals("选取结果可直接命中底栏「通讯录」Tab（导航成功）", "通讯录", tab?.text)
        assertTrue("清单摘要随选取附出", choice.summary.orEmpty().contains("main_root_selection_v1"))
        assertTrue(choice.summary.orEmpty().contains("kept=selected"))
    }

    // ---- ② 反例：UNKNOWN 属主窗在场仍拒绝（绝入候选，门不变）----

    @Test fun `反例-UNKNOWN属主窗绝不入候选即使含ibe且更大`() {
        val float = floatRoot()
        val foreign = mainRoot(withBar = true, fill = 40) // 属主 UNKNOWN：含 ibe、节点更多
        val choice = MainRootSelection.select(float, activeWindowId = 20, candidates = listOf(
            candidate(0, float, 20, targetOwner = true),
            candidate(1, foreign, 77, targetOwner = false),
        ))
        assertFalse("UNKNOWN 属主窗不可被选取", choice.changedRoot)
        assertSame("保持 active（门语义不变——归属拒绝仍在观察前的校验层）", float, choice.root)
    }

    // ---- ③ active=主窗（含 ibe）→ 零变化 ----

    @Test fun `active主窗含锚零变化无摘要`() {
        val main = mainRoot(withBar = true)
        val bigger = mainRoot(withBar = true, fill = 99)
        val choice = MainRootSelection.select(main, activeWindowId = 31, candidates = listOf(
            candidate(0, main, 31), candidate(1, bigger, 45),
        ))
        assertFalse(choice.changedRoot)
        assertSame(main, choice.root)
        assertEquals(31, choice.windowId)
        assertNull("主界面锚在场=正常形态，无诊断注记", choice.summary)
    }

    // ---- ④ 单窗子页（active 无 ibe、唯一窗口=active）→ 保持（零变化）----

    @Test fun `单窗子页保持active`() {
        val page = mainRoot(withBar = false)
        val choice = MainRootSelection.select(page, activeWindowId = 31, candidates = listOf(
            candidate(0, page, 31),
        ))
        assertFalse(choice.changedRoot)
        assertSame(page, choice.root)
        assertNull(choice.summary)
    }

    // ---- ⑤ 阅读延续：主窗停在子页（无 ibe）仍凭节点数+≈全屏面积胜出 ----

    @Test fun `主窗子页凭节点数与全屏面积延续选取`() {
        val float = floatRoot()
        val mainSubPage = mainRoot(withBar = false, fill = 30)
        val choice = MainRootSelection.select(float, activeWindowId = 20, candidates = listOf(
            candidate(0, float, 20), candidate(1, mainSubPage, 31),
        ))
        assertTrue(choice.changedRoot)
        assertSame(mainSubPage, choice.root)
    }

    // ---- ⑥ 半屏 Panel 不与 active 争抢（单窗/panel 世界零变化）----

    @Test fun `半屏panel节点更多也不夺走active`() {
        val activeChat = mainRoot(withBar = false, fill = 8) // 全屏聊天页
        val panel = N(className = "android.view.ViewGroup", rect = NodeRect(0, 0, 540, 2400)).apply {
            addAll((0 until 60).map { text("panel$it") })
        }
        val choice = MainRootSelection.select(activeChat, activeWindowId = 31, candidates = listOf(
            candidate(0, activeChat, 31), candidate(1, panel, 45),
        ))
        assertFalse("面积≠最大观测根（≈全屏）者出局——保持 active", choice.changedRoot)
        assertSame(activeChat, choice.root)
    }

    // ---- ⑦ 确定性：同规格候选 windowId 升序破平，重复调用同结果 ----

    @Test fun `确定性破平与可重复性`() {
        val float = floatRoot()
        val a = mainRoot(withBar = false, fill = 20)
        val b = mainRoot(withBar = false, fill = 20)
        val first = MainRootSelection.select(float, 20, listOf(candidate(0, float, 20), candidate(1, a, 52), candidate(2, b, 31)))
        val second = MainRootSelection.select(float, 20, listOf(candidate(0, float, 20), candidate(2, b, 31), candidate(1, a, 52)))
        assertSame("windowId 小者胜（与清单顺序无关）", b, first.root)
        assertSame(first.root, second.root)
        assertEquals(first.windowId, second.windowId)
    }

    // ---- ⑧ 无更优候选（浮窗们并存、无主内容根）→ 保持 active 并附清单摘要 ----

    @Test fun `浮窗为唯一TARGET窗时保持active并附清单摘要`() {
        val float = floatRoot()
        val choice = MainRootSelection.select(float, activeWindowId = 20, candidates = listOf(
            candidate(0, float, 20),
            candidate(1, floatRoot(fill = 3), 21),
        ))
        assertFalse(choice.changedRoot)
        assertSame(float, choice.root)
        assertTrue("多 TARGET 窗并存的饿死形态附清单摘要（下次 live 定位）",
            choice.summary.orEmpty().contains("main_root_selection_v1"))
        assertTrue(choice.summary.orEmpty().contains("windows=2"))
        assertTrue(choice.summary.orEmpty().contains("kept=active"))
    }

    @Test fun `节点计数有界且计数内包含子树`() {
        // 结构行为锚定：boundedNodeCount 经公开选取行为可观察——节点多者胜、空根计 1。
        val small = floatRoot(fill = 2)
        val big = mainRoot(withBar = false, fill = 40)
        val choice = MainRootSelection.select(small, 20, listOf(candidate(0, small, 20), candidate(1, big, 31)))
        assertSame(big, choice.root)
    }
}
