/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * D1=③（所有者 2026-12-03）：203 屏幕证据发送的装配口径——默认关（阻断语义不变），开=装配默认规则与超时。
 * SessionRuntime 只经 [screenEvidenceSendConfigurationFor] 取配置；AppSettings 的键默认值在 AppSettings.kt
 * （K_SCREEN_EVIDENCE_SEND 缺省 false）。
 */
class ScreenEvidenceSendWiringTest {

    @Test
    fun `默认不装配 203 屏幕证据发送`() {
        assertNull(screenEvidenceSendConfigurationFor(enabled = false))
    }

    @Test
    fun `开关开则装配默认规则与超时`() {
        val config = screenEvidenceSendConfigurationFor(enabled = true)
        assertNotNull(config)
        assertNotNull(config!!.rules)
        assertNotNull(config.timeouts)
    }
}
