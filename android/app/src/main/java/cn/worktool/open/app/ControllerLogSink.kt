/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.exec.ControllerLogDisabledException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 303 controllerLog **唯一装配源**（R12 修复,docs/delivery/R12-303-101002-ANALYSIS.md）：
 * 产品主回路（SessionRuntime）与 lab 配对回路（LabPairingActivity）共用同一工厂,
 * 消灭「主回路已装配、lab 回路 null」的装配分叉——303→101002 的根因。
 *
 * 语义（与执行面 RobotControllerTestExecutor.echoStep 对齐）：
 * - `logEnabled()` 为 false → 抛 [ControllerLogDisabledException] → 回执
 *   101020（LOCAL_LOG_CHANNEL_DISABLED,可操作:开启设备日志开关）；
 * - 落盘失败（存储不可用）→ 原样上抛 IOException 族 → 回执 STEP_ERROR；
 * - 接收器未装配（registry 构造未传 controllerLog）→ 101002（缺陷语义,
 *   修复后仅测试装配可达）。
 */
object ControllerLogSink {

    fun of(logEnabled: () -> Boolean, logsDir: File, clock: () -> Long): (String) -> Unit = { line ->
        if (!logEnabled()) throw ControllerLogDisabledException()
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(clock()))
        LogStoreWriter.appendLineChecked(logsDir, clock, "[$stamp] $line")
    }
}
