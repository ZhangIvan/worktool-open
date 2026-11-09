package cn.worktool.open.core.protocol.android

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.RandomAccessFile

internal class RecoveryCorruptionFailure : IllegalStateException("Recovery database corruption; repair prohibited")

/** Never calls Android's destructive default handler or any database method. */
internal object RecoveryCorruptionHandler : DatabaseErrorHandler {
    override fun onCorruption(dbObj: SQLiteDatabase?) { throw RecoveryCorruptionFailure() }
}

internal object RecoverySqliteAccess {
    /** Existing files ONLY. Header/sidecar checks precede Android SQLite opening. */
    fun openExistingRollbackOnly(path: File, writable: Boolean = false): SQLiteDatabase {
        validateRecoveryRollbackFile(path)
        val flags = if (writable) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.OPEN_READONLY
        return SQLiteDatabase.openDatabase(path.absolutePath, null,
            flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS, RecoveryCorruptionHandler)
    }

    /** Called only after the authorized installation exclusively reserved a NEW empty file. */
    fun openReservedNew(path: File): SQLiteDatabase {
        check(path.isFile && path.length() == 0L && path.canonicalFile == path.absoluteFile)
        return SQLiteDatabase.openDatabase(path.absolutePath, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            RecoveryCorruptionHandler)
    }
}

/** File-only pre-open guard; tests do NOT imply Android SQLite no-write acceptance. */
internal fun validateRecoveryRollbackFile(path: File) {
    check(path.isFile && path.canonicalFile == path.absoluteFile) { "Existing exact database required" }
    for (suffix in listOf("-wal", "-shm", "-journal")) check(!File(path.path + suffix).exists()) { "SQLite sidecar unsupported" }
    RandomAccessFile(path, "r").use { file ->
        check(file.length() >= 100)
        val header = ByteArray(20); file.readFully(header)
        check(header.copyOfRange(0, 16).contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)))
        check(header[18] == 1.toByte() && header[19] == 1.toByte()) { "WAL mode unsupported" }
    }
}

/** A partially missing installation is a hold, never an empty generation. */
internal fun recoveryManifestIsNew(manifest: File, presence: File): Boolean {
    if (!manifest.exists() && !presence.exists()) return true
    check(manifest.isFile && presence.isFile && manifest.canonicalFile == manifest.absoluteFile &&
        presence.canonicalFile == presence.absoluteFile) { "Existing installation is incomplete" }
    return false
}

/** Production cleanup shared by reader and preparer, also directly fault-tested. */
internal fun closeRecoveryResources(database: (() -> Unit)? = null, lease: (() -> Unit)? = null,
    file: (() -> Unit)? = null) {
    var failed = false
    fun attempt(action: (() -> Unit)?) { try { action?.invoke() } catch (_: Throwable) { failed = true } }
    try { attempt(database) } finally { try { attempt(lease) } finally { attempt(file) } }
    if (failed) error("Recovery resource release failed") // Do not expose database content in causes.
}
