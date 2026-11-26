/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ConnectionProbe.parse 的地址解析分支（2026-11-26 协议分支覆盖率补测；纯解析，不触网）。 */
class ConnectionProbeParseBranchTest {
    private val probe = ConnectionProbe()

    @Test
    fun httpsDefaultsTo443AndIsTls() {
        val p = probe.parse("https://example.com/api/v2/device-sessions/x?y=1#z")!!
        assertEquals("https", p.scheme); assertEquals("example.com", p.host); assertEquals(443, p.port); assertTrue(p.tls)
    }

    @Test
    fun malformedAuthoritiesAreRejected() {
        for (bad in listOf(
            "wss://[::1",              // IPv6 字面量缺右括号
            "wss://host:70000",        // 端口越界
            "wss://host:abc",          // 端口非数字
            "wss://",                  // authority 为空
            "wss://:8463",             // 主机为空
            "example.com",             // 无 scheme
            "ftp://host",              // scheme 不在白名单
            "://host",                 // 空 scheme
            "wss://host:0",
        )) assertNull(bad, probe.parse(bad))
    }

    @Test
    fun ipv6LiteralKeepsBracketsAndHonoursPort() {
        val p = probe.parse("wss://[::1]:8463/x")!!
        assertEquals("[::1]", p.host); assertEquals(8463, p.port); assertTrue(p.tls)
        assertEquals(443, probe.parse("wss://[2001:db8::1]")!!.port)
    }

    @Test
    fun plainWsDefaultsTo80() {
        val p = probe.parse("ws://10.0.0.5")!!
        assertEquals(80, p.port); assertFalse(p.tls)
    }
}
