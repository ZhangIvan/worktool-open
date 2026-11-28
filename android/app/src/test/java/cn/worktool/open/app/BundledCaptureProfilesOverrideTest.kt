/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * BundledCaptureProfiles.materialSource 的生产默认与成对语义（2026-11-27）：默认产品构建里它恒为 null
 *（装配位恒 null，见 ProductCaptureProfileDefaultTest），装配走生产常量 + APK 资产（当前为空/未校准 → 采集关闭）；
 * 非空只可能来自构建期显式携带的材料（lab 验收装配，或 -PworktoolCaptureProfile 注入的已评审档案）。
 */
class BundledCaptureProfilesOverrideTest {
    @Test
    fun productDefaultIsNoMaterialSource() {
        assertNull(BundledCaptureProfiles.materialSource)
        // 来源清空即回到生产默认（lab 验收结束时的收尾动作）。
        BundledCaptureProfiles.materialSource = null
        assertNull(BundledCaptureProfiles.materialSource)
    }

    @Test
    fun materialSourcePairsTheBundleWithItsBytes() {
        val installed = { TargetAppVersion("5.0.13", 84802L) }
        val now = { 1_795_000_000_000L }
        // 无来源：不读任何资产 → MISSING（生产默认）。
        val missing = BundledCaptureProfiles.loadWith(null, installed, { _: String -> error("no source → no asset read") }, now)
        assertSame(CaptureProfileAvailability.MISSING, missing.availability)
        // 有来源：字节来自来源自带的加载器，而不是默认（APK 资产）加载器——二者必须成对。
        var asked: String? = null
        val spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(roomType = 3)
        val signOff = CalibrationProvenanceSignOff.of("synthetic-source-test", "a".repeat(64), "test", 1L, 1, "b".repeat(64), spec)!!
        val source = BundledCaptureProfiles.CaptureMaterialSource(
            BundledCaptureProfile(installed(), CaptureInstallOrigin.DeviceCalibrated(spec, signOff)),
        ) { name ->
            asked = name
            "{}".toByteArray()
        }
        val load = BundledCaptureProfiles.loadWith(source, installed, { _: String -> error("default loader must not be used") }, now)
        assertEquals("message-text-original-profile.json", asked)
        assertEquals(CaptureProfileAvailability.INVALID, load.availability)
    }

    @Test
    fun internalAssemblerIgnoresAnAbsentBundle() {
        val load = BundledCaptureProfiles.load(
            bundle = null,
            installed = { TargetAppVersion("5.0.13", 84802L) },
            loadAsset = { _: String -> error("no bundle → no asset read") },
            clock = { 1_795_000_000_000L },
        )
        assertSame(CaptureProfileAvailability.MISSING, load.availability)
        assertNull(load.profile)
    }
}
