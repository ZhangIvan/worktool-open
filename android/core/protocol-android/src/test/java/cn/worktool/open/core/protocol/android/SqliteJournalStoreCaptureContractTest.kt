/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.delivery.CaptureReceiptV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * capture_receipt SQLite 契约静态断言（C1 合同 §1/§4）。
 *
 * 环境限制（如实登记）：本仓库 JVM 单测无 Robolectric/sqlite-jdbc（依赖冻结，
 * docs/03 SR-03/G3：除 OkHttp/kotlinx-serialization/JUnit/MockWebServer 外禁止引入），
 * SqliteJournalStore 历来为真机验证（T2.5 deferred）。因此「journal 无正文落盘」
 * 的文件级字节反例在此以**编译期常量静态审查**替代：DDL/INSERT 列清单与合同 §1
 * 逐列对齐、不含任何正文载体列；行为语义由 :core:protocol InMemory 等价实现覆盖。
 * （const val 编译期内联，本测试不实例化任何 Android 运行时类。）
 */
class SqliteJournalStoreCaptureContractTest {

    @Test
    fun `schema version v4 metadata cooldown migration`() {
        assertEquals(4, SqliteJournalStore.SCHEMA_VERSION)
        assertTrue("v3 新增 capture_receipt 表", SqliteJournalStore.CAPTURE_RECEIPT_DDL.contains("capture_receipt"))
        assertTrue("CREATE IF NOT EXISTS：旧库升级幂等", SqliteJournalStore.CAPTURE_RECEIPT_DDL.contains("CREATE TABLE IF NOT EXISTS"))
    }

    @Test
    fun `DDL 列清单与合同 §1 逐列对齐`() {
        val ddl = SqliteJournalStore.CAPTURE_RECEIPT_DDL
        for (column in listOf(
            "event_id TEXT PRIMARY KEY",
            "target TEXT NOT NULL",
            "payload_digest TEXT NOT NULL",
            "profile_id TEXT NOT NULL",
            "grant_id TEXT NOT NULL",
            "scope_kind TEXT NOT NULL",
            "endpoint TEXT NOT NULL",
            "expires_at INTEGER NOT NULL",
            "sent_at INTEGER NOT NULL DEFAULT 0",
            "wire_accepted INTEGER NOT NULL DEFAULT 0",
            "confirmed_at INTEGER NOT NULL DEFAULT 0",
            "probe_attempts INTEGER NOT NULL DEFAULT 0",
            "last_probe_at INTEGER",
        )) {
            assertTrue("合同 §1 列缺失：$column", ddl.contains(column))
        }
        assertTrue(
            "state 受 CHECK 约束（PENDING/SENT/CONFIRMED/EXPIRED）",
            ddl.contains("CHECK(state IN ('PENDING','SENT','CONFIRMED','EXPIRED'))"),
        )
    }

    @Test
    fun `落盘面无正文载体反例`() {
        val written = listOf(
            SqliteJournalStore.CAPTURE_RECEIPT_DDL,
            SqliteJournalStore.CAPTURE_RECEIPT_INSERT,
            SqliteJournalStore.CAPTURE_RECEIPT_FIFO_TRIM,
            SqliteJournalStore.CAPTURE_RECEIPT_EXPIRE_SWEEP,
        ).joinToString("\n")
        for (forbidden in listOf("titleList", "messageList", "itemMessageList", "nameList",
            "encryptedList", "frame_text", "body", "ciphertext")) {
            assertFalse("capture_receipt 写入面不得含正文载体：$forbidden", written.contains(forbidden))
        }
    }

    @Test
    fun `INSERT 写序初值 PENDING-零计数`() {
        val insert = SqliteJournalStore.CAPTURE_RECEIPT_INSERT
        assertTrue("先落盘 = PENDING", insert.contains("'PENDING'"))
        assertTrue("sent_at/wire_accepted/confirmed_at/probe_attempts 初值 0",
            insert.contains("?,?,?,?,?,?,?,?,0,0,0,'PENDING',0"))
    }

    @Test
    fun `FIFO 上限与过期清扫常量冻结`() {
        val trim = SqliteJournalStore.CAPTURE_RECEIPT_FIFO_TRIM
        assertTrue("LIMIT 512（合同 §1 上限）", trim.contains("LIMIT ${CaptureReceiptV1.MAX_ROWS}"))
        assertTrue("NOT IN keeps newest metadata; evicts oldest (host SQLite regression proves behavior)", trim.contains("ORDER BY expires_at DESC, rowid DESC"))
        assertFalse("FIFO 不豁免 CONFIRMED", trim.contains("state = 'CONFIRMED'"))

        val sweep = SqliteJournalStore.CAPTURE_RECEIPT_EXPIRE_SWEEP
        assertTrue("过期清扫只迁移 PENDING/SENT → EXPIRED（CONFIRMED 不动）",
            sweep.contains("state IN ('PENDING','SENT')") && sweep.contains("'EXPIRED'"))
        assertTrue("按 expires_at（24h）判定", sweep.contains("expires_at <= ?"))
    }

    @Test
    fun `读取列序与行映射一致`() {
        assertEquals(
            listOf("event_id", "target", "payload_digest", "profile_id", "grant_id", "scope_kind",
                "endpoint", "expires_at", "sent_at", "wire_accepted", "confirmed_at", "state", "probe_attempts", "last_probe_at"),
            SqliteJournalStore.CAPTURE_RECEIPT_COLUMNS.toList(),
        )
    }
}
