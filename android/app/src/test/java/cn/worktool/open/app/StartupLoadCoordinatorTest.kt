/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1 主线程 Keystore 解密移后台：启动加载状态机单测（纯 JVM）。
 *
 * 覆盖两件可单测的事（UI 线程形态由 MainActivityStartupThreadingTest 源码断言锁住）：
 * 1. 在途加载去重：LOADING 中重复 beginLoad 返回 false；回填后恢复可派发；
 * 2. 启动路由判定：与旧 onStart 逐序等价（凭据缺失 → 配对流；server 缺失 →
 *    配对流；双备 → 主界面自启会话）。
 */
class StartupLoadCoordinatorTest {

    private fun creds() = DeviceCredentials(
        deviceId = "dev-1",
        deviceTokenHex = "ab",
        tokenVersion = 1,
        sessionId = "s-1",
    )

    @Test
    fun `在途加载去重-LOADING中不重复派发`() {
        val coordinator = StartupLoadCoordinator()
        assertEquals(StartupLoadCoordinator.Phase.IDLE, coordinator.phase())
        assertTrue("首次 onStart 应派发后台加载", coordinator.beginLoad("https://example.com") != null)
        assertEquals(StartupLoadCoordinator.Phase.LOADING, coordinator.phase())
        assertTrue("在途未回填时重复 onStart 不得重复派发", coordinator.beginLoad("https://example.com") == null)
        assertTrue(coordinator.beginLoad("https://example.com") == null)
        assertEquals(StartupLoadCoordinator.Phase.LOADING, coordinator.phase())
    }

    @Test
    fun `回填后恢复派发-凭据可能在后台被清除不能缓存判定`() {
        val coordinator = StartupLoadCoordinator()
        val ticket = coordinator.beginLoad("https://example.com")!!
        assertTrue(coordinator.markApplied(ticket, "https://example.com"))
        assertEquals(StartupLoadCoordinator.Phase.APPLIED, coordinator.phase())
        assertTrue("回填后的下一次 onStart 应重新加载", coordinator.beginLoad("https://example.com") != null)
        assertEquals(StartupLoadCoordinator.Phase.LOADING, coordinator.phase())
    }

    @Test fun lateLoadCannotUndoExplicitStop() {
        val c = StartupLoadCoordinator()
        val old = c.beginLoad("https://old.example")!!
        c.invalidate(suppressAutoStart = true)
        assertFalse(c.markApplied(old, "https://old.example"))
        val fresh = c.beginLoad("https://old.example")!!
        assertTrue(c.markApplied(fresh, "https://old.example"))
        assertFalse(c.mayAutoStart())
    }

    @Test fun stoppedOwnerCannotApplyOrConsumeNewOwnersResult() {
        val c = StartupLoadCoordinator()
        val old = c.beginLoad("https://a.example")!!
        c.invalidate()
        val fresh = c.beginLoad("https://a.example")!!
        assertFalse(c.markApplied(old, "https://a.example"))
        assertEquals(StartupLoadCoordinator.Phase.LOADING, c.phase())
        assertTrue(c.markApplied(fresh, "https://a.example"))
        assertFalse(c.markApplied(fresh, "https://a.example"))
    }

    @Test fun endpointChangeRejectsCapturedCredentials() {
        val c = StartupLoadCoordinator()
        val old = c.beginLoad("https://a.example")!!
        assertFalse(c.markApplied(old, "https://b.example"))
        assertEquals(StartupLoadCoordinator.Phase.IDLE, c.phase())
        assertTrue(c.beginLoad("https://b.example") != null)
    }

    @Test
    fun `路由判定-凭据缺失进配对流`() {
        assertEquals(
            StartupLoadCoordinator.Decision.RoutePairing,
            StartupLoadCoordinator.decide(credentials = null, serverAddress = "https://example.com"),
        )
    }

    @Test
    fun `路由判定-server地址缺失进配对流`() {
        assertEquals(
            StartupLoadCoordinator.Decision.RoutePairing,
            StartupLoadCoordinator.decide(credentials = creds(), serverAddress = null),
        )
    }

    @Test
    fun `路由判定-双备齐返回原样凭据与地址供自启会话`() {
        val c = creds()
        val decision = StartupLoadCoordinator.decide(c, "https://example.com")
        assertTrue(decision is StartupLoadCoordinator.Decision.StartSession)
        decision as StartupLoadCoordinator.Decision.StartSession
        assertSame("凭据须原样透传（不复制不改造）", c, decision.credentials)
        assertEquals("https://example.com", decision.baseUrl)
    }
}
