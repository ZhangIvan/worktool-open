/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1 主线程 Keystore 解密移后台：MainActivity onStart 线程形态锁
 * （JVM 源码形态断言，同 WecomDetectionStateTest 既有风格；不强行 UI 测试）。
 *
 * 锁三点：
 * 1. credentialStore.load()（AndroidKeystore 解密）只在 onStart 派发的后台 Thread 内调用；
 * 2. 主线程回填路径 = mainHandler.post（结果应用/路由判定回 UI 线程）；
 * 3. 在途去重经 StartupLoadCoordinator（beginLoad/markApplied 成对）。
 */
class MainActivityStartupThreadingTest {

    private fun source(): String =
        File("src/main/java/cn/worktool/open/app/MainActivity.kt").readText()

    @Test
    fun `cold route never loads keystore in onCreate`() {
        val create = source().substringAfter("override fun onCreate(").substringBefore("override fun onStart()")
        assertFalse(create.contains("OnboardingForms.launchRoute"))
        assertFalse(create.contains("credentialStore.load()"))
        assertTrue(create.contains("setContentView"))
        assertTrue(source().contains("AppLaunchRoute.decide(creds != null && loadedAddress != null"))
    }

    @Test
    fun `onStart不再主线程解密-load只在后台Thread块内调用`() {
        val src = source()
        val start = src.substringAfter("override fun onStart()").substringBefore("override fun onResume()")
        val backgroundBlock = start.substringAfter("Thread {").substringBefore("}.start()")
        // load 调用点必须且只能在后台块内（判定剥离注释行：注释提及调用不算主线程调用）
        val mainThreadCode = start.substringBefore("Thread {")
            .lineSequence().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertFalse(
            "onStart 主线程段不得直接调用 credentialStore.load()",
            mainThreadCode.contains("credentialStore.load()"),
        )
        assertTrue(
            "后台线程内须执行 credentialStore.load()（Keystore 解密移后台）",
            backgroundBlock.contains("CredentialCommitAuthority.snapshot(credentialStore)"),
        )
        // 结果回主线程（Handler.post），非后台线程直接触 UI
        assertTrue(backgroundBlock.contains("mainHandler.post"))
    }

    @Test
    fun `onStart在途去重与回填解锁成对出现`() {
        val src = source()
        val start = src.substringAfter("override fun onStart()").substringBefore("override fun onResume()")
        assertTrue("onStart 须先经 beginLoad 去重再派发", start.contains("startupLoad.beginLoad(settings.serverAddress)"))
        assertTrue(
            "回填主线程时须 markApplied 解锁下一轮 onStart",
            start.contains("startupLoad.markApplied(ticket, settings.serverAddress)"),
        )
    }

    @Test
    fun `加载中状态如实呈现不阻塞`() {
        val src = source()
        assertTrue(
            "凭据就绪前须显示加载中（strings 资源 main_session_detail_loading）",
            src.contains("R.string.main_session_detail_loading"),
        )
    }

    @Test
    fun `有效代次应用段保留路由自启判定与渲染`() {
        val src = source()
        val apply = src.substringAfter("private fun applyStartupData(").substringBefore("override fun onResume()")
        assertTrue(apply.contains("StartupLoadCoordinator.decide(creds, loadedAddress)"))
        assertTrue(apply.contains("SessionAutoStart.decide(runtime.isStartingOrRunning(), creds, baseUrl)"))
        assertTrue(apply.contains("runtime.start(creds, baseUrl, owner = startupOwner)"))
        assertTrue(apply.contains("renderSessionDetail(creds.deviceId, creds.sessionId)"))
        assertTrue(apply.contains("PairingActivity::class.java"))
    }

    // ---- W2G-3：applyStartupData 主线程段 binder 消除（U2）----

    @Test
    fun `applyStartupData 纯消费快照-主线程零 binder 直调`() {
        val src = source()
        val apply = src.substringAfter("private fun applyStartupData(").substringBefore("override fun onResume()")
        // 剥离注释行（// 与 KDoc 续行 *）后判代码段
        val code = apply.lineSequence()
            .filterNot { it.trim().startsWith("//") }
            .filterNot { it.trim().startsWith("*") }
            .joinToString("\n")
        assertFalse(
            "applyStartupData（主线程 post 回调）不得直调 AccessibilityServiceGate.isAuthorized",
            code.contains("AccessibilityServiceGate.isAuthorized("),
        )
        assertFalse(
            "applyStartupData（主线程 post 回调）不得直调 Settings.canDrawOverlays",
            code.contains("Settings.canDrawOverlays("),
        )
        assertTrue(
            "路由判定消费后台 a11y 快照入参",
            code.contains("a11yAuthorized, settings.guideSkipAccessibility"),
        )
        assertTrue(
            "悬浮窗启动判定消费后台 overlay 快照入参",
            code.contains("settings.floatWindowEnabled && overlaysAllowed"),
        )
    }

    @Test
    fun `启动应用段两 binder 读并入 onStart 后台块`() {
        val src = source()
        val start = src.substringAfter("override fun onStart()").substringBefore("override fun onResume()")
        val backgroundBlock = start.substringAfter("Thread {").substringBefore("}.start()")
        assertTrue(
            "后台块须读取无障碍 enabled 设置项",
            backgroundBlock.contains("AccessibilityServiceGate.isAuthorized(this@MainActivity)"),
        )
        assertTrue(
            "后台块须读取 overlay 授权（Settings.canDrawOverlays）",
            backgroundBlock.contains("Settings.canDrawOverlays(this@MainActivity)"),
        )
        assertTrue(
            "回填调用须把两快照传给 applyStartupData",
            backgroundBlock.contains("applyStartupData(data.first.first, ticket.serverAddress, a11yAuthorized, overlaysAllowed)"),
        )
    }
}
