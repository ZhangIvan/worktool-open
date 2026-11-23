/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.feature.executor.exec.ControllerLogDisabledException
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * R12：ControllerLogSink 唯一装配源的 JVM 直测——开关关=抛
 * [ControllerLogDisabledException]（执行面 101020）；开关开=真实落盘。
 */
class ControllerLogSinkTest {

    @Test fun switchOffThrowsTypedAndSwitchOnWrites() {
        val dir = Files.createTempDirectory("clsink").toFile()
        var enabled = false
        val sink = ControllerLogSink.of({ enabled }, dir, { 1_795_400_000_000L })
        try {
            sink("controller-test type=303")
            throw AssertionError("开关关闭必须抛 ControllerLogDisabledException")
        } catch (_: ControllerLogDisabledException) {
            // 预期:可操作语义,非存储故障
        }
        assertTrue("关闭态不得落盘", dir.listFiles().isNullOrEmpty())
        enabled = true
        sink("controller-test type=303 echoBytes=4")
        val f = LogStoreWriter.fileFor(dir, java.util.Date(1_795_400_000_000L))
        assertTrue("开启态必须落盘当日日志", f.isFile)
        assertTrue(f.readText().contains("controller-test type=303 echoBytes=4"))
    }
}
