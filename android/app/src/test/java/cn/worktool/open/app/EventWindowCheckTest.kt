/*
 * Copyright 2026-11-28 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只带元数据的假窗口源：每个窗口一行 "id a/f t类型"。 */
private class FakeWindows(vararg rows: String) : WindowCaptureSource<String, UiNode> {
    private val rows = rows.map { r -> r.trim().split(" ") }
    var current = true
    var throwOnWindows = false
    override val serviceIdentity: Any get() = this
    override fun isCurrentService(): Boolean = current
    override fun windows(): List<String> { if (throwOnWindows) error("binder failed"); return rows.map { it.joinToString(" ") } }
    private fun f(w: String) = w.split(" ")
    override fun flags(window: String) = CaptureWindowFlags(f(window)[1] == "a+", f(window)[2] == "f+")
    override fun type(window: String): Int = f(window)[3].removePrefix("t").toInt()
    override fun id(window: String): Int = f(window)[0].toInt()
    override fun geometry(window: String) = CaptureWindowGeometry(0, NodeRect(0, 0, 0, 0))
    override fun activeRoot(): UiNode? = error("预检不得读根节点")
    override fun root(window: String): UiNode? = error("预检不得读根节点")
    override fun rootFacts(root: UiNode): CaptureRootFacts = error("预检不得读根节点")
    override fun releaseRoot(root: UiNode) = Unit
}

/** 2026-11-28 独立审计：事件窗口预检（纯元数据）的五个分支此前没有直接测试。 */
class EventWindowCheckTest {
    private val ok = FakeWindows("2977 a- f- t3", "2986 a- f- t3", "3003 a- f- t1", "3002 a+ f+ t1") // 真机会话页实测清单

    @Test fun activeFocusedApplicationWindowMatches() {
        assertNull(eventWindowCheck(ok, 3002))
    }

    @Test fun eventFromAnotherWindowNamesTheActiveWindow() {
        val why = eventWindowCheck(ok, 3003)!!
        assertTrue(why, why.startsWith("evt-window=3003 active=3002a+f+t1 wins=[2977a-f-t3,2986a-f-t3,3003a-f-t1,3002a+f+t1]"))
    }

    @Test fun noUniqueForegroundWindowIsRefused() {
        assertTrue(eventWindowCheck(FakeWindows("7 a- f- t1"), 7)!!.startsWith("foreground=0"))
        assertTrue(eventWindowCheck(FakeWindows("7 a+ f- t1", "8 a- f+ t1"), 7)!!.startsWith("foreground=2"))
        val stale = ok.also { it.current = false }
        assertEquals("service-not-current", eventWindowCheck(stale, 3002))
    }

    @Test fun activeButNotFocusedOrNotApplicationIsRefused() {
        assertTrue(eventWindowCheck(FakeWindows("7 a+ f- t1"), 7)!!.startsWith("evt-window=7 flags=7a+f-t1"))
        assertTrue(eventWindowCheck(FakeWindows("7 a+ f+ t2"), 7)!!.startsWith("evt-window=7 type=2"))
    }

    @Test fun readFailuresAndOversizedInventoryAreRefusedConservatively() {
        val broken = FakeWindows("7 a+ f+ t1").also { it.throwOnWindows = true }
        assertTrue(eventWindowCheck(broken, 7)!!.startsWith("window-metadata-read-failed"))
        val many = FakeWindows(*(1..33).map { "$it a- f- t1" }.toTypedArray())
        assertTrue(eventWindowCheck(many, 1)!!.startsWith("windows=33"))
    }
}
