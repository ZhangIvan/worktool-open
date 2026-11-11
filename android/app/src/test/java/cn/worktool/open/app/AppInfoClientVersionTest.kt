package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** P0-B 热修回归：hello clientVersion 1~32 字符边界收敛（服务端 4400 冻结规则）。 */
class AppInfoClientVersionTest {
    @Test fun longVersionNameTruncatedTo32() {
        // 候选 2f1d3939 实测形态：0.1.0-lab- + 40 位 hash = 49 字符
        val raw = "0.1.0-lab-2f1d39392ccd71b834b3a616fd49fddb3fbcb1bc"
        assertEquals(32, AppInfo.sanitizeClientVersion(raw).length)
        assertEquals(raw.take(32), AppInfo.sanitizeClientVersion(raw))
    }
    @Test fun blankFallsBackToMilestoneVersion() {
        assertEquals("0.1.0", AppInfo.sanitizeClientVersion("   "))
        assertEquals("0.1.0", AppInfo.sanitizeClientVersion(""))
    }
    @Test fun normalVersionPassesThrough() {
        assertEquals("0.1.0-lab-wm6", AppInfo.sanitizeClientVersion("0.1.0-lab-wm6"))
        assertEquals("a".repeat(32), AppInfo.sanitizeClientVersion("a".repeat(32)))
    }
    @Test fun exactly33Truncates() {
        assertEquals(32, AppInfo.sanitizeClientVersion("b".repeat(33)).length)
    }
}
