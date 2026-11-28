/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import cn.worktool.open.app.BundledCaptureProfiles
import cn.worktool.open.app.RoomReadResult
import cn.worktool.open.app.MessageRoomReader
import cn.worktool.open.app.OriginalApkTextTreeProfile
import cn.worktool.open.app.CaptureInstallOrigin
import cn.worktool.open.app.CaptureProfileAvailability
import cn.worktool.open.app.TargetAppVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val bundle = LabCaptureProfile.overrideFor(" 合成验收群 ")!!.bundle
        assertEquals(LabCaptureProfile.PROFILE_ID, (bundle.origin as CaptureInstallOrigin.DeviceCalibrated).signOff.profileId)
        assertEquals(target, bundle.version)
    }

    @Test
    fun bundleWithoutItsOwnBytesFallsBackToTheUncalibratedAsset() {
        // 2026-11-27 真机端到端抓到的缺口：装配位只换档案包、字节仍从 APK 资产读 → 读到入包的未校准描述档，
        // 设备报「采集描述档尚未完成实机校准」。此前的单测走带自定义加载器的内部重载，所以全绿。
        val orphan = BundledCaptureProfiles.CaptureMaterialSource(LabCaptureProfile.overrideFor("合成验收群")!!.bundle) { name ->
            java.io.File("src/main/assets/$name").readBytes()
        }
        val load = BundledCaptureProfiles.loadWith(orphan, { target }, { _: String -> error("unused") }, now)
        assertEquals(CaptureProfileAvailability.UNREVIEWED_DESCRIPTOR, load.availability)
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
    fun acceptanceModeFollowsTheInstalledMaterialSource() {
        // 只有装入了材料来源（带采集标题的构建）才走产品配对路径；未带属性的 lab 构建保持原回路。
        val before = BundledCaptureProfiles.materialSource
        try {
            BundledCaptureProfiles.materialSource = null
            assertFalse(LabCaptureProfile.acceptanceMode())
            BundledCaptureProfiles.materialSource = LabCaptureProfile.overrideFor("合成验收群")
            assertTrue(LabCaptureProfile.acceptanceMode())
        } finally {
            BundledCaptureProfiles.materialSource = before
        }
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

    @Test
    fun evidenceHashesBindToTheCommittedFiles() {
        // 复核记录里的证据哈希必须等于仓库内对应文件的 sha256（2026-11-28 独立审计：此前绑定的是旧证据）。
        val dir = "src/test/resources/capture/wecom-5_0_13-84802/"
        fun sha(name: String) = cn.worktool.open.app.MessageCollectionProfiles.sha256(java.io.File(dir + name).readBytes())
        assertEquals(sha("group-chat-incoming-human-structure-probe.txt"), LabCaptureProfile.PAGE_EVIDENCE_SHA256)
        assertEquals(sha("group-chat-incoming-robot-reply-sanitized.xml"), LabCaptureProfile.READER_EVIDENCE_SHA256)
    }

    @Test
    fun deviceSpecVerifiesTheRealHumanPage() {
        // 设备上真正运行的 spec()（而不是测试里的手抄副本）在真人页面的真实无障碍树上恰好识别两条入向行。
        val page = probeTree("capture/wecom-5_0_13-84802/group-chat-incoming-human-structure-probe.txt")
        val result = MessageRoomReader.readRoom(page, LabCaptureProfile.spec())
        assertTrue("$result", result is RoomReadResult.Verified)
        val messages = OriginalApkTextTreeProfile.parseVerifiedRows((result as RoomReadResult.Verified).rows, LabCaptureProfile.spec())
        assertEquals(2, messages.size)
        assertTrue(messages.all { it.sender == 0 && it.textType == 1 })
    }
}
