/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MessageTypes.isKnown：上游还原段、v2 扩展控制段、设备配置扩展段的并集边界（2026-11-26 协议分支覆盖率补测）。 */
class MessageTypesTest {
    @Test fun everyDeclaredRangeIsKnownIncludingBothEnds() {
        for (t in listOf(11, 200, 234, 509)) assertTrue("$t", MessageTypes.isKnown(t))
        for (t in listOf(901, 902, 903, 904)) assertTrue("$t", MessageTypes.isKnown(t))
        assertTrue(MessageTypes.isKnown(601))
    }

    @Test fun gapsAndUndeclaredExtensionsAreUnknown() {
        for (t in listOf(-1, 0, 10, 510, 512, 600, 602, 900, 905, 1000)) assertFalse("$t", MessageTypes.isKnown(t))
    }
}
