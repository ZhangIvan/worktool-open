/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cn.worktool.open.core.protocol.delivery.CaptureReceiptEntry
import cn.worktool.open.core.protocol.delivery.CaptureReceiptState
import cn.worktool.open.core.protocol.delivery.CaptureReceiptV1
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

    // ---- capture_receipt_v1 持久接纳记账（C1 车道，schema v3；与 InMemoryJournalStore 同语义，2026-11-11）----
    // 写入面**只含身份与摘要**（合同 §0/§1：绝不记录 bean/title/messageList/密文）；
    // SQL 常量化（companion const）供纯 JVM 契约测试静态断言列清单，无需 Android 运行时。

    override fun recordCaptureReceipt(entry: CaptureReceiptEntry): Boolean = synchronized(helper) {
        val db = helper.writableDatabase
        // 每次记录时清扫（合同 §1）：now 按冻结 TTL 自标准 expiresAt 反推。
        db.execSQL(CAPTURE_RECEIPT_EXPIRE_SWEEP, arrayOf((entry.expiresAt - CaptureReceiptV1.RECORD_TTL_MILLIS).toString()))
        db.execSQL(
            CAPTURE_RECEIPT_INSERT,
            arrayOf(
                entry.eventId, entry.target, entry.payloadDigest, entry.profileId, entry.grantId,
                entry.scopeKind, entry.endpoint, entry.expiresAt,
            ),
        )
        // FIFO ≤512：先淘汰最旧（含 CONFIRMED；合同 §1）
        db.execSQL(CAPTURE_RECEIPT_FIFO_TRIM)
        // 身份一致性：同 eventId 已存在且 digest/target/endpoint 不同 = 冲突（不得发送）
        db.rawQuery(
            "SELECT payload_digest, target, endpoint FROM capture_receipt WHERE event_id = ?",
            arrayOf(entry.eventId),
        ).use { c ->
            c.moveToFirst() &&
                c.getString(0) == entry.payloadDigest && c.getString(1) == entry.target && c.getString(2) == entry.endpoint
        }
    }

    override fun markCaptureSent(eventId: String, now: Long): Boolean = synchronized(helper) {
        val values = ContentValues().apply {
            put("state", CaptureReceiptState.SENT.name)
            put("sent_at", now)
            put("wire_accepted", 1)
        }
        helper.writableDatabase.update(
            "capture_receipt", values,
            "event_id = ? AND state = 'PENDING' AND sent_at = 0", arrayOf(eventId),
        ) > 0
    }

    override fun confirmCaptureReceipt(eventId: String, payloadDigest: String, now: Long): Boolean =
        synchronized(helper) {
            val values = ContentValues().apply {
                put("state", CaptureReceiptState.CONFIRMED.name)
                put("confirmed_at", now)
            }
            // 全字段匹配（eventId+payloadDigest）+ 未过期 + 非终态才推进（伪造/digest 分歧一律 0 行）
            helper.writableDatabase.update(
                "capture_receipt", values,
                "event_id = ? AND payload_digest = ? AND state IN ('PENDING','SENT') AND expires_at > ? AND confirmed_at = 0",
                arrayOf(eventId, payloadDigest, now.toString()),
            ) > 0
        }

    override fun expireCaptureReceipt(eventId: String, now: Long): Boolean = synchronized(helper) {
        val values = ContentValues().apply { put("state", CaptureReceiptState.EXPIRED.name) }
        helper.writableDatabase.update(
            "capture_receipt", values,
            "event_id = ? AND state IN ('PENDING','SENT')", arrayOf(eventId),
        ) > 0
    }

    override fun expireSweepCaptureReceipts(now: Long): Int = synchronized(helper) {
        val values = ContentValues().apply { put("state", CaptureReceiptState.EXPIRED.name) }
        helper.writableDatabase.update(
            "capture_receipt", values,
            "state IN ('PENDING','SENT') AND expires_at <= ?", arrayOf(now.toString()),
        )
    }

    override fun captureReceipts(now: Long): List<CaptureReceiptEntry> = synchronized(helper) {
        val out = mutableListOf<CaptureReceiptEntry>()
        helper.readableDatabase.query(
            "capture_receipt", CAPTURE_RECEIPT_COLUMNS,
            "state IN ('PENDING','SENT') AND expires_at > ?", arrayOf(now.toString()),
            null, null, "expires_at ASC, rowid ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursorToCaptureEntry(cursor)
        }
        out
    }

    override fun captureReceipt(eventId: String): CaptureReceiptEntry? = synchronized(helper) {
        helper.readableDatabase.query(
            "capture_receipt", CAPTURE_RECEIPT_COLUMNS,
            "event_id = ?", arrayOf(eventId),
            null, null, null,
        ).use { cursor -> if (cursor.moveToFirst()) cursorToCaptureEntry(cursor) else null }
    }

    override fun reserveCaptureProbe(eventId: String, target: String, endpoint: String, now: Long): Boolean = synchronized(helper) {
        if (now < 0) return@synchronized false
        // One conditional UPDATE protects across different helper instances/processes, not just this lock.
        helper.writableDatabase.compileStatement(CAPTURE_PROBE_RESERVE).use { statement ->
            statement.bindLong(1, now)
            statement.bindString(2, eventId)
            statement.bindString(3, target)
            statement.bindString(4, endpoint)
            statement.bindLong(5, now)
            statement.bindLong(6, now - CaptureReceiptV1.PROBE_MIN_INTERVAL_MILLIS)
            statement.executeUpdateDelete() == 1
        }
    }

    private fun cursorToCaptureEntry(cursor: android.database.Cursor): CaptureReceiptEntry = CaptureReceiptEntry(
        eventId = cursor.getString(0),
        target = cursor.getString(1),
        payloadDigest = cursor.getString(2),
        profileId = cursor.getString(3),
        grantId = cursor.getString(4),
        scopeKind = cursor.getString(5),
        endpoint = cursor.getString(6),
        expiresAt = cursor.getLong(7),
        sentAt = cursor.getLong(8),
        wireAccepted = cursor.getInt(9) != 0,
        confirmedAt = cursor.getLong(10),
        state = runCatching { CaptureReceiptState.valueOf(cursor.getString(11)) }
            .getOrDefault(CaptureReceiptState.EXPIRED),
        probeAttempts = cursor.getInt(12),
        lastProbeAt = if (cursor.isNull(13)) null else cursor.getLong(13),
    )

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
            createCaptureReceiptTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v2/v3 add receipt tables; v4 adds metadata-only durable probe timing.
            // SQLiteOpenHelper wraps upgrade in its transaction. No account or key data changes.
            // Old APK schema downgrade is not supported; rollback requires a reviewed matching backup.
            if (oldVersion < 2) createQuery503ReceiptTable(db)
            if (oldVersion < 3) createCaptureReceiptTable(db)
            else if (oldVersion < 4) {
                db.execSQL(CAPTURE_PROBE_MIGRATION)
                // v3 lacks the last attempt time. Conservatively start a fresh cooldown,
                // without changing attempts, receipt state or any paired/account identity.
                db.execSQL(CAPTURE_PROBE_MIGRATION_COOLDOWN, arrayOf(System.currentTimeMillis()))
            }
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

        private fun createCaptureReceiptTable(db: SQLiteDatabase) {
            db.execSQL(CAPTURE_RECEIPT_DDL)
        }
    }

    companion object {
        const val SCHEMA_VERSION = 4

        /**
         * capture_receipt DDL（C1 合同 §1 列清单，主键 event_id）。**只含身份与摘要
         * 字段**——无任何正文/密文载体列。const 常量：纯 JVM 契约测试可静态断言，
         * 不实例化 Android 依赖。
         */
        const val CAPTURE_RECEIPT_DDL =
            """CREATE TABLE IF NOT EXISTS capture_receipt (
                event_id TEXT PRIMARY KEY,
                target TEXT NOT NULL,
                payload_digest TEXT NOT NULL,
                profile_id TEXT NOT NULL,
                grant_id TEXT NOT NULL,
                scope_kind TEXT NOT NULL,
                endpoint TEXT NOT NULL,
                expires_at INTEGER NOT NULL,
                sent_at INTEGER NOT NULL DEFAULT 0,
                wire_accepted INTEGER NOT NULL DEFAULT 0,
                confirmed_at INTEGER NOT NULL DEFAULT 0,
                state TEXT NOT NULL CHECK(state IN ('PENDING','SENT','CONFIRMED','EXPIRED')),
                probe_attempts INTEGER NOT NULL DEFAULT 0,
                last_probe_at INTEGER
            )"""

        const val CAPTURE_PROBE_MIGRATION =
            "ALTER TABLE capture_receipt ADD COLUMN last_probe_at INTEGER"
        const val CAPTURE_PROBE_MIGRATION_COOLDOWN =
            "UPDATE capture_receipt SET last_probe_at = ? WHERE probe_attempts > 0"
        const val CAPTURE_PROBE_RESERVE =
            """UPDATE capture_receipt SET probe_attempts = probe_attempts + 1, last_probe_at = ?
                WHERE event_id = ? AND target = ? AND endpoint = ? AND expires_at > ?
                  AND state IN ('PENDING','SENT') AND probe_attempts >= 0 AND probe_attempts < 3
                  AND (last_probe_at IS NULL OR (last_probe_at >= 0 AND last_probe_at <= ?))"""

        /** INSERT 列清单（同样只含身份与摘要；写序=PENDING 先落盘后 ws.send）。 */
        const val CAPTURE_RECEIPT_INSERT =
            "INSERT OR IGNORE INTO capture_receipt(" +
                "event_id,target,payload_digest,profile_id,grant_id,scope_kind,endpoint,expires_at," +
                "sent_at,wire_accepted,confirmed_at,state,probe_attempts" +
                ") VALUES (?,?,?,?,?,?,?,?,0,0,0,'PENDING',0)"

        /** FIFO ≤512：先淘汰最旧（expires_at 序，含 CONFIRMED；合同 §1）。 */
        const val CAPTURE_RECEIPT_FIFO_TRIM =
            "DELETE FROM capture_receipt WHERE event_id NOT IN (" +
                "SELECT event_id FROM capture_receipt ORDER BY expires_at DESC, rowid DESC LIMIT ${CaptureReceiptV1.MAX_ROWS})"

        /** 24h 过期清扫：PENDING/SENT → EXPIRED（journal 打开时与每次记录时）。 */
        const val CAPTURE_RECEIPT_EXPIRE_SWEEP =
            "UPDATE capture_receipt SET state = 'EXPIRED' WHERE state IN ('PENDING','SENT') AND expires_at <= ?"

        /** 读取列序（[cursorToCaptureEntry] 下标一一对应）。 */
        val CAPTURE_RECEIPT_COLUMNS = arrayOf(
            "event_id", "target", "payload_digest", "profile_id", "grant_id", "scope_kind",
            "endpoint", "expires_at", "sent_at", "wire_accepted", "confirmed_at", "state", "probe_attempts", "last_probe_at",
        )
    }
}
