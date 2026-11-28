/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 带档案构建（-PworktoolCaptureProfile=<gen-capture-profile.py 输出的 kotlin/>）才编译的单测（2026-11-28）：
 * 生成的提供者经**生产同一条**装配路径（BundledCaptureProfiles.loadWith → CaptureProfileRegistry.install/review/select）
 * 走到 READY，材料/签署/结构互相绑定，有效期与目标版本的拒绝语义不因「是生成物」而放松。
 * 默认构建下本文件不参与编译（它引用的 ReviewedCaptureProfileProvider 只存在于注入目录）。
 */
class ProductCaptureProfileInjectedTest {
    private val target = ReviewedCaptureProfileProvider.TARGET

    /** 有效窗口内且不早于签署时刻（生成器保证 signedAt <= validFrom）。 */
    private val inWindow = { ReviewedCaptureProfileProvider.VALID_FROM_MILLIS + 60_000L }
    private val source get() = ProductCaptureProfileAssembly.materialSource()!!

    @Test
    fun theInjectedAssemblyHandsOutTheGeneratedProvider() {
        assertTrue(ProductCaptureProfileAssembly.injected)
        // 来源对象含函数引用、出身类按身份比较——所以比较有意义的部分：版本、签署、读取结构、材料字节。
        val direct = ReviewedCaptureProfileProvider.materialSource()
        assertEquals(direct.bundle.version, source.bundle.version)
        assertEquals(direct.bundle.origin.signOff, source.bundle.origin.signOff)
        assertEquals(direct.bundle.origin.roomReaderSpec, source.bundle.origin.roomReaderSpec)
        assertArrayEquals(
            direct.loadAsset("message-text-original-profile.json"),
            source.loadAsset("message-text-original-profile.json"),
        )
    }

    @Test
    fun reviewedProfilePassesTheProductionAssembler() {
        val load = BundledCaptureProfiles.loadWith(
            source, { target }, { _: String -> error("default loader must not be used") }, inWindow,
        )
        assertEquals(CaptureProfileAvailability.READY, load.availability)
        val active = load.profile!!
        assertEquals(ReviewedCaptureProfileProvider.PROFILE_ID, active.profile.approval.profileId)
        assertEquals(ReviewedCaptureProfileProvider.TITLE, active.profile.approval.title)
        assertEquals(ReviewedCaptureProfileProvider.ROOM_TYPE, active.profile.approval.roomType)
        assertEquals(target, TargetAppVersion(active.profile.identity.versionName, active.profile.identity.versionCode))
        assertEquals(ReviewedCaptureProfileProvider.SIGNED_BY, active.signOff?.signedBy)
        // 同一份材料二次装配幂等（注册表接受相同材料的重装，拒绝同号不同材料）。
        assertEquals(
            CaptureProfileAvailability.READY,
            BundledCaptureProfiles.loadWith(source, { target }, { _: String -> error("unused") }, inWindow).availability,
        )
    }

    @Test
    fun installedVersionMismatchClosesCapture() {
        val upgraded = TargetAppVersion(target.name, target.code + 1)
        assertEquals(
            CaptureProfileAvailability.VERSION_MISMATCH,
            BundledCaptureProfiles.loadWith(source, { upgraded }, { _: String -> error("unused") }, inWindow).availability,
        )
        assertEquals(
            CaptureProfileAvailability.VERSION_MISMATCH,
            BundledCaptureProfiles.loadWith(source, { null }, { _: String -> error("unused") }, inWindow).availability,
        )
    }

    @Test
    fun outsideTheValidityWindowNothingIsActivated() {
        fun loadAt(clock: Long) =
            BundledCaptureProfiles.loadWith(source, { target }, { _: String -> error("unused") }, { clock }).availability
        assertEquals(CaptureProfileAvailability.INVALID, loadAt(ReviewedCaptureProfileProvider.VALID_FROM_MILLIS - 1))
        assertEquals(CaptureProfileAvailability.INVALID, loadAt(ReviewedCaptureProfileProvider.VALID_UNTIL_MILLIS))
    }

    @Test
    fun materialsAreTheGeneratedBytesAndTheSignOffBindsThem() {
        val origin = source.bundle.origin
        val descriptor = source.loadAsset("message-text-original-profile.json")
        val reviewName = MessageCaptureReviewValidator.expectedFileName(ReviewedCaptureProfileProvider.PROFILE_ID)
        val review = source.loadAsset(reviewName)
        val descriptorSha = MessageCollectionProfiles.sha256(descriptor)
        val reviewSha = MessageCollectionProfiles.sha256(review)
        assertEquals(ReviewedCaptureProfileProvider.DESCRIPTOR_SHA256, descriptorSha)
        assertEquals(ReviewedCaptureProfileProvider.REVIEW_RECORD_SHA256, reviewSha)
        assertEquals(descriptorSha, origin.signOff.descriptorSha256)
        assertEquals(reviewSha, origin.signOff.reviewRecordSha256)
        assertTrue(
            origin.signOff.binds(ReviewedCaptureProfileProvider.PROFILE_ID, descriptorSha, reviewSha, origin.roomReaderSpec),
        )
        val record = (MessageCaptureReviewValidator.validate(review, reviewName) as MessageCaptureReviewValidation.Valid).record
        assertEquals(descriptorSha, record.descriptorSha256)
        assertEquals(ReviewedCaptureProfileProvider.PAGE_EVIDENCE_SHA256, record.pageEvidenceSha256)
        assertEquals(ReviewedCaptureProfileProvider.READER_EVIDENCE_SHA256, record.roomReaderEvidenceSha256)
        assertEquals(ReviewedCaptureProfileProvider.VALID_FROM_MILLIS, record.validFrom)
        assertEquals(ReviewedCaptureProfileProvider.VALID_UNTIL_MILLIS, record.expiresAt)
        assertEquals(target.name, record.versionName)
        assertEquals(target.code, record.versionCode)
        assertTrue(record.allowVisibleSnapshots && record.allowSameTitleRooms)
        // 三份证据哈希两两不同（复核记录校验器的防伪条件）。
        assertEquals(3, setOf(record.descriptorSha256, record.pageEvidenceSha256, record.roomReaderEvidenceSha256).size)
    }

    @Test
    fun unknownAssetNamesAreRefusedInsteadOfFallingBack() {
        try {
            source.loadAsset("message-text-original-profile.json.bak")
            fail("expected refusal")
        } catch (expected: IllegalStateException) {
            // 只认设备入口会问的两个文件名。
        }
    }

    @Test
    fun theStructureIsACalibratedOneBoundToTheScope() {
        val spec = ReviewedCaptureProfileProvider.roomReaderSpec
        assertNotEquals(RoomPageStructure.SYNTHETIC_UNCALIBRATED, spec)
        assertEquals(ReviewedCaptureProfileProvider.ROOM_TYPE, spec.roomType)
        assertEquals("com.tencent.wework", spec.expectedPackageName)
        assertTrue(OriginalApkTextTreeProfile.supportsList(spec.listClass))
        assertEquals(spec, source.bundle.origin.roomReaderSpec)
    }

    @Test
    fun aBundleWithoutItsOwnBytesFallsBackToTheUncalibratedAsset() {
        // 2026-11-27 真机抓到的缺口回归：只换档案包、字节仍从 APK 资产读 → 读到入包的未校准描述档 → 采集关闭。
        val orphan = BundledCaptureProfiles.CaptureMaterialSource(source.bundle) { name ->
            java.io.File("src/main/assets/$name").readBytes()
        }
        assertEquals(
            CaptureProfileAvailability.UNREVIEWED_DESCRIPTOR,
            BundledCaptureProfiles.loadWith(orphan, { target }, { _: String -> error("unused") }, inWindow).availability,
        )
    }
}
