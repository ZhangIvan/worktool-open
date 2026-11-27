/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import cn.worktool.open.app.CaptureInstallOrigin
import cn.worktool.open.app.CaptureProfileAvailability
import cn.worktool.open.app.TargetAppVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lab 采集验收装配位的材料与装配路径（2026-11-27）。材料经**生产同一条**装配路径
 * （BundledCaptureProfiles.load 内部重载 → CaptureProfileRegistry.install/review/select）。
 */
class LabCaptureProfileTest {
    private val target = TargetAppVersion("5.0.13", 84802L)
    private val now = { 1_795_000_000_000L } // 2026-11 下旬，落在验收窗口内且晚于签署时刻

    @Test
    fun materialsPassTheProductionAssembler() {
        val load = LabCaptureProfile.load("合成验收群", target, now)
        assertEquals(CaptureProfileAvailability.READY, load.availability)
        assertNotNull(load.profile)
        // 同一份材料二次装配幂等（注册表拒绝「同号不同材料」，不会拒绝相同材料）。
        assertEquals(CaptureProfileAvailability.READY, LabCaptureProfile.load("合成验收群", target, now).availability)
    }

    @Test
    fun installedVersionMismatchClosesCapture() {
        assertEquals(
            CaptureProfileAvailability.VERSION_MISMATCH,
            LabCaptureProfile.load("合成验收群", TargetAppVersion("5.0.13", 84803L), now).availability,
        )
    }

    @Test
    fun futureSignOffOrExpiredWindowIsRefused() {
        // 签署时刻相对设备时钟「在未来」不可激活。
        assertEquals(
            CaptureProfileAvailability.INVALID,
            LabCaptureProfile.load("合成验收群", target) { 1_794_000_000_000L - 1 }.availability,
        )
        // 超出有效期同样不可激活。
        assertEquals(
            CaptureProfileAvailability.INVALID,
            LabCaptureProfile.load("合成验收群", target) { 1_900_000_000_000L + 1 }.availability,
        )
    }

    @Test
    fun blankTitleInstallsNothing() {
        assertNull(LabCaptureProfile.overrideFor("   "))
        val installed = LabCaptureProfile.overrideFor(" 合成验收群 ")!!
        assertEquals(LabCaptureProfile.PROFILE_ID, (installed.origin as CaptureInstallOrigin.DeviceCalibrated).signOff.profileId)
        assertEquals(target, installed.version)
    }

    @Test
    fun specRecognisesBothIncomingSkeletons() {
        // 2026-11-27 真人样本：只认机器人行骨架会把真人消息当出向行跳过。验收档案必须同时校准两种骨架。
        val spec = LabCaptureProfile.spec()
        assertEquals("android.view.ViewGroup", spec.inboundMarkerClass)
        assertEquals(1, spec.bodyDepth)
        assertEquals("android.widget.ImageView", spec.inboundAvatarClass)
        assertEquals(3, spec.bodyDepthWithAvatar)
    }

    @Test
    fun descriptorClaimsReviewedAndBindsTheOriginalSourceSubset() {
        val descriptor = Json.parseToJsonElement(LabCaptureProfile.descriptorBytes().toString(Charsets.UTF_8)).jsonObject
        assertEquals("reviewed-device-calibration", descriptor["status"]!!.jsonPrimitive.content)
        assertEquals(
            setOf("schemaVersion", "status", "algorithm", "sources", "target"),
            descriptor.keys,
        )
        assertEquals("84802", descriptor["target"]!!.jsonObject["versionCode"]!!.jsonPrimitive.content)
        // 三份证据哈希两两不同（复核记录校验器的防伪条件）。
        val hashes = listOf(
            cn.worktool.open.app.MessageCollectionProfiles.sha256(LabCaptureProfile.descriptorBytes()),
            LabCaptureProfile.PAGE_EVIDENCE_SHA256,
            LabCaptureProfile.READER_EVIDENCE_SHA256,
        )
        assertEquals(3, hashes.toSet().size)
        for (h in hashes) assertTrue(h, Regex("[0-9a-f]{64}").matches(h))
    }
}
