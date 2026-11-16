/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W4-L3 — CALIB provenance 定向测试（W6 W1 审计 INFO-1 升级；全合成材料，
 * 哈希来自合成字符串 SHA-256，绝不宣称真实校准可用）。
 *
 * 三组：
 * 1. 未签署拒绝——签署面标记类型缺省/伪造/错绑一律不可进入实机出身材料；
 * 2. 签署过 ACTIVE——绑定正确的人工签署走完整生命周期到 ACTIVE，签署面可审计；
 * 3. 运行时守卫不回退——W1 三层运行时守卫（install 结构门 / select 出身门 /
 *    F-6 未校准 require）语义逐一重钉。
 */
class CaptureProvenanceSignOffTest {

    private fun sha256Hex(s: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private val descriptorHash = sha256Hex("synthetic-provenance-descriptor")
    private val otherDescriptorHash = sha256Hex("synthetic-provenance-other-descriptor")
    private val pageHash = sha256Hex("synthetic-provenance-page")
    private val roomReaderHash = sha256Hex("synthetic-provenance-room-reader")

    /** A structurally NON-synthetic room-reader spec (differs from SYNTHETIC_UNCALIBRATED). */
    private val calibratedLikeSpec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(titleDepth = 3)

    private fun reviewJson(
        profileId: String = "provenance-p1",
        descriptor: String = descriptorHash,
    ): ByteArray = """
        {"version":1,"profileId":"$profileId","descriptorSha256":"$descriptor",
        "pageEvidenceSha256":"$pageHash","roomReaderEvidenceSha256":"$roomReaderHash",
        "installedVersion":{"versionName":"5.0.13","versionCode":84802},
        "validity":{"validFrom":0,"expiresAt":${Long.MAX_VALUE}},
        "scope":{"scopeKind":"display_title_class","title":"synthetic-room","roomType":1,
        "allowVisibleSnapshots":true,"allowSameTitleRooms":true}}
    """.trim().toByteArray(Charsets.UTF_8)

    private fun signOff(
        profileId: String = "provenance-p1",
        descriptor: String = descriptorHash,
        signedBy: String = "synthetic-signer",
        signedAtMillis: Long = 1L,
        version: Int = 1,
        reviewHash: String = MessageCollectionProfiles.sha256(reviewJson(profileId, descriptor)),
        reader: RoomPageStructure = calibratedLikeSpec,
    ): CalibrationProvenanceSignOff? =
        CalibrationProvenanceSignOff.of(profileId, descriptor, signedBy, signedAtMillis, version, reviewHash, reader)

    private fun material(
        origin: CaptureInstallOrigin = CaptureInstallOrigin.DeviceCalibrated(
            calibratedLikeSpec, signOff()!!),
        profileId: String = "provenance-p1",
        descriptorBytes: ByteArray = "synthetic-provenance-descriptor".toByteArray(),
        reviewBytes: ByteArray = reviewJson(profileId),
    ) = CaptureProfileRegistry.InstallMaterial(profileId, descriptorBytes, reviewBytes, origin)

    // ---- 组 1：未签署拒绝 -------------------------------------------------------

    @Test
    fun `sign-off factory refuses structurally invalid human signature markers`() {
        // 对照组先行：结构完整的人工签署标记可以铸造（后续断言因此非恒真）。
        val valid = signOff()
        assertNotNull(valid)
        // 签署人：空白 / 超预算（>128 UTF-8 字节）不可铸造。
        assertNull(signOff(signedBy = ""))
        assertNull(signOff(signedBy = " "))
        assertNull(signOff(signedBy = "签".repeat(43))) // 129 UTF-8 bytes
        // 签署 schema 版本：非正数不可铸造。
        assertNull(signOff(version = 0))
        assertNull(signOff(version = -1))
        // 签署时刻：非正数不可铸造（未定义的挂钟零点）。
        assertNull(signOff(signedAtMillis = 0))
        assertNull(signOff(signedAtMillis = -1))
        // 绑定面：空白 profileId / 非 64 位小写十六进制 descriptorSha256 不可铸造。
        assertNull(signOff(profileId = ""))
        assertNull(signOff(descriptor = "not-hex"))
        assertNull(signOff(descriptor = "ab".repeat(31))) // 62 hex chars
        assertNull(signOff(descriptor = otherDescriptorHash.uppercase()))
        assertNull(signOff(reviewHash = "no-review"))
    }

    @Test
    fun `device-calibrated origin has no sign-off-less construction surface`() {
        // 编译期强化的形状钉死（W6 INFO-1）：实机出身类型的每个构造器都必须携带
        // CalibrationProvenanceSignOff 参数——不存在无签署的构造面；签署标记类型
        // 自身只能经校验工厂铸造（声明构造器全部私有），且实机出身类型不是 data
        // class（无 copy() 逃逸）。合成出身保持 data class（诚实车道，允许复制）。
        val calibratedCtorHasSignOff = CaptureInstallOrigin.DeviceCalibrated::class.java
            .constructors.all { ctor ->
                ctor.parameterTypes.contains(CalibrationProvenanceSignOff::class.java)
            }
        assertTrue(calibratedCtorHasSignOff)
        // 签署标记类型不存在非合成的公开构造器（反射面仅剩编译器生成的
        // DefaultConstructorMarker synthetic 桥）——源码级构造口唯一 = 私有主构造器
        // + Companion.of 校验工厂。进程内 setAccessible 反射逃逸属 JVM 固有面，
        // 由 install/select 的绑定复验兜底（与 W1 前同界，不在此扩大主张）。
        assertTrue(
            CalibrationProvenanceSignOff::class.java.constructors.all { it.isSynthetic },
        )
        assertFalse(
            CaptureInstallOrigin.DeviceCalibrated::class.java.methods.any { it.name == "copy" },
        )
        assertTrue(
            CaptureInstallOrigin.SyntheticTest::class.java.methods.any { it.name == "copy" },
        )
    }

    @Test
    fun `install rejects a sign-off that is not bound to this material`() {
        val registry = CaptureProfileRegistry()
        // 签署面存在但绑定了别的 profileId —— 对本材料而言即未签署。
        assertEquals(
            CaptureProfileRegistry.InstallResult.Rejected(
                CaptureProfileRegistry.Rejection.SIGNOFF_NOT_BOUND_TO_MATERIAL),
            registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
                calibratedLikeSpec, signOff(profileId = "other-profile")!!))),
        )
        // 签署面存在但绑定了别的 descriptor 哈希（换材料重用签署）。
        assertEquals(
            CaptureProfileRegistry.InstallResult.Rejected(
                CaptureProfileRegistry.Rejection.SIGNOFF_NOT_BOUND_TO_MATERIAL),
            registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
                calibratedLikeSpec, signOff(descriptor = otherDescriptorHash)!!))),
        )
        val changedReview = reviewJson().toString(Charsets.UTF_8)
            .replace("synthetic-room", "different-room").toByteArray()
        val expected = CaptureProfileRegistry.InstallResult.Rejected(
            CaptureProfileRegistry.Rejection.SIGNOFF_NOT_BOUND_TO_MATERIAL,
        )
        assertEquals(expected, registry.install(material(reviewBytes = changedReview)))
        assertEquals(expected, registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
            calibratedLikeSpec.copy(maxRows = 99), signOff()!!,
        ))))
        // 对照：正确绑定的签署安装被接受（拒绝断言非恒真）。
        assertEquals(
            CaptureProfileRegistry.InstallResult.Accepted("provenance-p1"),
            registry.install(material()),
        )
    }

    // ---- 组 2：签署过 ACTIVE ----------------------------------------------------

    @Test
    fun `properly signed material walks the full lifecycle to ACTIVE with an auditable sign-off`() {
        val signedAt = 1_793_664_000_000L
        val registry = CaptureProfileRegistry { signedAt + 1000 }
        assertEquals(
            CaptureProfileRegistry.InstallResult.Accepted("provenance-p1"),
            registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
                calibratedLikeSpec, signOff(signedAtMillis = signedAt)!!))),
        )
        assertTrue(registry.review("provenance-p1", "synthetic-reviewer"))
        assertTrue(registry.select("provenance-p1"))
        val active = registry.activeProfile()
        assertNotNull(active)
        // 签署面（signed-by/at/version + 材料绑定）随 ACTIVE profile 可审计。
        val signOff = active!!.signOff
        assertNotNull(signOff)
        assertEquals("synthetic-signer", signOff!!.signedBy)
        assertEquals(signedAt, signOff.signedAtMillis)
        assertEquals(1, signOff.version)
        assertEquals("provenance-p1", signOff.profileId)
        assertEquals(descriptorHash, signOff.descriptorSha256)
        // ACTIVE 材料身份与审批来自安装材料（签署面不改变身份/审批内容）。
        assertEquals(descriptorHash, active.profile.identity.assetSha256)
        assertEquals("provenance-p1", active.profile.approval.profileId)
        assertEquals("synthetic-room", active.profile.approval.title)
    }

    // ---- 组 3：运行时守卫不回退 --------------------------------------------------

    @Test
    fun `synthetic provenance still installs but can never be selected`() {
        val registry = CaptureProfileRegistry()
        assertEquals(
            CaptureProfileRegistry.InstallResult.Accepted("provenance-p1"),
            registry.install(material(origin = CaptureInstallOrigin.SyntheticTest(calibratedLikeSpec))),
        )
        assertTrue(registry.review("provenance-p1", "reviewer"))
        assertTrue(!registry.select("provenance-p1"))
        assertNull(registry.activeProfile())
        assertTrue(registry.auditLog().any { it.event == "select-refused:synthetic-provenance" })
    }

    @Test
    fun `exact synthetic room-reader structure is still refused for a calibrated origin`() {
        val registry = CaptureProfileRegistry()
        // 即使携带正确绑定的人工签署，SYNTHETIC_UNCALIBRATED 精确值仍装不进实机出身
        // （W1 install 结构门，语义不回退）。
        assertEquals(
            CaptureProfileRegistry.InstallResult.Rejected(
                CaptureProfileRegistry.Rejection.SYNTHETIC_SPEC_FOR_REAL_PROVENANCE),
            registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
                RoomPageStructure.SYNTHETIC_UNCALIBRATED, signOff()!!))),
        )
    }

    @Test
    fun `F-6 uncalibrated require still guards the approved read adapter`() {
        // W1 第三层兜底：未校准合成常量在生产 readRoom 适配口显式抛错（不静默使用）。
        val error = runCatching {
            MessageRoomReader.asApprovedReadRoom(RoomPageStructure.SYNTHETIC_UNCALIBRATED)
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `future-dated sign-off cannot mint ACTIVE until the clock passes the signing time`() {
        var now = 1_793_664_000_000L
        val registry = CaptureProfileRegistry { now }
        registry.install(material(origin = CaptureInstallOrigin.DeviceCalibrated(
            calibratedLikeSpec, signOff(signedAtMillis = now + 1000)!!)))
        registry.review("provenance-p1", "reviewer")
        // 签署时刻在未来（相对 registry 时钟）：不能铸 ACTIVE。
        assertTrue(!registry.select("provenance-p1"))
        assertNull(registry.activeProfile())
        assertTrue(registry.auditLog().any { it.event == "select-refused:signoff-future" })
        // 时钟越过签署时刻后同一 REVIEWED 条目可被选择（拒绝非终态）。
        now += 2000
        assertTrue(registry.select("provenance-p1"))
        assertNotNull(registry.activeProfile())
    }
}
