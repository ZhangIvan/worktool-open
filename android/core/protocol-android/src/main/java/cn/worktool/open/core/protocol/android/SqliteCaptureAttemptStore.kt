package cn.worktool.open.core.protocol.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Dedicated, metadata-only budget. Losing or restoring the file cannot safely re-authorize old grants. */
class SqliteCaptureAttemptStore(context: Context) {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, "worktool_capture_attempt_v1.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            check(db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() && it.getString(0) == "delete" })
            db.execSQL("PRAGMA synchronous=FULL")
            check(db.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst() && it.getInt(0) == 2 })
        }

        override fun onCreate(db: SQLiteDatabase) = db.execSQL(DDL)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported capture attempt schema")
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported capture attempt schema")

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            fun normalized(ddl: String?) = ddl.orEmpty().trim().replace(Regex("\\s+"), " ")
            val actual = db.rawQuery(
                "SELECT type,name,sql FROM sqlite_master WHERE name<>'android_metadata' " +
                    "UNION ALL SELECT type,name,sql FROM sqlite_temp_master", null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), normalized(cursor.getString(2))))
                }
            }
            check(actual.size == 2 && actual.toSet() == setOf(
                Triple("table", TABLE, normalized(DDL)), Triple("index", "sqlite_autoindex_${TABLE}_1", ""),
            )) { "Incompatible capture attempt schema" }
        }
    }

    private fun <T> writeDatabase(action: (SQLiteDatabase) -> T): T = synchronized(helper) {
        try {
            action(helper.writableDatabase)
        } finally {
            helper.close()
        }
    }

    fun spentGrantIds(): Set<String> = writeDatabase { db ->
        db.rawQuery("SELECT grant_id FROM $TABLE LIMIT ${MAX_RECORDS + 1}", null).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
                check(size <= MAX_RECORDS) { "Capture attempt budget store exceeds capacity" }
            }
        }
    }

    fun claim(grantId: String, subjectDigest: String, expiresAt: Long): Boolean = writeDatabase { db ->
        check(GRANT.matches(grantId) && DIGEST.matches(subjectDigest) && expiresAt > 0)
        db.compileStatement(CLAIM).use { statement ->
            statement.bindString(1, grantId)
            statement.bindString(2, subjectDigest)
            statement.bindLong(3, expiresAt)
            statement.executeInsert() != -1L
        }
    }

    companion object {
        private const val TABLE = "capture_attempt_v1"
        private const val MAX_RECORDS = 4096
        private val GRANT = Regex("[0-9a-f]{32}")
        private val DIGEST = Regex("[0-9a-f]{64}")
        internal const val DDL = """CREATE TABLE capture_attempt_v1 (
            grant_id TEXT PRIMARY KEY NOT NULL CHECK(length(grant_id)=32),
            subject_digest TEXT NOT NULL CHECK(length(subject_digest)=64),
            expires_at INTEGER NOT NULL CHECK(expires_at>0)
        )"""
        internal const val CLAIM = """INSERT OR IGNORE INTO capture_attempt_v1(grant_id,subject_digest,expires_at)
            SELECT ?,?,? WHERE (SELECT count(*) FROM capture_attempt_v1)<4096"""
    }
}
