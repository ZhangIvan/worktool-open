/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cn.worktool.open.core.protocol.delivery.OrdinarySendBeginResult
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaim
import cn.worktool.open.core.protocol.delivery.OrdinarySendClaimStore
import cn.worktool.open.core.protocol.delivery.OrdinarySendOutcome

/** Dedicated metadata store. No v4 protocol-journal migration or payload replay. */
class SqliteOrdinarySendClaimStore(context: Context) : OrdinarySendClaimStore {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, "worktool_send_authority_v1.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) = db.execSQL(DDL)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("Unsupported ordinary send authority schema")
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            fun normalized(sql: String) = sql.trim().replace(Regex("\\s+"), " ")
            val table = db.rawQuery(
                "SELECT type, name, sql, 0 FROM sqlite_master UNION ALL " +
                    "SELECT type, name, sql, 1 FROM sqlite_temp_master",
                null,
            ).use { cursor ->
                val rows = mutableListOf<Triple<String, String, String?>>()
                while (cursor.moveToNext()) {
                    check(cursor.getInt(3) == 0) { "Unexpected temporary authority schema object" }
                    if (!(cursor.getString(0) == "table" && cursor.getString(1) == "android_metadata")) {
                        rows += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
                    }
                }
                rows
            }
            val ddl = table.singleOrNull { it.first == "table" && it.second == TABLE }?.third
            check(table.toSet() == setOf(
                Triple("index", "sqlite_autoindex_$TABLE" + "_1", null),
                Triple("table", TABLE, ddl),
            ) && normalized(ddl.orEmpty()) == normalized(DDL)) {
                "Incompatible ordinary send authority schema"
            }
        }
    }

    override fun recoverStarted() = synchronized(helper) {
        helper.writableDatabase.execSQL(RECOVER)
    }

    override fun begin(claim: OrdinarySendClaim, now: Long): Boolean = synchronized(helper) {
        if (now < claim.createdAt || now >= claim.expiresAt) return@synchronized false
        helper.writableDatabase.compileStatement(BEGIN).use { statement ->
            statement.bindString(1, claim.commandId)
            statement.bindString(2, claim.endpointDigest)
            statement.bindString(3, claim.ownerDigest)
            statement.bindString(4, claim.payloadDigest)
            statement.bindLong(5, claim.tokenVersion.toLong())
            statement.bindLong(6, claim.createdAt)
            statement.bindLong(7, claim.expiresAt)
            statement.executeInsert() != -1L
        }
    }

    override fun beginResult(claim: OrdinarySendClaim, now: Long): OrdinarySendBeginResult = synchronized(helper) {
        if (now < claim.createdAt || now >= claim.expiresAt) return@synchronized OrdinarySendBeginResult.RETAINED_OR_UNAVAILABLE
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val result = if (begin(claim, now)) OrdinarySendBeginResult.STARTED else {
                // Classify under the same write transaction as insertion. Existing claims,
                // including ambiguous/recovered attempts, must never become fresh failures.
                val retained = db.rawQuery(RETAINED, arrayOf(claim.commandId)).use { it.moveToFirst() }
                val full = db.rawQuery(COUNT, null).use { it.moveToFirst(); it.getLong(0) >= MAX_RECORDS }
                if (!retained && full) OrdinarySendBeginResult.CAPACITY_EXHAUSTED
                else OrdinarySendBeginResult.RETAINED_OR_UNAVAILABLE
            }
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    private fun OrdinarySendClaim.identityArgs() = arrayOf(
        commandId, endpointDigest, ownerDigest, payloadDigest, tokenVersion.toString(), createdAt.toString(), expiresAt.toString(),
    )

    override fun isStarted(claim: OrdinarySendClaim): Boolean = synchronized(helper) {
        helper.readableDatabase.rawQuery(STARTED, claim.identityArgs()).use { it.moveToFirst() }
    }

    override fun finish(claim: OrdinarySendClaim, outcome: OrdinarySendOutcome): Boolean = synchronized(helper) {
        helper.writableDatabase.compileStatement(FINISH).use { statement ->
            statement.bindString(1, outcome.name)
            claim.identityArgs().forEachIndexed { index, value -> statement.bindString(index + 2, value) }
            statement.executeUpdateDelete() == 1
        }
    }

    companion object {
        const val TABLE = "ordinary_send_claim_v1"
        const val MAX_RECORDS = 4096
        const val DDL = """CREATE TABLE ordinary_send_claim_v1 (
            command_id TEXT PRIMARY KEY NOT NULL,
            endpoint_digest TEXT NOT NULL CHECK(length(endpoint_digest)=64),
            owner_digest TEXT NOT NULL CHECK(length(owner_digest)=64),
            payload_digest TEXT NOT NULL CHECK(length(payload_digest)=64),
            token_version INTEGER NOT NULL CHECK(token_version>0),
            created_at INTEGER NOT NULL CHECK(created_at>0),
            expires_at INTEGER NOT NULL CHECK(expires_at-created_at=86400000),
            state TEXT NOT NULL CHECK(state IN ('STARTED','UNKNOWN','NOT_ATTEMPTED','LOCAL_SENT'))
        )"""
        const val BEGIN = """INSERT OR IGNORE INTO ordinary_send_claim_v1
            (command_id, endpoint_digest, owner_digest, payload_digest, token_version, created_at, expires_at, state)
            SELECT ?,?,?,?,?,?,?,'STARTED'
            WHERE (SELECT COUNT(*) FROM ordinary_send_claim_v1) < 4096"""
        const val RETAINED = "SELECT 1 FROM ordinary_send_claim_v1 WHERE command_id=?"
        const val COUNT = "SELECT COUNT(*) FROM ordinary_send_claim_v1"
        const val RECOVER = "UPDATE ordinary_send_claim_v1 SET state='UNKNOWN' WHERE state='STARTED'"
        private const val MATCH_STARTED = "command_id=? AND endpoint_digest=? AND owner_digest=? AND payload_digest=? " +
            "AND token_version=? AND created_at=? AND expires_at=? AND state='STARTED'"
        const val STARTED = "SELECT 1 FROM ordinary_send_claim_v1 WHERE " + MATCH_STARTED
        const val FINISH = "UPDATE ordinary_send_claim_v1 SET state=? WHERE " + MATCH_STARTED
    }
}
