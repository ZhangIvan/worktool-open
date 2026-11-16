/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 block 2a — 校准 profile 注册-审核-选择-撤销生命周期（隔离 JVM；全部合成材料，
 * 哈希来自合成字符串 SHA-256，绝不宣称真实校准可用）。
 */
class CaptureProfileRegistryTest {

    private fun sha256Hex(s: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private val descriptorHash = sha256Hex("synthetic-registry-descriptor")
    private val pageHash = sha256Hex("synthetic-registry-page")
    private val roomReaderHash = sha256Hex("synthetic-registry-room-reader")

    /** A structurally NON-synthetic room-reader spec (differs from SYNTHETIC_UNCALIBRATED). */
    private val calibratedLikeSpec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(titleDepth = 3)

    private fun reviewJson(
        profileId: String = "registry-p1",
        descriptor: String = descriptorHash,
        validFrom: Long = 0,
        expiresAt: Long = Long.MAX_VALUE,
        title: String = "synthetic-room",
        roomType: Long = 1,
    ): ByteArray = """
        {"version":1,"profileId":"$profileId","descriptorSha256":"$descriptor",
        "pageEvidenceSha256":"$pageHash","roomReaderEvidenceSha256":"$roomReaderHash",
        "installedVersion":{"versionName":"5.0.13","versionCode":84802},
        "validity":{"validFrom":$validFrom,"expiresAt":$expiresAt},
        "scope":{"scopeKind":"display_title_class","title":"$title","roomType":$roomType,
        "allowVisibleSnapshots":true,"allowSameTitleRooms":true}}
    """.trim().toByteArray(Charsets.UTF_8)

    private fun material(
        provenance: CaptureProfileRegistry.Provenance = CaptureProfileRegistry.Provenance.DEVICE_CALIBRATED,
        spec: RoomPageStructure = calibratedLikeSpec,
        profileId: String = "registry-p1",
        descriptorBytes: ByteArray = "synthetic-registry-descriptor".toByteArray(),
        reviewBytes: ByteArray = reviewJson(profileId),
    ): CaptureProfileRegistry.InstallMaterial {
        // W4-L3 sealed origin：实机出身必须携带绑定本材料的合成签署（signed-by/at/version）。
        val origin = when (provenance) {
            CaptureProfileRegistry.Provenance.SYNTHETIC_TEST -> CaptureInstallOrigin.SyntheticTest(spec)
            CaptureProfileRegistry.Provenance.DEVICE_CALIBRATED -> CaptureInstallOrigin.DeviceCalibrated(
                spec,
                CalibrationProvenanceSignOff.of(
                    profileId,
                    sha256Hex(String(descriptorBytes, Charsets.UTF_8)),
                    "synthetic-signer",
                    /* signedAtMillis = */ 1L,
                    /* version = */ 1,
                    MessageCollectionProfiles.sha256(reviewBytes),
                    spec,
                )!!,
            )
        }
        return CaptureProfileRegistry.InstallMaterial(profileId, descriptorBytes, reviewBytes, origin)
    }

    @Test
    fun `lifecycle install review select active revoke with single active slot`() {
        val now = System.currentTimeMillis()
        val registry = CaptureProfileRegistry { now }
        assertEquals(CaptureProfileRegistry.InstallResult.Accepted("registry-p1"), registry.install(material()))
        assertNull(registry.activeProfile()) // INSTALLED is not production-usable
        assertTrue(registry.review("registry-p1", "synthetic-reviewer"))
        assertNull(registry.activeProfile()) // REVIEWED still not active
        assertTrue(registry.select("registry-p1"))
        val active = registry.activeProfile()
        assertNotNull(active)
        assertEquals("registry-p1", active!!.profile.approval.profileId)
        assertEquals("synthetic-room", active.profile.approval.title)
        assertEquals(descriptorHash, active.profile.identity.assetSha256)
        assertTrue(MessageCollectionProfiles.sha256(active.reviewRecordBytes).let { it == active.profile.approval.reviewRecordSha256 })
        // audit log is metadata-only (profileId/event/time; no titles, no bodies)
        val events = registry.auditLog()
        assertTrue(events.any { it.profileId == "registry-p1" && it.event == "install:DEVICE_CALIBRATED" })
        assertTrue(events.any { it.event == "review" })
        assertTrue(events.any { it.event == "select" })
        assertTrue(events.none { it.toString().contains("synthetic-room") })
        // revoke is terminal; active resolves nothing afterwards
        assertTrue(registry.revoke("registry-p1"))
        assertNull(registry.activeProfile())
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(CaptureProfileRegistry.Rejection.ALREADY_REVOKED),
            registry.install(material()))
        assertTrue(!registry.revoke("registry-p1"))
    }

    @Test
    fun `second selection deactivates the previous profile and revoke clears the slot`() {
        val now = System.currentTimeMillis()
        val registry = CaptureProfileRegistry { now }
        registry.install(material())
        registry.review("registry-p1", "reviewer")
        registry.select("registry-p1")
        registry.install(material(profileId = "registry-p2"))
        registry.review("registry-p2", "reviewer")
        assertTrue(registry.select("registry-p2"))
        assertEquals(listOf("registry-p1" to CaptureProfileRegistry.State.REVIEWED,
            "registry-p2" to CaptureProfileRegistry.State.ACTIVE),
            registry.snapshotStates().map { it.first to it.second })
        assertTrue(registry.revoke("registry-p2"))
        assertNull(registry.activeProfile())
    }

    @Test
    fun `synthetic provenance installs but can never be selected or resolved`() {
        val now = System.currentTimeMillis()
        val registry = CaptureProfileRegistry { now }
        assertEquals(CaptureProfileRegistry.InstallResult.Accepted("registry-p1"),
            registry.install(material(provenance = CaptureProfileRegistry.Provenance.SYNTHETIC_TEST)))
        assertTrue(registry.review("registry-p1", "reviewer"))
        assertTrue(!registry.select("registry-p1")) // synthetic provenance refused at selection
        assertNull(registry.activeProfile())
        assertTrue(registry.auditLog().any { it.event == "select-refused:synthetic-provenance" })
    }

    @Test
    fun `synthetic room-reader spec cannot be installed as device-calibrated`() {
        val registry = CaptureProfileRegistry()
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(
            CaptureProfileRegistry.Rejection.SYNTHETIC_SPEC_FOR_REAL_PROVENANCE),
            registry.install(material(spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED)))
        // the same material with honest synthetic provenance installs (test lane only)
        assertEquals(CaptureProfileRegistry.InstallResult.Accepted("registry-p1"),
            registry.install(material(spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED,
                provenance = CaptureProfileRegistry.Provenance.SYNTHETIC_TEST)))
    }

    @Test
    fun `material integrity gates hash mismatch malformed record identity mismatch and re-install`() {
        val registry = CaptureProfileRegistry()
        // descriptor bytes do not match the record's declared hash
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(CaptureProfileRegistry.Rejection.HASH_MISMATCH),
            registry.install(material(descriptorBytes = "different-bytes".toByteArray())))
        // malformed review record
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(CaptureProfileRegistry.Rejection.MALFORMED_MATERIAL),
            registry.install(material(reviewBytes = "{ not json".toByteArray())))
        // record names a different profileId than the install
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(CaptureProfileRegistry.Rejection.IDENTITY_MISMATCH),
            registry.install(material(reviewBytes = reviewJson(profileId = "other-id"))))
        // idempotent identical re-install; different material for the same id refused
        assertEquals(CaptureProfileRegistry.InstallResult.Accepted("registry-p1"), registry.install(material()))
        assertEquals(CaptureProfileRegistry.InstallResult.Accepted("registry-p1"), registry.install(material()))
        assertEquals(CaptureProfileRegistry.InstallResult.Rejected(CaptureProfileRegistry.Rejection.IDENTITY_MISMATCH),
            registry.install(material(reviewBytes = reviewJson(title = "another-room"))))
    }

    @Test
    fun `expired approval cannot be selected and an expired active resolves nothing`() {
        val now = System.currentTimeMillis()
        val registry = CaptureProfileRegistry { now }
        // validity window already in the past at selection time
        registry.install(material(reviewBytes = reviewJson(validFrom = 0, expiresAt = 10)))
        registry.review("registry-p1", "reviewer")
        assertTrue(!registry.select("registry-p1"))
        assertNull(registry.activeProfile())
        assertTrue(registry.auditLog().any { it.event == "select-refused:expired" })
        // active profile expiring between selection and read resolves nothing
        var t = now
        val expiring = CaptureProfileRegistry { t }
        expiring.install(material(reviewBytes = reviewJson(validFrom = 0, expiresAt = now + 1000)))
        expiring.review("registry-p1", "reviewer")
        assertTrue(expiring.select("registry-p1"))
        assertNotNull(expiring.activeProfile())
        t = now + 60_000 // clock moves past expiry: read refuses
        assertNull(expiring.activeProfile())
    }

    @Test
    fun noReviewedBundleDoesNotInspectInstalledAppOrAssets() {
        val loaded = BundledCaptureProfiles.load(
            null, { error("no package read") }, { error("no asset read") }, System::currentTimeMillis,
        )
        assertEquals(CaptureProfileAvailability.MISSING, loaded.availability)
        assertNull(loaded.profile)
    }

    @Test fun bundleLoadDistinguishesInstalledVersionAndAssetFailure() {
        val source = material()
        val version = TargetAppVersion("5.0.13", 84802)
        val bundle = BundledCaptureProfile(version, source.origin as CaptureInstallOrigin.DeviceCalibrated)
        val wrong = BundledCaptureProfiles.load(bundle, { version.copy(code = 99999) },
            { error("must not read assets for a different version") }, System::currentTimeMillis)
        assertEquals(CaptureProfileAvailability.VERSION_MISMATCH, wrong.availability)
        val unavailable = BundledCaptureProfiles.load(bundle, { version },
            { error("synthetic asset read failure") }, System::currentTimeMillis)
        assertEquals(CaptureProfileAvailability.INVALID, unavailable.availability)
        assertNull(unavailable.profile)
    }

    private fun scopeJson(
        profileId: String = "registry-p1",
        profileHash: String = descriptorHash,
        title: String = "synthetic-room",
        roomType: Int = 1,
    ): kotlinx.serialization.json.JsonObject {
        val now = 1_793_664_000_000L
        return kotlinx.serialization.json.buildJsonObject {
            put("grantId", "b".repeat(32)); put("profileId", profileId)
            put("profileHash", profileHash); put("appVersion", "5.0.13(84802)")
            put("title", title); put("roomType", roomType)
            put("scopeKind", "display_title_class")
            put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
            put("approvedAt", now - 1_000); put("expiresAt", now + 9_000)
        }
    }

    private fun scopeOf(element: kotlinx.serialization.json.JsonObject): CaptureScope =
        CaptureScope.parse(element, 1_793_664_000_000L)

    @Test
    fun resolverTracksOnlyItsLiveMatchingActivation() {
        var now = System.currentTimeMillis()
        val registry = CaptureProfileRegistry { now }
        registry.install(material(reviewBytes = reviewJson(expiresAt = now + 1000)))
        registry.review("registry-p1", "reviewer")
        assertTrue(registry.select("registry-p1"))
        val active = registry.activeProfile()!!
        val matching = scopeOf(scopeJson())
        assertEquals(active.profile.approval.reviewRecordSha256, active.reviewFor(matching))
        for (mismatch in listOf(
            scopeJson(profileId = "other-profile"),
            scopeJson(profileHash = "ab".repeat(32)),
            scopeJson(title = "another-room"),
            scopeJson(roomType = 2),
        )) assertNull(active.reviewFor(scopeOf(mismatch)))

        var reads = 0
        val extractor = active.extractorWithTestRoots({ now }, { TargetAppVersion("5.0.13", 84802) }, { _, _ -> true }) {
            reads++
            null
        }!!
        val event = cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot(
            2048, "com.tencent.wework", "MessageListActivity", emptyList(), now, 7,
        )
        now += 1001
        assertNull(active.reviewFor(matching))
        assertTrue(extractor.extract(event).isEmpty())
        now -= 1001 // Retired activation cannot resume after a clock correction or reselection.
        assertTrue(registry.select("registry-p1"))
        assertNull(active.reviewFor(matching))
        assertTrue(extractor.extract(event).isEmpty())
        assertEquals(0, reads)

        val selected = registry.activeProfile()!!
        assertTrue(registry.revoke("registry-p1"))
        assertNull(selected.reviewFor(matching))
        assertNull(registry.activeProfile())
    }

    @Test
    fun mutableReviewBytesCannotChangeInstalledAuthority() {
        val review = reviewJson()
        val registry = CaptureProfileRegistry()
        registry.install(material(reviewBytes = review))
        review.fill(0)
        assertTrue(registry.review("registry-p1", "reviewer"))
        assertTrue(registry.select("registry-p1"))
        val active = registry.activeProfile()!!
        assertEquals(active.profile.approval.reviewRecordSha256, MessageCollectionProfiles.sha256(active.reviewRecordBytes))
        active.reviewRecordBytes.fill(0)
        val next = registry.activeProfile()!!
        assertEquals(next.profile.approval.reviewRecordSha256, MessageCollectionProfiles.sha256(next.reviewRecordBytes))
    }

}
