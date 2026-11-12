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
 * capture_receipt_v1 持久接纳记账语义（C1 冻结合同 §1/§2/§3，2026-11-11；
 * 样式对齐 Query503ReceiptJournalTest）：
 * 先落盘 PENDING 后上网、全字段匹配才 CONFIRMED（digest 不匹配反例）、冲突→EXPIRED、
 * probe 上限（≤3）、探针输入过滤（SENT 且未过期）、512 行 FIFO、24h 过期、
 ** 绝不记录正文/密文**（记录面无 title/messageList 反例）、跨重启 snapshot 保持。
 */
class CaptureReceiptJournalTest {

    private fun entry(
        eventId: String = "event-capture-1",
        digest: String = "a".repeat(64),
        target: String = "device-1",
        endpoint: String = "wss://example.com",
        expiresAt: Long = 1_000L + CaptureReceiptV1.RECORD_TTL_MILLIS,
        profileId: String = "profile-a",
        scopeKind: String = "display_title_class",
    ) = CaptureReceiptEntry(
        eventId = eventId, target = target, payloadDigest = digest, profileId = profileId,
        grantId = "", scopeKind = scopeKind, endpoint = endpoint, expiresAt = expiresAt,
    )

    @Test
    fun `record 幂等与身份冲突-落盘即 PENDING 无正文`() {
        val store = InMemoryJournalStore()
        assertTrue(store.recordCaptureReceipt(entry()))
        val row = store.captureReceipt("event-capture-1")!!
        assertEquals("先落盘 = PENDING（未发送）", CaptureReceiptState.PENDING, row.state)
        assertFalse("PENDING 未上网：wireAccepted=false", row.wireAccepted)
        assertEquals(0L, row.sentAt)
        assertTrue("同身份重复落盘 = 幂等", store.recordCaptureReceipt(entry()))
        assertEquals("幂等不回退状态（已 SENT 保留）", CaptureReceiptState.PENDING, store.captureReceipt("event-capture-1")!!.state)
        assertFalse("同 eventId 异 digest = 冲突，不得发送", store.recordCaptureReceipt(entry(digest = "b".repeat(64))))
        assertFalse("同 eventId 异 target = 冲突", store.recordCaptureReceipt(entry(target = "device-2")))
        assertFalse("同 eventId 异 endpoint = 冲突", store.recordCaptureReceipt(entry(endpoint = "wss://other")))
        assertEquals("冲突不新增不覆盖", CaptureReceiptState.PENDING, store.captureReceipt("event-capture-1")!!.state)
        assertEquals("冲突样本不覆盖原 digest", "a".repeat(64), store.captureReceipt("event-capture-1")!!.payloadDigest)
    }

    @Test
    fun `sent 标记只升一次-本地接纳非服务端接纳`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry())
        assertTrue(store.markCaptureSent("event-capture-1", 2_000L))
        val row = store.captureReceipt("event-capture-1")!!
        assertEquals(CaptureReceiptState.SENT, row.state)
        assertTrue("ws.send true → wire_accepted=1", row.wireAccepted)
        assertEquals(2_000L, row.sentAt)
        assertFalse("重复 SENT 标记 = 幂等 false", store.markCaptureSent("event-capture-1", 2_500L))
        assertFalse("无记录不可标", store.markCaptureSent("absent", 2_000L))
        assertFalse("上网接纳 ≠ 服务端持久接纳", row.confirmed())
    }

    @Test
    fun `confirm 全字段匹配才推进-digest 不匹配不 CONFIRMED`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry())
        store.markCaptureSent("event-capture-1", 2_000L)

        assertFalse("eventId 不匹配 → 拒绝", store.confirmCaptureReceipt("forged", "a".repeat(64), 3_000L))
        assertFalse("digest 不匹配 → 拒绝（不 CONFIRMED）", store.confirmCaptureReceipt("event-capture-1", "c".repeat(64), 3_000L))
        assertEquals("拒绝后状态不变（仍 SENT）", CaptureReceiptState.SENT, store.captureReceipt("event-capture-1")!!.state)

        assertTrue("全字段匹配 → CONFIRMED", store.confirmCaptureReceipt("event-capture-1", "a".repeat(64), 3_000L))
        assertTrue(store.captureReceipt("event-capture-1")!!.confirmed())
        assertEquals(3_000L, store.captureReceipt("event-capture-1")!!.confirmedAt)
        assertFalse("已 CONFIRMED 重复确认 → 幂等 false", store.confirmCaptureReceipt("event-capture-1", "a".repeat(64), 4_000L))
    }

    @Test
    fun `confirm 过期边界拒绝`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry(expiresAt = 3_000L))
        store.markCaptureSent("event-capture-1", 2_000L)
        assertFalse("过期时刻不可确认", store.confirmCaptureReceipt("event-capture-1", "a".repeat(64), 3_000L))
        assertTrue("过期前可确认", store.confirmCaptureReceipt("event-capture-1", "a".repeat(64), 2_999L))
    }

    @Test
    fun `冲突 expire-PENDING 与 SENT 可迁移-终态不可`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry(eventId = "pending-row"))
        store.recordCaptureReceipt(entry(eventId = "sent-row"))
        store.markCaptureSent("sent-row", 1_500L)
        assertTrue(store.expireCaptureReceipt("pending-row", 2_000L))
        assertTrue(store.expireCaptureReceipt("sent-row", 2_000L))
        assertEquals(CaptureReceiptState.EXPIRED, store.captureReceipt("pending-row")!!.state)
        assertEquals(CaptureReceiptState.EXPIRED, store.captureReceipt("sent-row")!!.state)
        assertFalse("无记录不可 expire", store.expireCaptureReceipt("absent", 2_000L))
        assertFalse("EXPIRED 幂等 false", store.expireCaptureReceipt("sent-row", 2_100L))
    }

    @Test
    fun `探针输入含 PENDING SENT 且未过期-EXPIRED 后不再探针`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry(eventId = "pending"))
        store.recordCaptureReceipt(entry(eventId = "sent-fresh"))
        store.markCaptureSent("sent-fresh", 1_200L)
        store.recordCaptureReceipt(entry(eventId = "sent-stale", expiresAt = 1_500L))
        store.markCaptureSent("sent-stale", 1_400L)
        store.recordCaptureReceipt(entry(eventId = "confirmed"))
        store.markCaptureSent("confirmed", 1_200L)
        store.confirmCaptureReceipt("confirmed", "a".repeat(64), 1_300L)
        store.recordCaptureReceipt(entry(eventId = "expired-by-sweep", expiresAt = 900L))

        val now = 1_600L
        assertEquals("PENDING 发送结果不明也可只读查询；终态和过期不探",
            listOf("pending", "sent-fresh"), store.captureReceipts(now).map { it.eventId })
    }

    @Test
    fun `probe 上限 3 次`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry())
        store.markCaptureSent("event-capture-1", 1_500L)
        repeat(CaptureReceiptV1.PROBE_MAX_ATTEMPTS) {
            assertTrue(store.reserveCaptureProbe("event-capture-1", "device-1", "wss://example.com", 2_000L + it * 30_000L))
        }
        assertFalse("超过 3 次 → false（停止探测）", store.reserveCaptureProbe("event-capture-1", "device-1", "wss://example.com", 92_000L))
        assertEquals(CaptureReceiptV1.PROBE_MAX_ATTEMPTS, store.captureReceipt("event-capture-1")!!.probeAttempts)
        assertFalse("无记录不可 bump", store.reserveCaptureProbe("absent", "device-1", "wss://example.com", 2_000L))
        // PENDING 可能已上网但发送状态未落盘；只读查询不重投正文
        store.recordCaptureReceipt(entry(eventId = "still-pending"))
        assertTrue(store.reserveCaptureProbe("still-pending", "device-1", "wss://example.com", 2_000L))
    }

    @Test
    fun `EXPIRED 后不再探针-confirm 后不再 bump`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry())
        store.markCaptureSent("event-capture-1", 1_500L)
        assertTrue(store.expireCaptureReceipt("event-capture-1", 1_600L))
        assertTrue("EXPIRED 不进探针输入", store.captureReceipts(1_700L).isEmpty())
        assertFalse(store.reserveCaptureProbe("event-capture-1", "device-1", "wss://example.com", 2_000L))

        store.recordCaptureReceipt(entry(eventId = "later-confirmed"))
        store.markCaptureSent("later-confirmed", 1_500L)
        store.confirmCaptureReceipt("later-confirmed", "a".repeat(64), 1_600L)
        assertFalse("CONFIRMED 后不再 bump", store.reserveCaptureProbe("later-confirmed", "device-1", "wss://example.com", 2_000L))
    }

    @Test
    fun `24h 过期清扫-journal 打开时与每次记录时`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry(eventId = "live", expiresAt = 5_000L))
        store.recordCaptureReceipt(entry(eventId = "dead", expiresAt = 1_500L))
        store.markCaptureSent("dead", 1_400L)

        // 记录时清扫：第 3 次 record（now=2_000 反推自 expiresAt-TTL）迁移 dead
        store.recordCaptureReceipt(entry(eventId = "third", expiresAt = 2_000L + CaptureReceiptV1.RECORD_TTL_MILLIS))
        assertEquals(CaptureReceiptState.EXPIRED, store.captureReceipt("dead")!!.state)
        assertEquals(CaptureReceiptState.PENDING, store.captureReceipt("live")!!.state)

        // journal 打开时清扫（prepareStart 时机）：CONFIRMED 不迁移
        store.confirmCaptureReceipt("third", "a".repeat(64), 2_100L)
        val migrated = store.expireSweepCaptureReceipts(9_999L)
        assertEquals(CaptureReceiptState.EXPIRED, store.captureReceipt("live")!!.state)
        assertEquals("CONFIRMED 保持（终态不可迁移）", CaptureReceiptState.CONFIRMED, store.captureReceipt("third")!!.state)
        assertEquals("仅 live 一行迁移", 1, migrated)
    }

    @Test
    fun `512 行 FIFO 先淘汰最旧-含 CONFIRMED 也可淘汰`() {
        val store = InMemoryJournalStore()
        val ttl = CaptureReceiptV1.RECORD_TTL_MILLIS
        for (i in 1..CaptureReceiptV1.MAX_ROWS) {
            store.recordCaptureReceipt(entry(eventId = "row-$i", expiresAt = 10_000L + i + ttl))
        }
        assertEquals(CaptureReceiptV1.MAX_ROWS, totalRows(store))
        // 最旧行（row-1，expires_at 最小）先淘汰，即使它是 CONFIRMED
        store.confirmCaptureReceipt("row-1", "a".repeat(64), 11_000L)
        store.recordCaptureReceipt(entry(eventId = "row-513", expiresAt = 10_000L + 513 + ttl))
        assertEquals("上限恒 512", CaptureReceiptV1.MAX_ROWS, totalRows(store))
        assertNull("最旧 CONFIRMED 也可淘汰（合同 §1 先淘汰最旧）", store.captureReceipt("row-1"))
        assertNotNull(store.captureReceipt("row-2"))
        assertNotNull(store.captureReceipt("row-513"))
    }

    private fun totalRows(store: InMemoryJournalStore): Int {
        // 计数面：全部状态行数（探针输入不含非 SENT，用逐 eventId 探测 512+2 个槽位）
        var count = 0
        for (i in 1..CaptureReceiptV1.MAX_ROWS + 2) if (store.captureReceipt("row-$i") != null) count++
        return count
    }

    @Test
    fun `记录面绝不落正文-title-messageList-密文反例`() {
        val store = InMemoryJournalStore()
        val secretTitle = "机密会话标题-SENSITIVE-TITLE"
        val secretText = "messageList-正文-secret-ciphertext-hex-00112233"
        // 记录仅由身份与摘要构成：与正文来源完全隔离
        store.recordCaptureReceipt(entry(eventId = "clean"))
        store.markCaptureSent("clean", 1_500L)
        store.reserveCaptureProbe("clean", "device-1", "wss://example.com", 2_000L)
        val row = store.captureReceipt("clean")!!
        val projection = listOf(row.eventId, row.target, row.payloadDigest, row.profileId,
            row.grantId, row.scopeKind, row.endpoint, row.state.name) + listOf(row.sentAt, row.confirmedAt, row.probeAttempts).map { it.toString() }
        assertTrue("记录面不得含 title", projection.none { it.contains("SENSITIVE-TITLE") || it.contains(secretTitle) })
        assertTrue("记录面不得含 messageList 正文/密文", projection.none { it.contains("messageList") || it.contains(secretText) })
        // snapshot（模拟重启重读 SQLite）后同样无正文
        val revived = store.snapshot()
        val revivedRow = revived.captureReceipt("clean")!!
        assertTrue(revivedRow.profileId == "profile-a" && revivedRow.sent())
        assertEquals("跨重启状态保持", CaptureReceiptState.SENT, revivedRow.state)
        assertEquals(1, revivedRow.probeAttempts)
    }

    @Test
    fun `snapshot 跨重启保持探针输入与状态`() {
        val store = InMemoryJournalStore()
        store.recordCaptureReceipt(entry(eventId = "probe-input"))
        store.markCaptureSent("probe-input", 1_200L)
        store.reserveCaptureProbe("probe-input", "device-1", "wss://example.com", 2_000L)
        val revived = store.snapshot()
        assertEquals(listOf("probe-input"), revived.captureReceipts(1_300L).map { it.eventId })
        assertEquals(1, revived.captureReceipt("probe-input")!!.probeAttempts)
        assertTrue("snapshot 记录与源一致", revived.recordCaptureReceipt(entry(eventId = "probe-input")))
    }

    @Test fun durableReservationSurvivesRestartAndClockRollback() {
        val store=InMemoryJournalStore();store.recordCaptureReceipt(entry())
        assertTrue(store.reserveCaptureProbe("event-capture-1","device-1","wss://example.com",2_000L))
        val reopened=store.snapshot()
        assertEquals(2_000L,reopened.captureReceipt("event-capture-1")!!.lastProbeAt)
        for (time in listOf(-1L, 1_999L, 2_000L,31_999L))
            assertFalse(reopened.reserveCaptureProbe("event-capture-1","device-1","wss://example.com",time))
        assertTrue(reopened.reserveCaptureProbe("event-capture-1","device-1","wss://example.com",32_000L))
        assertEquals(2,reopened.captureReceipt("event-capture-1")!!.probeAttempts)
        assertTrue(reopened.entries().isEmpty())
    }
    @Test fun reservationRechecksExpiryScopeAndTerminalStateAtomically() {
        val store=InMemoryJournalStore();store.recordCaptureReceipt(entry(expiresAt=3_000L))
        assertFalse(store.reserveCaptureProbe("event-capture-1","other","wss://example.com",2_000L))
        assertFalse(store.reserveCaptureProbe("event-capture-1","device-1","other",2_000L))
        assertFalse(store.reserveCaptureProbe("event-capture-1","device-1","wss://example.com",3_000L))
        assertEquals(0,store.captureReceipt("event-capture-1")!!.probeAttempts)
        assertTrue(store.confirmCaptureReceipt("event-capture-1","a".repeat(64),2_000L))
        assertFalse(store.reserveCaptureProbe("event-capture-1","device-1","wss://example.com",2_001L))
    }

    @Test
    fun `冻结公式常量-golden 向量`() {
        // SHA256("incoming-text-snapshot-v1:" + "[{\"type\":101}]") 固定向量
        // （与合同 §1 冻结公式一致；双端一致性 golden 由本向量锚定）
        val plaintext = "[{\"type\":101}]"
        val digest = CaptureReceiptV1.payloadDigestOf(plaintext)
        assertEquals(64, digest.length)
        assertEquals(
            cn.worktool.open.core.protocol.crypto.Digests.sha256Hex("incoming-text-snapshot-v1:" + plaintext),
            digest,
        )
        // 前缀改变 → 摘要改变（防公式漂移）
        assertFalse(digest == cn.worktool.open.core.protocol.crypto.Digests.sha256Hex(plaintext))
        assertEquals("capture_receipt_v1", CaptureReceiptV1.PROBE_REQUEST)
        assertEquals("admitted", CaptureReceiptV1.MARKER_ADMITTED)
        assertEquals(512, CaptureReceiptV1.MAX_ROWS)
        assertEquals(3, CaptureReceiptV1.PROBE_MAX_ATTEMPTS)
        assertEquals(30_000L, CaptureReceiptV1.PROBE_MIN_INTERVAL_MILLIS)
        assertEquals(24L * 3_600_000L, CaptureReceiptV1.RECORD_TTL_MILLIS)
    }
}
