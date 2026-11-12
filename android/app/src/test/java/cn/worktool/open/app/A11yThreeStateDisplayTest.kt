/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W2G-1 无障碍三态展示（enabled≠Bound 同屏可辨，BP-3 陷阱显形）源码形态锁
 * （JVM 源码形态断言，同 MainActivityStartupThreadingTest 既有风格）。
 *
 * 锁三点：
 * 1. renderStatusCard 同时消费两事实源（instance 绑定真值 + enabled 设置项快照）
 *    且三分支文案齐全（未授权 / 已授权未绑定 / 已连接隐藏）；
 * 2. enabled 快照只在 onStart 派发的后台 Thread 块内刷新（1s tick 主线程零
 *    Settings.Secure binder 读——不以周期轮询新引主线程调用，与 U1/U2 消除方向一致）；
 * 3. strings 新键存在且旧键（未授权文案/入口按钮）不删。
 */
class A11yThreeStateDisplayTest {

    private fun mainSource(): String =
        File("src/main/java/cn/worktool/open/app/MainActivity.kt").readText()

    @Test
    fun `renderStatusCard 同时消费两事实源且三分支文案齐全`() {
        val src = mainSource()
        val render = src.substringAfter("private fun renderStatusCard()").substringBefore("/** U6 企微版本行")
        // 双源：绑定真值（instance）+ enabled 设置项快照
        assertTrue(
            "须读绑定真值 WorkToolAccessibilityService.instance",
            render.contains("WorkToolAccessibilityService.instance != null"),
        )
        assertTrue(
            "须读 enabled 设置项快照 a11yAuthorizedSnapshot",
            render.contains("a11yAuthorizedSnapshot"),
        )
        // 三分支：未授权（现有文案）/ 已授权未绑定（新文案）/ 已连接（整块隐藏）
        assertTrue(render.contains("R.string.main_a11y_off"))
        assertTrue(render.contains("R.string.main_a11y_pending_bound"))
        assertTrue(render.contains("if (a11yConnected) View.GONE else View.VISIBLE"))
    }

    @Test
    fun `enabled 快照只在后台线程刷新-主线程零 binder 读`() {
        val src = mainSource()
        val load = src.substringAfter("private fun loadSessionData()").substringBefore("private fun applyStartupData")
        val mainThreadCode = load.substringBefore("Thread {")
            .lineSequence().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        val background = load.substringAfter("Thread {").substringBefore("}.start()")
        val postBlock = background.substringAfter("mainHandler.post {")
        assertFalse(
            "loadSessionData 主线程派发段不得直调 AccessibilityServiceGate.isAuthorized",
            mainThreadCode.contains("AccessibilityServiceGate.isAuthorized"),
        )
        assertTrue(
            "后台线程块内须读取 enabled 设置项（Settings.Secure binder 移后台）",
            background.contains("AccessibilityServiceGate.isAuthorized(this@MainActivity)"),
        )
        assertFalse(
            "post 回填段（主线程）不得再触发 binder 读，只消费后台结果",
            postBlock.contains("AccessibilityServiceGate.isAuthorized("),
        )
        assertTrue(
            "post 回填段须写快照字段供 renderStatusCard 消费",
            postBlock.contains("a11yAuthorizedSnapshot = a11yAuthorized"),
        )
    }

    @Test
    fun `strings 三态键齐全-旧键不删`() {
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue("新键 main_a11y_pending_bound（已授权未绑定文案）须存在", strings.contains("main_a11y_pending_bound"))
        assertTrue("旧键 main_a11y_off（未授权文案）不删", strings.contains("main_a11y_off"))
        assertTrue("旧键 main_a11y_open（跳设置入口按钮）不删", strings.contains("main_a11y_open"))
    }
}
