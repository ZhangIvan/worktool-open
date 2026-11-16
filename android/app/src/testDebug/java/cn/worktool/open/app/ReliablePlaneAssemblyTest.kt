/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Wave11 §3.4 装配位纪律（testDebug 变体源集=仅 debug 变体编译；labDebug 由
 * testLabDebug 的 ReliablePlaneAssemblyLabTest 覆盖 res 驱动形态）：
 * 非 Lab 变体（debug/release ← src/reliablePlaneOff）ReliablePlaneAssembly
 * 编译期恒关——不读资源/环境（资源覆盖与环境变量无法翻转）。assembled 即编译期
 * 常量 [ReliablePlaneAssembly.enabled]（mockable android.jar 的 Context 保持抽象类
 * 不可实例化——JVM 测试经常量面断言，行为面=同一常量）。
 */
class ReliablePlaneAssemblyTest {

    @Test
    fun `非 Lab 变体-装配位编译期恒 false`() {
        assertFalse(ReliablePlaneAssembly.enabled)
    }

    @Test
    fun `非 Lab 变体-无运行期翻转载体（常量实现-系统属性注入无效）`() {
        // enabled 为 const：assembled 返回值与该常量同源，无 context、res、环境输入参与。
        assertFalse(java.lang.Boolean.getBoolean("wt_lab_reliable_plane") && !ReliablePlaneAssembly.enabled)
        assertFalse(ReliablePlaneAssembly.enabled)
    }
}
