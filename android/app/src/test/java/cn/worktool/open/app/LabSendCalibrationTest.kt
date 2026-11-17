/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.CalibratedChatEvidenceRegistry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    fun `reviewed lab version registers profile without adjudication`() {
        assertTrue(LabSendCalibration.install("5.0.13(84802)"))
        assertFalse(TrustedSendV2EnableSwitch.enabled())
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

    /**
     * WP-4（2026-11-17）：Lab 常量是档案的"同值拷贝"（dossier _provenance.consumer 自述）。
     * 本测试把注册后的 profile 与 docs/calib/chat-evidence-5_0_13-84802.json 的
     * profile 段逐字段对照——任一侧漂移（id/rid/class/几何/failureIndicator/
     * evidenceRef/appVersion）即红，消除手抄漂移静默面。
     */
    @Test
    fun `lab constants stay field-by-field identical to the archived dossier`() {
        val dossier = generateSequence(java.io.File(".").canonicalFile) { it.parentFile }
            .map { java.io.File(it, "docs/calib/chat-evidence-5_0_13-84802.json") }
            .first { it.isFile }
        val root = kotlinx.serialization.json.Json.parseToJsonElement(dossier.readText()).jsonObject
        val profileJson = root.getValue("profile").jsonObject
        assertTrue(LabSendCalibration.install("5.0.13(84802)"))
        val profile = CalibratedChatEvidenceRegistry.lookup("5.0.13(84802)")!!

        fun expectSelector(field: String, actual: cn.worktool.open.core.accessibility.rules.SelectorDef) {
            val spec = profileJson.getValue(field).jsonObject
            assertEquals("$field.id", spec.getValue("id").jsonPrimitive.content, actual.id)
            val match = spec.getValue("match").jsonObject
            assertEquals("$field.resourceId", match.getValue("resourceId").jsonPrimitive.content, actual.match.resourceId)
            val expectedClass = match["className"]?.jsonPrimitive?.content
            assertEquals("$field.className", expectedClass, actual.match.className)
        }
        assertEquals("appVersion", profileJson.getValue("appVersion").jsonPrimitive.content, profile.appVersion)
        expectSelector("chatTitle", profile.chatTitle)
        expectSelector("messageList", profile.messageList)
        expectSelector("messageRow", profile.messageRow)
        expectSelector("rowTextNode", profile.rowTextNode)
        expectSelector("outgoingMarker", profile.outgoingMarker)
        expectSelector("chatInput", profile.chatInput)
        expectSelector("sendButton", profile.sendButton)
        assertTrue("outgoingGeometry", profileJson.getValue("outgoingGeometry").jsonObject.getValue("markerCenterInRightHalf").jsonPrimitive.boolean)
        assertTrue(profile.outgoingGeometry?.markerCenterInRightHalf == true)
        assertNull("failureIndicator stays NOT_EVIDENCED", profile.failureIndicator)
        assertEquals("evidenceRef", "docs/calib/chat-evidence-5_0_13-84802.json", profile.evidenceRef)
    }

}
