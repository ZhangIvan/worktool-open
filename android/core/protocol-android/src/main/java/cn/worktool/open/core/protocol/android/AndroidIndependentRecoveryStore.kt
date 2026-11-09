package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Compile-only platform adapter. No enabled production caller is shipped. */
object AndroidControlledRecoveryInstallation {
    fun create(context: Context, enabled: Boolean = false): ControlledRecoveryInstallation =
        ControlledRecoveryInstallation(AndroidIndependentRecoveryStore(context.applicationContext),
            HttpsIndependentRecoveryTransport(), enabled)
}

/** ONE independent domain per app sandbox. Existing v1 stores are neither inspected nor imported. */
internal class AndroidIndependentRecoveryStore(private val context: Context) : IndependentRecoveryStore {
    private val manifest by lazy { context.getDatabasePath("worktool_recovery_installation_v2.db") }
    private val presence by lazy { context.getDatabasePath("worktool_recovery_installation_v2.db.present") }
    override fun read(): IndependentRecoveryState? {
        if (recoveryManifestIsNew(manifest, presence)) return null
        return RecoverySqliteAccess.openExistingRollbackOnly(manifest).use { db -> readRow(db) }
    }
    override fun create(origin: String): IndependentRecoveryState {
        check(recoveryManifestIsNew(manifest, presence))
        val directory = requireNotNull(manifest.parentFile)
        check(directory.isDirectory || directory.mkdirs())
        // Atomic exclusive file creation is shared by processes. Durable before allocating ANY alias.
        check(presence.createNewFile())
        sync(presence)
        check(manifest.createNewFile())
        sync(manifest)
        val id = UUID.randomUUID().toString().replace("-", "")
        val reference = "worktool.recovery.v2.$id"
        val protection = AndroidReliablePayloadProtection.createRecoveryReference(reference)
        val signing = Ed25519Keys.resolve()
        val state = IndependentRecoveryState(id, 1, origin, requireNotNull(signing.fallbackSeedHex),
            signing.publicHex, IndependentPhase.NEW).also { it.validate() }
        RecoverySqliteAccess.openReservedNew(manifest).use { db ->
            check(db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst(); it.getString(0).equals("delete", true) })
            durability(db)
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE independent_installation(id INTEGER PRIMARY KEY CHECK(id=1),domain TEXT NOT NULL,revision INTEGER NOT NULL,body BLOB NOT NULL)")
                db.version = 2
                writeRow(db, state, protection)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        sync(manifest)
        check(read() == state)
        return state
    }
    override fun compareAndSet(expected: IndependentRecoveryState, next: IndependentRecoveryState): Boolean {
        expected.validate(); next.validate()
        require(next.id == expected.id && next.origin == expected.origin && next.seed == expected.seed &&
            next.publicKey == expected.publicKey && next.revision == Math.addExact(expected.revision, 1))
        check(!recoveryManifestIsNew(manifest, presence))
        return RecoverySqliteAccess.openExistingRollbackOnly(manifest, writable = true).use { db ->
            durability(db)
            db.beginTransaction() // SQLite exclusive write transaction, including cross-process callers.
            try {
                if (readRow(db) != expected) return@use false
                writeRow(db, next, AndroidReliablePayloadProtection.forRecoveryReference(next.keyReference))
                db.setTransactionSuccessful()
                true
            } finally { db.endTransaction() }
        }
    }
    override fun prepare(state: IndependentRecoveryState, owner: RecoveryOwner): PreparedRecoveryPartition {
        check(read() == state && state.phase == IndependentPhase.PENDING)
        val partition = PreparedRecoveryPartition(UUID.randomUUID().toString().replace("-", ""), owner)
        val file = context.getDatabasePath(partition.fileName)
        check(file.createNewFile())
        SqliteReliableJournal.openPrepared(context, partition,
            AndroidReliablePayloadProtection.forRecoveryReference(state.keyReference)).close()
        sync(file)
        return partition
    }
    private fun readRow(db: SQLiteDatabase): IndependentRecoveryState {
        check(db.version == 2)
        check(db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0).equals("delete", true) })
        return db.rawQuery("SELECT domain,revision,body FROM independent_installation WHERE id=1", null).use { row ->
            check(row.moveToFirst())
            val id = row.getString(0); val revision = row.getLong(1)
            require(id.matches(Regex("[0-9a-f]{32}")) && revision > 0)
            val body = row.getBlob(2); check(body.size in 30..2097152)
            val key = AndroidReliablePayloadProtection.forRecoveryReference("worktool.recovery.v2.$id")
            IndependentRecoveryCodec.decode(key.open("wt.recovery.v2|$id|$revision", body)).also {
                check(it.id == id && it.revision == revision)
            }
        }
    }
    private fun writeRow(db: SQLiteDatabase, state: IndependentRecoveryState, key: ReliablePayloadProtection) {
        val body = key.seal("wt.recovery.v2|${state.id}|${state.revision}", IndependentRecoveryCodec.encode(state))
        check(db.insertWithOnConflict("independent_installation", null, ContentValues().apply {
            put("id", 1); put("domain", state.id); put("revision", state.revision); put("body", body)
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }
    private fun durability(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
        check(db.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst(); it.getInt(0) == 2 })
    }
    private fun sync(file: File) {
        RandomAccessFile(file, "rw").use { it.fd.sync() }
        val fd = Os.open(requireNotNull(file.parentFile).absolutePath, OsConstants.O_RDONLY, 0)
        try { check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)); Os.fsync(fd) } finally { Os.close(fd) }
    }
}

internal object IndependentRecoveryCodec {
    fun encode(s: IndependentRecoveryState): ByteArray {
        s.validate()
        return buildJsonObject {
            put("format", 2); put("id", s.id); put("revision", s.revision); put("origin", s.origin)
            put("seed", s.seed); put("publicKey", s.publicKey); put("phase", s.phase.name)
            s.operation?.let { put("operation", it) }
            s.record?.let { put("record", Json.parseToJsonElement(RecoveryRecordCodec.encode(it).toString(Charsets.UTF_8))) }
        }.toString().toByteArray(Charsets.UTF_8)
    }
    fun decode(bytes: ByteArray): IndependentRecoveryState {
        val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        check(o.getValue("format").jsonPrimitive.int == 2)
        return IndependentRecoveryState(o.getValue("id").jsonPrimitive.content, o.getValue("revision").jsonPrimitive.long,
            o.getValue("origin").jsonPrimitive.content, o.getValue("seed").jsonPrimitive.content,
            o.getValue("publicKey").jsonPrimitive.content, IndependentPhase.valueOf(o.getValue("phase").jsonPrimitive.content),
            o["operation"]?.jsonPrimitive?.content, o["record"]?.let { RecoveryRecordCodec.decode(it.toString().toByteArray(Charsets.UTF_8)) })
            .also { it.validate() }
    }
}
