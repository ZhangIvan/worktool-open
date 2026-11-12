/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W2G-4 悬浮窗运行期权限撤销自愈（U3 消除）：refresh 1s 循环低频复查 overlay
 * 授权，撤销 → 撤回调 + 收面板 + 事件留痕 + 用户提示 + 停服务；onStartCommand
 * 一次性检查语义不变（JVM 源码形态断言）。
 */
class FloatControlRevocationSelfHealTest {

    private fun service(): String =
        File("src/main/java/cn/worktool/open/app/FloatControlService.kt").readText()

    @Test
    fun `refresh 链含低频权限复查与自停分支`() {
        val refresh = service().substringAfter("private val refresh = object : Runnable")
            .substringBefore("override fun onBind(")
        assertTrue(
            "复查须经低频节流常量（binder 读避开 1s 热路径）",
            refresh.contains("OVERLAY_RECHECK_EVERY_REFRESHES"),
        )
        assertTrue(
            "复查调用 Settings.canDrawOverlays",
            refresh.contains("Settings.canDrawOverlays(this@FloatControlService)"),
        )
        assertTrue(
            "撤销须转入自愈分支",
            refresh.contains("onOverlayPermissionRevoked()"),
        )
        assertTrue(
            "自愈后不再排下一轮刷新",
            refresh.substringAfter("onOverlayPermissionRevoked()").startsWith(")") || refresh.contains("return"),
        )
    }

    @Test
    fun `自愈分支收面板-留痕-提示-停服务`() {
        val src = service()
        val heal = src.substringAfter("private fun onOverlayPermissionRevoked()")
            .substringBefore("private fun renderButtons()")
        assertTrue("须撤刷新回调", heal.contains("mainHandler.removeCallbacks(refresh)"))
        assertTrue("须移除悬浮面板（幂等兜底）", heal.contains("removeOverlay()"))
        assertTrue("须事件留痕（SessionRuntime 状态 tab 日志）", heal.contains("appendDeviceSideEvent("))
        assertTrue("须用户提示 toast", heal.contains("R.string.float_revoked_self_heal"))
        assertTrue("须自停服务", heal.contains("stopSelf()"))
    }

    @Test
    fun `onStartCommand 一次性检查语义不变`() {
        val onStart = service().substringAfter("override fun onStartCommand(")
            .substringBefore("override fun onDestroy(")
        assertTrue(onStart.contains("Settings.canDrawOverlays(this)"))
        assertTrue(onStart.contains("START_NOT_STICKY"))
        assertTrue(onStart.contains("addOverlay()"))
    }

    @Test
    fun `runtime 暴露设备侧事件入口`() {
        val runtime = File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue(
            "SessionRuntime 须提供 appendDeviceSideEvent（转发 appendEvent）",
            runtime.contains("internal fun appendDeviceSideEvent(line: String) = appendEvent(line)"),
        )
    }

    @Test
    fun `strings 自愈提示键存在`() {
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("float_revoked_self_heal"))
    }
}
