/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 产品采集校准档案注入口的**默认形态**（2026-11-28；仅未带 -PworktoolCaptureProfile 的构建编译本文件，
 * 带档案构建由 src/testCaptureProfile 的注入测试替换）：装配位是恒 null 形态、materialSource 恒为 null、
 * 设备入口走生产默认 MISSING——注入口没有引入任何「无条件启用」路径。
 */
class ProductCaptureProfileDefaultTest {

    @Test
    fun defaultBuildCompilesTheUninjectedAssembly() {
        assertFalse(ProductCaptureProfileAssembly.injected)
        assertNull(ProductCaptureProfileAssembly.materialSource())
        // JVM 单测里没有 Application 实例，下面这条单独看是恒成立的；它与前两条一起表达的是「默认构建里
        // 装配位给的是 null，所以 WorkToolApp.onCreate 写入的也只能是 null」。
        assertNull(BundledCaptureProfiles.materialSource)
    }

    @Test
    fun withoutInjectionTheDeviceEntryStaysOnTheProductionDefault() {
        val installed = { TargetAppVersion("5.0.13", 84802L) }
        val now = { 1_795_000_000_000L }
        // 装配位给的是 null → loadWith 不读任何字节来源 → MISSING（生产常量 reviewed 仍为 null）。
        val viaAssembly = BundledCaptureProfiles.loadWith(
            ProductCaptureProfileAssembly.materialSource(), installed,
            { _: String -> error("no source → no asset read") }, now,
        )
        assertSame(CaptureProfileAvailability.MISSING, viaAssembly.availability)
        assertNull(viaAssembly.profile)
        // 即便设备装着目标版本，生产默认也仍是 MISSING。
        assertSame(
            CaptureProfileAvailability.MISSING,
            BundledCaptureProfiles.load(null, installed, { _: String -> error("unused") }, now).availability,
        )
    }
}
