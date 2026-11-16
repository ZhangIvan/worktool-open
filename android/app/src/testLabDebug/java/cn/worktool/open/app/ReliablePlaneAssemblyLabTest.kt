/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave11 V8 labDebug 装配面（app 模块内可见部分）：
 * - labDebug 变体的 ReliablePlaneAssembly 为 res 驱动形态（enabled 空白=off）；
 * - 句柄生命周期（journal 往返/close 幂等/重开历史保留）在 core:protocol-android
 *   的 ControlledReliablePlaneTest（internal 构造跨模块不可见——本源集只测变体逻辑，
 *   实际接线点如实登记于交付报告）。
 * res 读取面（context.getString）为 Android 运行时行为，JVM 单测不覆盖（同仓口径）。
 */
class ReliablePlaneAssemblyLabTest {

    @Test
    fun `labDebug 变体-装配位由 generated res flag 决定-空白恒关`() {
        assertTrue("非空=on（-PworktoolLabReliablePlane=1 形态）", ReliablePlaneAssembly.enabled("1"))
        assertFalse("默认空串=off", ReliablePlaneAssembly.enabled(""))
        assertFalse("空白=off", ReliablePlaneAssembly.enabled("   "))
    }

    @Test
    fun `labDebug 变体-装配位不含身份字段（编译面-仅布尔）`() {
        // 装配位仅是使能标记：返回布尔、无 realm/incarnation 载体（DEC-11.3 钉扎否决）。
        val results = listOf("1", "", "on").map { ReliablePlaneAssembly.enabled(it) }
        assertTrue(results[0])
        assertFalse(results[1])
    }
}
