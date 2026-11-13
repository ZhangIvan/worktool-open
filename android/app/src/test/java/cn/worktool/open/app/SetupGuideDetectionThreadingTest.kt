/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W2G-2 SetupGuide 检测读后台化（U1 消除）：5s 轮询驱动的 refreshDetections
 * 不再在主线程做系统 binder 读（Settings.Secure enabled 项 / PowerManager
 * 电池豁免查询），系统查询移入 BackgroundPreparation worker 块，UI 只消费
 * GuideDetections 快照重渲染（JVM 源码形态断言，同 MainActivityStartupThreadingTest 风格）。
 */
class SetupGuideDetectionThreadingTest {

    private fun source(): String =
        File("src/main/java/cn/worktool/open/app/SetupGuideActivity.kt").readText()

    private fun refreshBlock(): String =
        source().substringAfter("private fun refreshDetections()").substringBefore("/** 快照→三卡状态映射")

    @Test
    fun `refreshDetections 主线程段无系统 binder 直调`() {
        val refresh = refreshBlock()
        // 主线程执行段 = 派发前代码 + 结果回填回调（worker 负载块除外）；注释提及不算调用。
        val mainThreadCode = (
            refresh.substringBefore("detectionPreparation.start({") +
                refresh.substringAfter("}) { result ->")
            ).lineSequence().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertFalse("不得主线程直调 AccessibilityServiceGate.isAuthorized", mainThreadCode.contains("AccessibilityServiceGate.isAuthorized("))
        assertFalse("不得主线程直调 isIgnoringBatteryOptimizations", mainThreadCode.contains("isIgnoringBatteryOptimizations("))
        assertFalse("不得主线程 getSystemService(PowerManager", mainThreadCode.contains("getSystemService(PowerManager"))
        assertFalse("不得主线程 Settings.Secure 读", mainThreadCode.contains("Settings.Secure"))
    }

    @Test
    fun `系统查询移入 worker 块并经快照回主线程应用`() {
        val refresh = refreshBlock()
        assertTrue("须经有界准备器派发（在途去重）", refresh.contains("detectionPreparation.start("))
        val workerBlock = refresh.substringAfter("detectionPreparation.start({").substringBefore("}) { result ->")
        assertTrue(
            "worker 块内须读 enabled 设置项（AccessibilityServiceGate）",
            workerBlock.contains("AccessibilityServiceGate.isAuthorized(app)"),
        )
        assertTrue(
            "worker 块内须读电池豁免（PowerManager）",
            workerBlock.contains("isIgnoringBatteryOptimizations(app.packageName)"),
        )
        val applyBlock = refresh.substringAfter("}) { result ->")
        assertTrue("回填段须有 finish/isDestroyed 守卫", applyBlock.contains("isFinishing || isDestroyed"))
        assertTrue("回填段只写快照并重渲染", applyBlock.contains("detections = it"))
        assertTrue(applyBlock.contains("renderDetections()"))
    }

    @Test
    fun `5s 轮询与快照渲染结构保留`() {
        val src = source()
        assertTrue("轮询周期常量保留", src.contains("POLL_MILLIS = 5_000L"))
        val poll = src.substringAfter("private val poll = object : Runnable").substringBefore("override fun onCreate(")
        assertTrue("轮询入口仍为 refreshDetections", poll.contains("refreshDetections()"))
        val render = src.substringAfter("private fun renderDetections()").substringBefore("// ---- 渲染 ----")
        assertTrue("卡 a 消费快照 a11yAuthorized", render.contains("detections.a11yAuthorized"))
        assertTrue("卡 b 消费快照 batteryExempt", render.contains("detections.batteryExempt"))
        assertTrue("卡 c 保留用户手动确认位", render.contains("manualConfirmed = previous.manualConfirmed"))
        assertTrue("onDestroy 须关闭检测准备器", src.contains("detectionPreparation.close()"))
    }
}
