/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * BundledCaptureProfiles.reviewedOverride 的生产默认（2026-11-27）：只有 lab 源集会设置它；
 * 产品变体里它恒为 null，装配走生产常量（当前为 null → 采集关闭）。
 */
class BundledCaptureProfilesOverrideTest {
    @Test
    fun productDefaultIsNoOverride() {
        assertNull(BundledCaptureProfiles.reviewedOverride)
        // 覆盖位清空即回到生产默认（lab 验收结束时的收尾动作）。
        BundledCaptureProfiles.reviewedOverride = null
        assertNull(BundledCaptureProfiles.reviewedOverride)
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
