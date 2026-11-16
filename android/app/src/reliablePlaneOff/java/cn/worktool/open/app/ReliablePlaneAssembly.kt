/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

/**
 * 可靠面装配位（Wave11 RELIABLE-PLANE-DESIGN §3.2/§3.4）——非 Lab 变体形态
 * （src/reliablePlaneOff 目录，经 sourceSets 挂载到 debug/release；labDebug 变体
 * 由 src/labDebug 同名文件替换为 res 驱动形态——Kotlin/AGP 源集为叠加式，同 FQN
 * 双源集=Redeclaration，故以目录粒度做变体隔离，main 源集不含本类）。
 *
 * 编译期恒关：本实现不读任何资源/环境变量——资源覆盖、运行期配置、环境注入均无法翻转。
 * 装配位仅是 Lab 使能标记，不含任何身份字段（realm/incarnation 由协商配对断言唯一供给）。
 */
internal object ReliablePlaneAssembly {
    /** 编译期常量（JVM 可测面；非 Lab 无翻转手段——res/环境变量均不进入本对象）。 */
    internal const val enabled: Boolean = false

    fun assembled(context: android.content.Context): Boolean = enabled
}
