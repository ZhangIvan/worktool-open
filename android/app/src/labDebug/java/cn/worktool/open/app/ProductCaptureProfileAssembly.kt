/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.content.Context

/**
 * 采集校准档案装配位——labDebug 形态：恒 null。
 *
 * lab 验收用 LabCaptureProfile（LabApp.onCreate 调 LabCaptureProfile.install）装自己的一次性验收档案；
 * 注入目录（-PworktoolCaptureProfile）永远不挂到 labDebug，避免双份。labDebug 也不运行 WorkToolApp
 * （清单叠加层指定 LabApp），本形态只是让 main 的 WorkToolApp 在 labDebug 下可编译，语义与未注入形态一致。
 */
internal object ProductCaptureProfileAssembly {
    const val injected: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun source(context: Context): BundledCaptureProfiles.CaptureMaterialSource? = null

    internal fun materialSource(): BundledCaptureProfiles.CaptureMaterialSource? = null
}
