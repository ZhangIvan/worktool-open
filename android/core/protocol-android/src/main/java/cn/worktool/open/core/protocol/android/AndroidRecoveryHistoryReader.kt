package cn.worktool.open.core.protocol.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import cn.worktool.open.core.protocol.canonical.Jcs
import cn.worktool.open.core.protocol.reliable.*
import kotlinx.serialization.json.*
import java.io.RandomAccessFile
import java.nio.channels.FileLock

/**
 * Dedicated existing-file read-only candidate. Never calls a journal writer,
 * SQLiteOpenHelper, key generator, session, ACK or send. WAL/hot sidecars are
 * explicitly unsupported until real Android no-write acceptance is available.
 * No UI is connected. Android runtime acceptance is NOT_RUN.
 */
class AndroidRecoveryHistoryReader private constructor(
    private val context: Context,
    private val installation: RecoveryInstallationCoordinator.Installed,
    private val partition: PreparedRecoveryPartition,
    private val db: SQLiteDatabase,
    private val lockFile: RandomAccessFile,
    private val lock: FileLock,
    private val protection: ReliablePayloadProtection,
) : AutoCloseable {
    data class Entry(val commandId: String, val storedState: String, val originalTimestamp: Long?,
        val resultReceiptAccepted: Boolean) // Receipt acceptance is NOT recipient delivery.
    class Cursor internal constructor(internal val generation: Long, internal val partitionId: String,
        internal val afterRow: Long)
    data class Page(val generation: Long, val partitionIndex: Int, val partitionCount: Int,
        val matchingCount: Int, val entries: List<Entry>, val next: Cursor?)

    private val scope = ReliableScope(partition.owner.realm, partition.owner.deviceId, partition.owner.pairing, partition.owner.tokenVersion)
    private val identity = Jcs.canonicalize(JsonObject(scope.fields()))
    private val metadata = linkedMapOf<Long, Entry>()
    private var lastRow = 0L
    private var closed = false

    private fun openBody(kind: String, id: String, sealed: ByteArray): JsonObject {
        check(sealed.size in 30..262174)
        return Json.parseToJsonElement(protection.open("$identity|$kind|$id", sealed).toString(Charsets.UTF_8)).jsonObject
    }

    private fun initialize() {
        checkCurrent()
        check(db.isReadOnly && db.version == 1)
        check(db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0).equals("delete", true) })
        check(db.rawQuery("SELECT COUNT(*),MIN(scope),MAX(scope) FROM owner", null).use {
            it.moveToFirst(); it.getLong(0) == 1L && it.getString(1) == identity && it.getString(2) == identity
        }) { "Owner mismatch; no body may be decrypted" }
        check(db.rawQuery("SELECT COUNT(*),COALESCE(SUM(length(body)),0) FROM commands", null).use {
            it.moveToFirst(); it.getLong(0) in 0..4096 && it.getLong(1) in 0..16900000
        }) { "Partition exceeds supported bounds" }
        // Full bounded metadata validation/count, not recent-100 truncation.
        // The shared owner lease excludes the cooperating writer for this reader.
        db.rawQuery("SELECT rowid,id,body,state,result_id FROM commands ORDER BY rowid", null).use { rows ->
            while (rows.moveToNext()) {
                val row = rows.getLong(0); val id = rows.getString(1)
                check(row > lastRow); lastRow = row
                val body = openBody("in", id, rows.getBlob(2))
                check(scope.matches(body) && body["commandId"]?.jsonPrimitive?.content == id)
                val state = rows.getString(3)
                check(state in setOf("ADMITTED", "DEFERRED", "STARTED", "UNKNOWN", "COMPLETED"))
                val resultId = if (rows.isNull(4)) null else rows.getString(4)
                check((state == "COMPLETED") == (resultId != null))
                val type = (body["type"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                    ?: error("Authenticated command type unavailable")
                val timestamp = (body["originalTs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 }
                val epoch = (body["epoch"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                check(epoch != null && epoch >= 0)
                if (type == 203) metadata[row] = Entry(id, state, timestamp, resultId?.let { receiptAccepted(id, it) } ?: false)
            }
        }
        checkCurrent()
    }

    private fun receiptAccepted(commandId: String, resultId: String): Boolean = db.rawQuery(
        "SELECT body,state,proof FROM outgoing WHERE id=? AND command_id=? AND purpose='result'", arrayOf(resultId, commandId)).use { row ->
        check(row.moveToFirst()) { "Completed command missing its result" }
        val event = LogicalEvent(openBody("out", resultId, row.getBlob(0)))
        check(event.id == resultId && event.commandId == commandId && scope.matches(event.body))
        val state = row.getString(1)
        check(state in setOf("PENDING", "WAIT_ACK", "CONFIRMED", "HELD"))
        if (state != "CONFIRMED") return@use false
        check(!row.isNull(2) && event.ackMatches(openBody("ack", resultId, row.getBlob(2))))
        true
    }

    /** Bounded SQL keyset scan. An empty filtered page may still have a next cursor. */
    @Synchronized fun page(cursor: Cursor? = null, limit: Int = 25): Page {
        check(!closed); require(limit in 1..100); checkCurrent()
        val after = cursor?.also {
            require(it.generation == installation.generation && it.partitionId == partition.id)
            require(it.afterRow in 0..lastRow)
        }?.afterRow ?: 0L
        var scanned = after
        val entries = mutableListOf<Entry>()
        db.rawQuery("SELECT rowid FROM commands WHERE rowid>? ORDER BY rowid LIMIT ?", arrayOf(after.toString(), limit.toString())).use { rows ->
            while (rows.moveToNext()) { scanned = rows.getLong(0); metadata[scanned]?.let(entries::add) }
        }
        checkCurrent()
        return Page(installation.generation, installation.record.partitions.indexOf(partition),
            installation.partitionCount, metadata.size, entries.toList(),
            if (scanned < lastRow) Cursor(installation.generation, partition.id, scanned) else null)
    }

    /** Must also be checked before delivering a queued async success OR error. */
    @Synchronized fun isCurrent(): Boolean = !closed && try { checkCurrent(); true } catch (_: Exception) { false }

    private fun checkCurrent() {
        try {
        check(!installation.revoked) { "Installation revoked" }
        check(installation.checkCurrent())
        check(!installation.revoked)
        } catch (_: Exception) { error("Recovery installation changed or unavailable") }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        closeRecoveryResources({ db.close() }, { lock.release() }, { lockFile.close() })
    }

    companion object {
        /** Caller selects a bounded index in the installed list, never a path. */
        fun openCandidate(context: Context, installation: RecoveryInstallationCoordinator.Installed, partitionIndex: Int): AndroidRecoveryHistoryReader {
            check(!installation.revoked)
            val partition = installation.record.partitions.getOrNull(partitionIndex) ?: error("Unknown installed partition")
            val app = context.applicationContext
            val protection = AndroidReliablePayloadProtection.forRecoveryReference(installation.record.keyReference)
            val path = app.getDatabasePath(partition.fileName)
            val ownerPath = app.getDatabasePath("${partition.fileName}.owner")
            check(ownerPath.isFile && ownerPath.canonicalFile == ownerPath.absoluteFile) { "Missing existing owner lease" }
            val file = RandomAccessFile(ownerPath, "r")
            val lock = try { file.channel.tryLock(0, Long.MAX_VALUE, true) ?: error("Partition writer active") }
                catch (e: Exception) {
                    try { closeRecoveryResources(file = { file.close() }) } catch (_: Throwable) { }
                    throw e
                }
            val db = try { RecoverySqliteAccess.openExistingRollbackOnly(path) } catch (e: Exception) {
                try { closeRecoveryResources(lease = { lock.release() }, file = { file.close() }) } catch (_: Throwable) { }
                throw e
            }
            val reader = try { AndroidRecoveryHistoryReader(app, installation, partition, db, file, lock, protection) }
                catch (_: Exception) {
                    try { closeRecoveryResources({ db.close() }, { lock.release() }, { file.close() }) } catch (_: Throwable) { }
                    error("Recovery scope unavailable")
                }
            try { reader.initialize(); return reader } catch (_: Exception) {
                try { reader.close() } finally { error("Recovery partition unavailable; no repair or empty-history inference") }
            }
        }

    }
}
