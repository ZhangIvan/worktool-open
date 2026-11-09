/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cn.worktool.open.core.protocol.delivery.JournalEntry
import cn.worktool.open.core.protocol.delivery.JournalState
import cn.worktool.open.core.protocol.delivery.JournalStore
import cn.worktool.open.core.protocol.delivery.Query503Phase
import cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry

/**
 * SQLite journal 落盘实现（T2.2 ④：AtLeastOnce 队列的持久层；
 * 语义与 JVM 单测中的 InMemoryJournalStore 等价，接口 = :core:protocol JournalStore）。
 *
 * 崩溃恢复：进程重启后重新打开数据库，[entries] 返回全部未完成条目由队列
 * flushPending 重放（eventId 不变 → 服务端幂等回执，spec §5.4.3）。
 * 线程模型：单连接 + 全接口互斥（写频度低：每帧一次 append/update）。
 *
 * 设备侧行为验证 = T2.5 真机联调（deferred；表结构与 SQL 变更须同步 :core:protocol 单测）。
 */
class SqliteJournalStore(context: Context, dbName: String = "worktool_protocol_journal.db") :
    JournalStore {

    private val helper = Helper(context.applicationContext, dbName)

    override fun append(entry: JournalEntry) = synchronized(helper) {
        helper.writableDatabase.execSQL(
            "INSERT OR IGNORE INTO outbound(event_id, frame_text, created_at, state, attempts) VALUES (?,?,?,?,?)",
            arrayOf(entry.eventId, entry.frameText, entry.createdAt, entry.state.name, entry.attempts),
        )
    }

    override fun update(eventId: String, state: JournalState, attempts: Int) {
        // 块体：避免表达式体把 SQLiteDatabase.update 的 Int 返回值推导为函数返回类型（≠接口 Unit，CI 编译失败根因）
        synchronized(helper) {
            val values = ContentValues().apply {
                put("state", state.name)
                put("attempts", attempts)
            }
            helper.writableDatabase.update("outbound", values, "event_id = ?", arrayOf(eventId))
        }
    }

    override fun entries(): List<JournalEntry> = synchronized(helper) {
        val out = mutableListOf<JournalEntry>()
        helper.readableDatabase.query(
            "outbound",
            arrayOf("event_id", "frame_text", "created_at", "state", "attempts"),
            null, null, null, null, "created_at ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += JournalEntry(
                    eventId = cursor.getString(0),
                    frameText = cursor.getString(1),
                    createdAt = cursor.getLong(2),
                    state = runCatching { JournalState.valueOf(cursor.getString(3)) }
                        .getOrDefault(JournalState.PENDING),
                    attempts = cursor.getInt(4),
                )
            }
        }
        out
    }

    override fun recordInboundStart(commandId: String, type: Int, epoch: Long): Boolean =
        synchronized(helper) {
            fun count(): Int = helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM inbound WHERE command_id = ?",
                arrayOf(commandId),
            ).use { it.moveToFirst(); it.getInt(0) }

            val before = count()
            helper.writableDatabase.execSQL(
                "INSERT OR IGNORE INTO inbound(command_id, type, epoch, started_at) VALUES (?,?,?,?)",
                arrayOf(commandId, type, epoch, System.currentTimeMillis()),
            )
            // 本次调用确实插入（此前不存在）→ true = 首次启动，允许副作用
            count() > before
        }

    override fun inboundType(commandId: String): Int? = synchronized(helper) {
        helper.readableDatabase.rawQuery("SELECT type FROM inbound WHERE command_id = ?", arrayOf(commandId)).use { if (it.moveToFirst()) it.getInt(0) else null }
    }

    override fun appliedEpoch(): Long = synchronized(helper) {
        helper.readableDatabase.rawQuery("SELECT value FROM meta WHERE key = 'appliedEpoch'", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }

    override fun setAppliedEpoch(epoch: Long) = synchronized(helper) {
        helper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO meta(key, value) VALUES ('appliedEpoch', ?)",
            arrayOf(epoch),
        )
    }

    override fun pruneDone(keep: Int) {
        // 块体同 update（避免表达式体歧义）。H1 DONE 化防回退窗口：仅保留最近 keep 条
        // DONE（created_at 倒序 + rowid 兜底同毫秒并列），其余已完成条目删除。
        if (keep <= 0) return
        synchronized(helper) {
            helper.writableDatabase.execSQL(
                "DELETE FROM outbound WHERE state = 'DONE' AND event_id NOT IN (" +
                    "SELECT event_id FROM outbound WHERE state = 'DONE' " +
                    "ORDER BY created_at DESC, rowid DESC LIMIT ?)",
                arrayOf(keep),
            )
        }
    }

    // ---- 503 持久确认（durable receipt；与 InMemoryJournalStore 同语义，2026-11-09）----

    override fun recordQuery503Receipt(entry: Query503ReceiptEntry): Boolean = synchronized(helper) {
        val db = helper.writableDatabase
        db.execSQL(
            "INSERT OR IGNORE INTO query503_receipt(command_id,phase,event_id,payload_digest,device_id,endpoint," +
                "created_at,expires_at,sent_at,confirmed_at,probe_attempts) VALUES (?,?,?,?,?,?,?,?,0,0,0)",
            arrayOf(
                entry.commandId, entry.phase.name, entry.eventId, entry.payloadDigest, entry.deviceId, entry.endpoint,
                entry.createdAt, entry.expiresAt,
            ),
        )
        // 身份一致性：同 commandId+phase 已存在且 eventId/digest 不同 = 冲突（不得发送）
        db.rawQuery(
            "SELECT event_id, payload_digest FROM query503_receipt WHERE command_id = ? AND phase = ?",
            arrayOf(entry.commandId, entry.phase.name),
        ).use { c ->
            c.moveToFirst() &&
                c.getString(0) == entry.eventId && c.getString(1) == entry.payloadDigest
        }
    }

    override fun markQuery503Sent(eventId: String, now: Long): Boolean = synchronized(helper) {
        val values = ContentValues().apply { put("sent_at", now) }
        helper.writableDatabase.update(
            "query503_receipt", values,
            "event_id = ? AND sent_at = 0", arrayOf(eventId),
        ) > 0
    }

    override fun confirmQuery503Receipt(
        commandId: String,
        phase: Query503Phase,
        eventId: String,
        payloadDigest: String,
        expectedDeviceId: String,
        expectedEndpoint: String,
        now: Long,
    ): Boolean = synchronized(helper) {
        if (expectedDeviceId.isBlank() || expectedEndpoint.isBlank()) return@synchronized false
        val values = ContentValues().apply { put("confirmed_at", now) }
        // 全字段匹配 + 未确认才推进（伪造/旧会话/跨指令确认一律 0 行）
        helper.writableDatabase.update(
            "query503_receipt", values,
            "command_id = ? AND phase = ? AND event_id = ? AND payload_digest = ? AND device_id = ? AND endpoint = ? AND expires_at > ? AND confirmed_at = 0",
            arrayOf(commandId, phase.name, eventId, payloadDigest, expectedDeviceId, expectedEndpoint, now.toString()),
        ) > 0
    }

    override fun query503Receipts(now: Long): List<Query503ReceiptEntry> = synchronized(helper) {
        val out = mutableListOf<Query503ReceiptEntry>()
        helper.readableDatabase.query(
            "query503_receipt",
            arrayOf("command_id", "phase", "event_id", "payload_digest", "device_id", "endpoint",
                "created_at", "expires_at", "sent_at", "confirmed_at", "probe_attempts"),
            "confirmed_at = 0 AND expires_at > ?", arrayOf(now.toString()),
            null, null, "created_at ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += cursorToEntry(cursor)
            }
        }
        out
    }

    override fun isQuery503ReceiptEvent(eventId: String): Boolean = synchronized(helper) {
        helper.readableDatabase.rawQuery("SELECT 1 FROM query503_receipt WHERE event_id = ? LIMIT 1", arrayOf(eventId)).use { it.moveToFirst() }
    }

    override fun query503Receipt(commandId: String, phase: Query503Phase): Query503ReceiptEntry? =
        synchronized(helper) {
            helper.readableDatabase.query(
                "query503_receipt",
                arrayOf("command_id", "phase", "event_id", "payload_digest", "device_id", "endpoint",
                    "created_at", "expires_at", "sent_at", "confirmed_at", "probe_attempts"),
                "command_id = ? AND phase = ?", arrayOf(commandId, phase.name),
                null, null, null,
            ).use { cursor ->
                if (cursor.moveToFirst()) cursorToEntry(cursor) else null
            }
        }

    override fun bumpQuery503Probe(eventId: String, maxAttempts: Int): Boolean = synchronized(helper) {
        // 先读后写（execSQL 无受影响行数）：未确认且未超上限才 +1（超限 false = 停止探测）
        val current = helper.readableDatabase.rawQuery(
            "SELECT probe_attempts, confirmed_at FROM query503_receipt WHERE event_id = ?",
            arrayOf(eventId),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) to c.getLong(1) else null }
        if (current == null || current.second > 0L || current.first >= maxAttempts) return@synchronized false
        helper.writableDatabase.execSQL(
            "UPDATE query503_receipt SET probe_attempts = probe_attempts + 1 WHERE event_id = ?",
            arrayOf(eventId),
        )
        true
    }

    override fun pruneQuery503Receipts(now: Long) {
        synchronized(helper) {
            helper.writableDatabase.execSQL(
                "DELETE FROM query503_receipt WHERE expires_at <= ? AND NOT EXISTS (SELECT 1 FROM outbound WHERE outbound.event_id = query503_receipt.event_id)",
                arrayOf(now.toString()),
            )
        }
    }

    private fun cursorToEntry(cursor: android.database.Cursor): Query503ReceiptEntry = Query503ReceiptEntry(
        commandId = cursor.getString(0),
        phase = runCatching { Query503Phase.valueOf(cursor.getString(1)) }.getOrDefault(Query503Phase.BODY),
        eventId = cursor.getString(2),
        payloadDigest = cursor.getString(3),
        deviceId = cursor.getString(4),
        endpoint = cursor.getString(5),
        createdAt = cursor.getLong(6),
        expiresAt = cursor.getLong(7),
        sentAt = cursor.getLong(8),
        confirmedAt = cursor.getLong(9),
        probeAttempts = cursor.getInt(10),
    )

    private class Helper(context: Context, name: String) :
        SQLiteOpenHelper(context, name, null, SCHEMA_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS outbound (
                    event_id TEXT PRIMARY KEY,
                    frame_text TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0
                )""",
            )
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS inbound (
                    command_id TEXT PRIMARY KEY,
                    type INTEGER NOT NULL,
                    epoch INTEGER NOT NULL,
                    started_at INTEGER NOT NULL
                )""",
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            createQuery503ReceiptTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v2（2026-11-09 503 闭环）：新增 query503_receipt 表（只存确认身份，
            // 不存第二份正文）；v1 表不动、无数据迁移。
            if (oldVersion < 2) createQuery503ReceiptTable(db)
        }

        private fun createQuery503ReceiptTable(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS query503_receipt (
                    command_id TEXT NOT NULL,
                    phase TEXT NOT NULL CHECK(phase IN ('BODY','RESULT')),
                    event_id TEXT NOT NULL,
                    payload_digest TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    endpoint TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    sent_at INTEGER NOT NULL DEFAULT 0,
                    confirmed_at INTEGER NOT NULL DEFAULT 0,
                    probe_attempts INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(command_id, phase)
                )""",
            )
        }

        companion object {
            const val SCHEMA_VERSION = 2
        }
    }
}
