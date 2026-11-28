/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context

/**
 * 采集校准档案装配位——**未注入形态**（src/captureProfileOff 目录，经 sourceSets 挂到 debug/release）。
 *
 * 同 FQN 共三种形态，任一变体只编译其中一种（做法沿 ReliablePlaneAssembly 先例：Kotlin/AGP 源集是叠加式的，
 * 同 FQN 双源集 = Redeclaration，所以以目录粒度做变体隔离，main 源集不含本类）：
 * - 本文件：未带 -PworktoolCaptureProfile 时挂到 debug/release —— 恒 null；
 * - 注入目录（gen-capture-profile.py 输出）：带属性时**替换本目录**挂到 debug/release —— 委托给生成的提供者；
 * - src/labDebug 同名文件：labDebug 恒 null（lab 用 LabCaptureProfile 自己的验收装配位）。
 * 未来新增 buildType 若既不挂本目录也不挂注入目录 = 编译期响亮失败（main 的 WorkToolApp 引用本类）。
 *
 * 编译期恒 null：不读资源、环境变量、系统属性或任何文件——运行期没有任何手段能凭空变出一份档案。
 */
internal object ProductCaptureProfileAssembly {
    /** 编译期常量：本包是否携带已评审档案（JVM 可测面；true 只可能来自注入目录的形态）。 */
    const val injected: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun source(context: Context): BundledCaptureProfiles.CaptureMaterialSource? = materialSource()

    /** 与 [source] 同一来源的无上下文形态（单测用；产品入口只走 [source]）。 */
    internal fun materialSource(): BundledCaptureProfiles.CaptureMaterialSource? = null
}
