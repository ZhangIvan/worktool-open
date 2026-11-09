/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.delivery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 503 持久确认记录语义（2026-11-09 503 闭环修复车道 B）：
 * 先落盘后上网、全字段匹配才确认、伪造/旧会话/跨指令确认拒绝、probe 上限、
 * 过期/作用域过滤、跨重启（snapshot）保持。
 */
class Query503ReceiptJournalTest {

    private fun entry(
        commandId: String = "cmd-1",
        phase: Query503Phase = Query503Phase.BODY,
        eventId: String = "event-body-1",
        digest: String = "a".repeat(64),
        deviceId: String = "device-1",
        endpoint: String = "wss://example.com",
        createdAt: Long = 1_000L,
        expiresAt: Long = 1_000L + 24 * 3_600_000L,
    ) = Query503ReceiptEntry(
        commandId = commandId, phase = phase, eventId = eventId, payloadDigest = digest,
        deviceId = deviceId, endpoint = endpoint, createdAt = createdAt, expiresAt = expiresAt,
    )

    @Test
    fun `record 幂等与身份冲突`() {
        val store = InMemoryJournalStore()
        assertTrue(store.recordQuery503Receipt(entry()))
        assertTrue("同身份重复落盘 = 幂等", store.recordQuery503Receipt(entry()))
        assertFalse("同 commandId+phase 异 eventId = 冲突，不得发送", store.recordQuery503Receipt(entry(eventId = "other")))
        assertFalse("同 commandId+phase 异 digest = 冲突", store.recordQuery503Receipt(entry(digest = "b".repeat(64))))
    }

    @Test
    fun `confirm 全字段匹配才推进-伪造拒绝-重复幂等`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry())
        assertTrue(store.markQuery503Sent("event-body-1", 2_000L))

        assertFalse("eventId 不匹配 → 拒绝", store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "forged", "a".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertFalse("digest 不匹配 → 拒绝", store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "c".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertFalse("phase 不匹配 → 拒绝", store.confirmQuery503Receipt("cmd-1", Query503Phase.RESULT, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertFalse("commandId 不匹配 → 拒绝", store.confirmQuery503Receipt("cmd-other", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertFalse("无记录 → 拒绝", store.confirmQuery503Receipt("absent", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 3_000L))

        assertTrue("全字段匹配 → 确认", store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertTrue(store.query503Receipt("cmd-1", Query503Phase.BODY)!!.confirmed())
        assertEquals(3_000L, store.query503Receipt("cmd-1", Query503Phase.BODY)!!.confirmedAt)
        assertFalse("已确认同身份重复 → 幂等 false（无新状态）", store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 4_000L))
    }

    @Test
    fun `sent 标记只升一次-状态观测非完成`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry())
        assertTrue(store.markQuery503Sent("event-body-1", 2_000L))
        assertFalse("重复 SENT 标记 = 幂等 false", store.markQuery503Sent("event-body-1", 2_500L))
        val record = store.query503Receipt("cmd-1", Query503Phase.BODY)!!
        assertTrue(record.sent())
        assertFalse("上网接纳 ≠ 服务端持久接纳", record.confirmed())
        assertFalse(store.markQuery503Sent("absent", 2_000L))
    }

    @Test
    fun `待确认查询过滤-过期与已确认不返回`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry(commandId = "fresh", eventId = "e-fresh"))
        store.recordQuery503Receipt(entry(commandId = "stale", eventId = "e-stale", expiresAt = 1_500L))
        store.recordQuery503Receipt(entry(commandId = "done", eventId = "e-done"))
        store.confirmQuery503Receipt("done", Query503Phase.BODY, "e-done", "a".repeat(64), "device-1", "wss://example.com", 1_200L)

        val pending = store.query503Receipts(now = 2_000L)
        assertEquals(listOf("fresh"), pending.map { it.commandId })
        assertNotNull("已确认记录仍可单查（诊断面）", store.query503Receipt("done", Query503Phase.BODY))
        assertEquals(0, store.query503Receipts(now = 1_000L + 24 * 3_600_000L).size)
    }

    @Test
    fun `probe 上限-确认后不再计数`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry())
        repeat(3) { assertTrue(store.bumpQuery503Probe("event-body-1", maxAttempts = 3)) }
        assertFalse("超上限 → false（停止探测）", store.bumpQuery503Probe("event-body-1", maxAttempts = 3))
        assertEquals(3, store.query503Receipt("cmd-1", Query503Phase.BODY)!!.probeAttempts)
        assertFalse(store.bumpQuery503Probe("absent", maxAttempts = 3))

        store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 2_000L)
        // 已确认后 bump 不再允许（防确认后再发 probe）
        val before = store.query503Receipt("cmd-1", Query503Phase.BODY)!!.probeAttempts
        assertFalse(store.bumpQuery503Probe("event-body-1", maxAttempts = 99))
        assertEquals(before, store.query503Receipt("cmd-1", Query503Phase.BODY)!!.probeAttempts)
    }

    @Test
    fun `过期清理与跨重启 snapshot 保持`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry(commandId = "live"))
        store.recordQuery503Receipt(entry(commandId = "dead", expiresAt = 1_500L))
        store.pruneQuery503Receipts(now = 2_000L)
        assertNull(store.query503Receipt("dead", Query503Phase.BODY))
        assertNotNull(store.query503Receipt("live", Query503Phase.BODY))

        // 崩溃/重启模拟：snapshot 重读后记录与状态保持（probe 恢复输入完整）
        store.markQuery503Sent("event-body-1", 1_200L)
        store.bumpQuery503Probe("event-body-1", maxAttempts = 16)
        val revived = store.snapshot()
        val record = revived.query503Receipt("live", Query503Phase.BODY)!!
        assertEquals("event-body-1", record.eventId)
        assertTrue(record.sent())
        assertEquals(1, record.probeAttempts)
        assertFalse(record.confirmed())
    }
    @Test
    fun `confirmation atomically rejects changed scope and expired record`() {
        val store = InMemoryJournalStore()
        store.recordQuery503Receipt(entry(expiresAt = 3_000L))
        assertFalse(store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "other", "wss://example.com", 2_000L))
        assertFalse(store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://other.example", 2_000L))
        assertFalse(store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 3_000L))
        assertFalse(store.query503Receipt("cmd-1", Query503Phase.BODY)!!.confirmed())
        assertTrue(store.confirmQuery503Receipt("cmd-1", Query503Phase.BODY, "event-body-1", "a".repeat(64), "device-1", "wss://example.com", 2_999L))
    }
}
