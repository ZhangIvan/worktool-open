/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CR Q4：POST_NOTIFICATIONS 请求门判定（[NotificationPermissionGate.needsRequest]）。
 * 语义：API 33+ 且未授予且本进程未请求过 → 才请求；拒绝后（已请求过）不重复骚扰。
 */
class NotificationPermissionGateTest {

    @Test
    fun `API33未授予未请求过-需要请求`() {
        assertTrue(NotificationPermissionGate.needsRequest(sdkInt = 33, granted = false, alreadyRequested = false))
        assertTrue(NotificationPermissionGate.needsRequest(sdkInt = 34, granted = false, alreadyRequested = false))
    }

    @Test
    fun `API低于33-无运行时通知权限-永不请求`() {
        assertFalse(NotificationPermissionGate.needsRequest(sdkInt = 26, granted = false, alreadyRequested = false))
        assertFalse(NotificationPermissionGate.needsRequest(sdkInt = 32, granted = false, alreadyRequested = false))
    }

    @Test
    fun `已授予-不请求`() {
        assertFalse(NotificationPermissionGate.needsRequest(sdkInt = 33, granted = true, alreadyRequested = false))
    }

    @Test
    fun `本进程已请求过-拒绝后不重复骚扰`() {
        // 引导页请求过（无论授予/拒绝）→ 主界面入口不再弹；反之亦然（共享 once 门）。
        assertFalse(NotificationPermissionGate.needsRequest(sdkInt = 33, granted = false, alreadyRequested = true))
    }

    @Test
    fun `已授予优先于已请求标记-两条件独立`() {
        assertFalse(NotificationPermissionGate.needsRequest(sdkInt = 33, granted = true, alreadyRequested = true))
    }

    // ---- W2G-5：拒绝恢复判定（一次性提示 + 设置深链入口，U4 恢复路径缺口）----

    @Test
    fun `请求过且仍拒绝-需要一次恢复提示`() {
        assertTrue(
            NotificationPermissionGate.needsRecoveryHint(sdkInt = 33, granted = false, alreadyRequested = true, hintShown = false),
        )
        assertTrue(
            NotificationPermissionGate.needsRecoveryHint(sdkInt = 34, granted = false, alreadyRequested = true, hintShown = false),
        )
    }

    @Test
    fun `已授予或本进程未请求过-不需要恢复提示`() {
        // 已授予：无缺口；未请求过：请求门自身还没走完，不提前提示
        assertFalse(NotificationPermissionGate.needsRecoveryHint(sdkInt = 33, granted = true, alreadyRequested = true, hintShown = false))
        assertFalse(NotificationPermissionGate.needsRecoveryHint(sdkInt = 33, granted = false, alreadyRequested = false, hintShown = false))
    }

    @Test
    fun `恢复提示只做一次-提示过不再打扰`() {
        assertFalse(NotificationPermissionGate.needsRecoveryHint(sdkInt = 33, granted = false, alreadyRequested = true, hintShown = true))
    }

    @Test
    fun `API低于33-无运行时通知权限-不需要恢复提示`() {
        assertFalse(NotificationPermissionGate.needsRecoveryHint(sdkInt = 32, granted = false, alreadyRequested = true, hintShown = false))
    }

    @Test
    fun `恢复路径源码形态-两入口转发与深链常量在位`() {
        val gate = java.io.File("src/main/java/cn/worktool/open/app/NotificationPermissionGate.kt").readText()
        assertTrue("门内须消费请求结果（onPermissionResult）", gate.contains("fun onPermissionResult(activity: Activity, grantResults: IntArray)"))
        assertTrue("一次性提示语义：先判 needsRecoveryHint 再置位", gate.contains("recoveryHintShownThisProcess = true"))
        assertTrue("请求码公开供两入口过滤", gate.contains("const val REQUEST_CODE = 1001"))
        assertTrue("resetForTest 须同时重置提示标记", gate.contains("recoveryHintShownThisProcess = false"))
        val main = java.io.File("src/main/java/cn/worktool/open/app/MainActivity.kt").readText()
        assertTrue(
            "主界面设置 tab 须有 ACTION_APP_NOTIFICATION_SETTINGS 深链入口",
            main.contains("Settings.ACTION_APP_NOTIFICATION_SETTINGS"),
        )
        assertTrue("主界面须转发权限结果回调", main.contains("NotificationPermissionGate.onPermissionResult(this, grantResults)"))
        val guide = java.io.File("src/main/java/cn/worktool/open/app/SetupGuideActivity.kt").readText()
        assertTrue("引导页须转发权限结果回调", guide.contains("NotificationPermissionGate.onPermissionResult(this, grantResults)"))
    }
}
