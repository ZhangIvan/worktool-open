package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import cn.worktool.open.core.protocol.DeviceCredentials
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Actual Android adapter source, candidate only. Platform acceptance NOT_RUN. */
object AndroidRecoveryInstallation {
    fun openCandidate(context: Context): RecoveryInstallationCoordinator =
        RecoveryInstallationCoordinator(Port(context.applicationContext))

    private class Port(private val context: Context) : RecoveryInstallationPort {
        private val manifest = context.getDatabasePath("worktool_recovery_installation_v1.db")
        // Presence marker survives an interrupted first install. Missing/corrupt
        // existing storage must never silently become generation zero on restart.
        private val presence = context.getDatabasePath("worktool_recovery_installation_v1.db.present")
        private fun protection() = AndroidReliablePayloadProtection.forExistingCredentialKey()

        override fun load(): RecoveryInstallationRecord? = try {
            val key = protection()
            if (recoveryManifestIsNew(manifest, presence)) null else {
                RecoverySqliteAccess.openExistingRollbackOnly(manifest).use { db ->
                    verifyExisting(db)
                    read(db, key) ?: error("Existing installation lacks committed record")
                }
            }
        } catch (_: Exception) { error("Recovery installation unavailable; no repair") }

        override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
            val key = protection()
            val partition = PreparedRecoveryPartition(UUID.randomUUID().toString().replace("-", ""), owner)
            val file = context.getDatabasePath(partition.fileName)
            val directory = file.parentFile ?: error("Private database directory unavailable")
            check(directory.isDirectory || directory.mkdirs())
            check(file.createNewFile()) { "Partition locator occupied" }
            // This is a NEW unreferenced partition, never historical recovery.
            SqliteReliableJournal.openPrepared(context, partition, key).close()
            syncFileAndDirectory(file)
            return partition // Failed preparation leaves an invisible orphan, not a binding.
        }

        override fun commit(expectedGeneration: Long, record: RecoveryInstallationRecord): RecoveryCommit {
            return try {
                val key = protection()
                RecoveryRecordCodec.validate(record)
                val creating = recoveryManifestIsNew(manifest, presence)
                if (creating) {
                    check(expectedGeneration == 0L)
                    val directory = manifest.parentFile ?: error("Private database directory unavailable")
                    check(directory.isDirectory || directory.mkdirs())
                    // Exclusively claim first creation BEFORE touching the DB. A
                    // crash/failed create leaves a hold marker, never auto-repair.
                    check(presence.createNewFile()) { "First installation already claimed" }
                    syncFileAndDirectory(presence)
                    check(manifest.createNewFile()) { "Manifest locator occupied" }
                } else {
                    check(presence.isFile && presence.canonicalFile == presence.absoluteFile)
                }
                val db = if (creating) RecoverySqliteAccess.openReservedNew(manifest)
                    else RecoverySqliteAccess.openExistingRollbackOnly(manifest, writable = true)
                var outcome = RecoveryCommit.CONFLICT
                db.use {
                    if (creating) {
                        // Mode selection is allowed ONLY for this newly reserved
                        // empty DB, never to checkpoint/migrate an existing one.
                        check(db.rawQuery("PRAGMA journal_mode=DELETE", null).use { c -> c.moveToFirst(); c.getString(0).equals("delete", true) })
                    } else verifyExisting(db)
                    db.execSQL("PRAGMA synchronous=FULL")
                    check(db.rawQuery("PRAGMA synchronous", null).use { c -> c.moveToFirst(); c.getInt(0) == 2 })
                    db.beginTransaction()
                    try {
                        if (creating) {
                            db.execSQL("CREATE TABLE installation(id INTEGER PRIMARY KEY CHECK(id=1),generation INTEGER NOT NULL CHECK(generation>0),body BLOB NOT NULL,key_ref TEXT NOT NULL CHECK(key_ref='credential-key-v1'))")
                            db.version = 1
                        }
                        val prior = read(db, key)
                        if (!creating) check(prior != null) { "Existing installation has no committed record" }
                        if ((prior?.generation ?: 0L) == expectedGeneration && record.generation == expectedGeneration + 1) {
                            val sealed = key.seal("wt.recovery.installation.v1|${record.generation}", RecoveryRecordCodec.encode(record))
                            db.insertWithOnConflict("installation", null, ContentValues().apply {
                                put("id", 1); put("generation", record.generation); put("body", sealed)
                                put("key_ref", "credential-key-v1")
                            }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
                            db.setTransactionSuccessful()
                            outcome = RecoveryCommit.COMMITTED
                        }
                    } finally { db.endTransaction() }
                }
                if (creating && outcome == RecoveryCommit.COMMITTED) syncFileAndDirectory(manifest)
                outcome
            } catch (_: Exception) { RecoveryCommit.UNKNOWN }
        }

        private fun verifyExisting(db: SQLiteDatabase) {
            check(db.version == 1)
            check(db.rawQuery("PRAGMA journal_mode", null).use { c -> c.moveToFirst(); c.getString(0).equals("delete", true) })
        }
        private fun read(db: SQLiteDatabase, key: ReliablePayloadProtection): RecoveryInstallationRecord? =
            db.rawQuery("SELECT generation,body,key_ref FROM installation WHERE id=1", null).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val generation = cursor.getLong(0)
                check(generation > 0 && cursor.getString(2) == "credential-key-v1")
                val blob = cursor.getBlob(1); check(blob.size in 30..2097152)
                val record = RecoveryRecordCodec.decode(key.open("wt.recovery.installation.v1|$generation", blob))
                check(record.generation == generation)
                record
            }
        private fun syncFileAndDirectory(file: File) {
            RandomAccessFile(file, "rw").use { it.fd.sync() }
            val directory = file.parentFile ?: error("Private directory unavailable")
            val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
            try { check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)); Os.fsync(fd) } finally { Os.close(fd) }
        }
    }
}

internal object RecoveryRecordCodec {
    private fun owner(o: RecoveryOwner) = buildJsonObject {
        put("origin", o.origin); put("realm", o.realm); put("deviceId", o.deviceId)
        put("pairing", o.pairing); put("tokenVersion", o.tokenVersion)
    }
    private fun parseOwner(o: JsonObject) = RecoveryOwner(o.getValue("origin").jsonPrimitive.content,
        o.getValue("realm").jsonPrimitive.content, o.getValue("deviceId").jsonPrimitive.content,
        o.getValue("pairing").jsonPrimitive.content, o.getValue("tokenVersion").jsonPrimitive.int)
    fun validate(r: RecoveryInstallationRecord) {
        require(r.keyReference == "credential-key-v1" || r.keyReference.matches(Regex("worktool[.]recovery[.]v2[.][0-9a-f]{32}")))
        require(r.generation > 0 && r.owner.deviceId == r.credentials.deviceId && r.owner.tokenVersion == r.credentials.tokenVersion)
        require(r.partitions.size in 1..4096 && r.partitions.map { it.id }.toSet().size == r.partitions.size)
        require(r.partitions.last().owner == r.owner)
        require(r.owner.realm.matches(Regex("[0-9a-f]{64}")) && r.owner.pairing.matches(Regex("[0-9a-f]{64}")))
        require(r.owner.origin.startsWith("https://") && r.owner.deviceId.matches(Regex("[A-Za-z0-9._-]{8,64}")))
        require(r.partitions.withIndex().all { (i, p) -> p.owner.samePair(r.owner) && p.owner.tokenVersion == i + 1 })
    }
    fun encode(r: RecoveryInstallationRecord): ByteArray {
        validate(r)
        return buildJsonObject {
            put("format", 1); put("generation", r.generation); put("owner", owner(r.owner))
            put("keyReference", r.keyReference)
            put("credentials", buildJsonObject {
                val c = r.credentials
                put("deviceId", c.deviceId); put("deviceTokenHex", c.deviceTokenHex); put("tokenVersion", c.tokenVersion)
                c.sessionId?.let { put("sessionId", it) }; c.serverX25519PublicKeyHex?.let { put("serverKey", it) }
                c.rotationIntervalDays?.let { put("rotationDays", it) }; put("heartbeat", c.heartbeatIntervalSeconds)
                put("timeout", c.sessionTimeoutSeconds); c.wsPath?.let { put("wsPath", it) }
                c.pairedSigningPublicKeyHex?.let { put("pairedSigningPublicKey", it) }
            })
            put("partitions", JsonArray(r.partitions.map { p -> buildJsonObject { put("id", p.id); put("owner", owner(p.owner)) } }))
        }.toString().toByteArray(Charsets.UTF_8)
    }
    fun decode(bytes: ByteArray): RecoveryInstallationRecord {
        val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        require(o.getValue("format").jsonPrimitive.int == 1)
        val c = o.getValue("credentials").jsonObject
        val record = RecoveryInstallationRecord(o.getValue("generation").jsonPrimitive.long,
            DeviceCredentials(c.getValue("deviceId").jsonPrimitive.content, c.getValue("deviceTokenHex").jsonPrimitive.content,
                c.getValue("tokenVersion").jsonPrimitive.int, c["sessionId"]?.jsonPrimitive?.content,
                c["serverKey"]?.jsonPrimitive?.content, c["rotationDays"]?.jsonPrimitive?.int,
                c.getValue("heartbeat").jsonPrimitive.int, c.getValue("timeout").jsonPrimitive.int, c["wsPath"]?.jsonPrimitive?.content, c["pairedSigningPublicKey"]?.jsonPrimitive?.content),
            parseOwner(o.getValue("owner").jsonObject), o.getValue("partitions").jsonArray.map { item ->
                val p = item.jsonObject
                PreparedRecoveryPartition(p.getValue("id").jsonPrimitive.content, parseOwner(p.getValue("owner").jsonObject))
            }, o["keyReference"]?.jsonPrimitive?.content ?: "credential-key-v1")
        validate(record)
        return record
    }
}
