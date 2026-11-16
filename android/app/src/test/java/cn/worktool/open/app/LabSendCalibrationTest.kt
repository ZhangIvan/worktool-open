/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W8 A3 lab 装配位纪律测试：flag 恒空=零装配零注册（生产语义逐字不变）；
 * 仅 labDebug 构建注入的版本串才注册档案并翻开关；幂等；未知版本拒绝。
 */
class LabSendCalibrationTest {

    @After
    fun resetSwitch() {
        TrustedSendV2EnableSwitch.explicitlyEnabledByUserAdjudication = false
    }

    @Test
    fun `empty flag never installs anything`() {
        // registry 为 append-only（复审纪律设计，无注销）；本测只断言空 flag 的无操作语义：
        // 返回 false + 开关保持关。注册面 absence 由 JVM 全新进程/先序保证，不在此断言
        //（测试乱序下其他用例可能已注册同版本——注册本身无害，开关才是授权面）。
        assertFalse(LabSendCalibration.install(""))
        assertFalse(LabSendCalibration.install("   "))
        assertFalse(TrustedSendV2EnableSwitch.enabled())
    }

    @Test
    fun `unknown version is refused`() {
        assertFalse(LabSendCalibration.install("9.9.9(00000)"))
        assertFalse(TrustedSendV2EnableSwitch.enabled())
    }

    @Test
    fun `only an exact reviewed build flag can enable the adapter`() {
        for (flag in listOf("5.0.13", "5.0.13(99999)", "5.0.13(", "5.0.13(84802)junk")) {
            assertFalse(flag, LabSendCalibration.install(flag))
            assertFalse(flag, TrustedSendV2EnableSwitch.enabled())
        }
    }

    @Test
    fun `reviewed lab version registers profile and flips switch idempotently`() {
        assertTrue(LabSendCalibration.install("5.0.13(84802)"))
        assertTrue(TrustedSendV2EnableSwitch.enabled())
        val profile = CalibratedChatEvidenceRegistry.lookup("5.0.13(84802)")
        assertTrue(profile != null)
        assertNull(CalibratedChatEvidenceRegistry.lookup("5.0.13"))
        assertNull(CalibratedChatEvidenceRegistry.lookup("5.0.13(99999)"))
        assertTrue(LabSendCalibration.install("5.0.13(84802)"))
        assertEquals(1, CalibratedChatEvidenceRegistry.registeredVersions().count { it == "5.0.13(84802)" })
        // 档案诚实面：failureIndicator=null（W8 轨迹实证非失败独占）；几何谓词在位。
        assertEquals(null, profile!!.failureIndicator)
        assertTrue(profile.outgoingGeometry?.markerCenterInRightHalf == true)
    }


}
