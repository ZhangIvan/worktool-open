package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** A single authenticated pointer. Legacy sealed rows can be compared for CAS but cannot open a journal. */
internal class ReliableIdentityStore(
    private val rows: OwnerRowAccess,
    private val protection: ReliablePayloadProtection,
    private val preparer: ReliablePartitionPreparer,
) {
    fun current(): ReliableOwnerSnapshot? =
        rows.readOwnerRow()?.let(::openOwner)?.takeIf { it.origin != null }

    /** Called under the current credential commit authority. A new partition precedes pointer publication. */
    fun install(
        grant: RecoveryBindingGrant,
        endpoint: String,
        credentials: DeviceCredentials,
        previous: DeviceCredentials? = null,
        current: () -> Boolean = { true },
    ): ReliableOwnerSnapshot {
        check(current() && grant.deviceId == credentials.deviceId && grant.tokenVersion == credentials.tokenVersion)
        check(grant.previousTokenVersion == (previous?.tokenVersion ?: 0))
        check(previous == null || (previous.deviceId == credentials.deviceId &&
            previous.pairedSigningPublicKeyHex == credentials.pairedSigningPublicKeyHex))
        val origin = recoveryEndpoint(endpoint)
        val digest = recoveryCredentialDigest(origin, credentials)
        val priorRow = rows.readOwnerRow()
        val prior = priorRow?.let(::openOwner)
        val sameLane = prior != null && prior.deviceId == grant.deviceId && prior.realm == grant.realm &&
            prior.pairingIncarnation == grant.pairingIncarnation
        if (sameLane && prior != null && prior.tokenVersion == grant.tokenVersion &&
            prior.origin == origin && prior.credentialDigest == digest) {
            check(current())
            return prior // Exact repeat; do not allocate a partition or rewrite the pointer.
        }
        if (previous == null) {
            check(!sameLane) { "Reliable pairing incarnation did not change" }
        } else {
            check(sameLane && prior != null && prior.tokenVersion <= previous.tokenVersion &&
                (prior.origin == null || prior.origin == origin)) { "Reliable renewal lineage mismatch" }
            if (prior.origin != null && prior.tokenVersion == previous.tokenVersion) {
                check(prior.credentialDigest == recoveryCredentialDigest(origin, previous)) {
                    "Previous reliable credential mismatch"
                }
            }
        }
        check(current())
        val owner = RecoveryOwner(BINDING_ORIGIN, grant.realm, grant.deviceId, grant.pairingIncarnation, grant.tokenVersion)
        val partition = preparer.prepare(owner)
        check(partition.owner == owner)
        val next = ReliableOwnerSnapshot(grant.deviceId, grant.realm, grant.pairingIncarnation,
            grant.tokenVersion, partition.id, origin, digest)
        val replacement = OwnerRow(grant.deviceId, protection.seal(aadFor(grant.deviceId), encodeBody(next)))
        rows.replaceOwnerRow(priorRow, replacement, current)
        check(current() && rows.readOwnerRow()?.sameContent(replacement) == true && openOwner(replacement) == next) {
            "Reliable identity pointer unconfirmed"
        }
        return next
    }

    private fun openOwner(row: OwnerRow): ReliableOwnerSnapshot {
        check(DEVICE.matches(row.deviceId))
        return decodeBody(protection.open(aadFor(row.deviceId), row.sealedBody)).also {
            check(it.deviceId == row.deviceId)
        }
    }

    companion object {
        internal const val DATABASE_NAME = "worktool_reliable_identity_v1.db"
        internal const val BINDING_ORIGIN = "paired-recovery-binding"
        private val DEVICE = Regex("[A-Za-z0-9._-]{8,64}")
        private val HEX64 = Regex("[0-9a-f]{64}")
        private val BASE_FIELDS = setOf("deviceId", "realm", "pairingIncarnation", "tokenVersion", "partitionId")
        private val V2_FIELDS = BASE_FIELDS + setOf("version", "origin", "credentialDigest")

        // Keep legacy AAD solely to authenticate and compare the old row before replacement.
        internal fun aadFor(deviceId: String) = "worktool.reliable.identity.v1|$deviceId"

        internal fun encodeBody(owner: ReliableOwnerSnapshot): ByteArray = buildJsonObject {
            put("version", 2)
            put("deviceId", owner.deviceId); put("realm", owner.realm)
            put("pairingIncarnation", owner.pairingIncarnation)
            put("tokenVersion", owner.tokenVersion); put("partitionId", owner.partitionId)
            put("origin", requireNotNull(owner.origin))
            put("credentialDigest", requireNotNull(owner.credentialDigest))
        }.toString().toByteArray(Charsets.UTF_8)

        internal fun decodeBody(bytes: ByteArray): ReliableOwnerSnapshot {
            check(bytes.size <= 4096)
            val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            val legacy = o.keys == BASE_FIELDS
            check(legacy || (o.keys == V2_FIELDS &&
                o.getValue("version").jsonPrimitive.let { !it.isString && it.int == 2 })) {
                "Unsupported reliable identity record"
            }
            fun text(key: String) = o.getValue(key).jsonPrimitive.also { check(it.isString) }.content
            val snapshot = ReliableOwnerSnapshot(
                deviceId = text("deviceId"), realm = text("realm"),
                pairingIncarnation = text("pairingIncarnation"),
                tokenVersion = o.getValue("tokenVersion").jsonPrimitive.also { check(!it.isString) }.int,
                partitionId = text("partitionId"),
                origin = if (legacy) null else text("origin"),
                credentialDigest = if (legacy) null else text("credentialDigest"),
            )
            check(DEVICE.matches(snapshot.deviceId) && HEX64.matches(snapshot.realm) &&
                HEX64.matches(snapshot.pairingIncarnation) && snapshot.tokenVersion > 0 &&
                snapshot.partitionId.matches(Regex("[0-9a-f]{32}")))
            check(legacy || (snapshot.origin == recoveryEndpoint(requireNotNull(snapshot.origin)) &&
                HEX64.matches(requireNotNull(snapshot.credentialDigest))))
            return snapshot
        }

        fun android(context: Context): ReliableIdentityStore {
            val app = context.applicationContext
            return ReliableIdentityStore(SqliteOwnerRowAccess(app),
                AndroidReliablePayloadProtection.forExistingCredentialKey(), FileReliablePartitionPreparer(app))
        }
    }
}

/** Origin includes any configured application prefix so different gateway paths cannot share authority. */
private fun recoveryEndpoint(endpoint: String): String {
    val uri = URI(endpoint)
    val scheme = when (uri.scheme?.lowercase(Locale.ROOT)) {
        "wss", "https" -> "https"
        "ws", "http" -> "http"
        else -> error("Unsupported reliable endpoint scheme")
    }
    check(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
    val host = requireNotNull(uri.host).lowercase(Locale.ROOT)
    val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
    check(port in 1..65535)
    return "$scheme://$host:$port${uri.rawPath.orEmpty().trimEnd('/')}"
}

private fun recoveryCredentialDigest(origin: String, credentials: DeviceCredentials): String {
    val token = credentials.deviceTokenHex
    val signing = credentials.pairedSigningPublicKeyHex
    val hex = Regex("[0-9a-f]{64}")
    check(hex.matches(token) && signing != null && hex.matches(signing))
    val bytes = ("worktool.reliable.credential.v2\n$origin\n${credentials.deviceId}\n" +
        "${credentials.tokenVersion}\n$signing\n$token").toByteArray(Charsets.UTF_8)
    return Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
}

internal data class ReliableOwnerSnapshot(
    val deviceId: String,
    val realm: String,
    val pairingIncarnation: String,
    val tokenVersion: Int,
    val partitionId: String,
    val origin: String?,
    val credentialDigest: String?,
) {
    fun binds(endpoint: String, credentials: DeviceCredentials): Boolean =
        origin != null && deviceId == credentials.deviceId && tokenVersion == credentials.tokenVersion &&
            origin == recoveryEndpoint(endpoint) && credentialDigest == recoveryCredentialDigest(origin, credentials)

    val partition: PreparedRecoveryPartition
        get() = PreparedRecoveryPartition(partitionId,
            RecoveryOwner(ReliableIdentityStore.BINDING_ORIGIN, realm, deviceId, pairingIncarnation, tokenVersion))
}

internal interface OwnerRowAccess {
    fun readOwnerRow(): OwnerRow?
    fun replaceOwnerRow(expected: OwnerRow?, replacement: OwnerRow, current: () -> Boolean)
}

internal data class OwnerRow(val deviceId: String, val sealedBody: ByteArray) {
    fun sameContent(other: OwnerRow) = deviceId == other.deviceId && sealedBody.contentEquals(other.sealedBody)
}

internal interface ReliablePartitionPreparer {
    fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition
}

private class SqliteOwnerRowAccess(private val context: Context) : OwnerRowAccess {
    private val dbFile: File get() = context.getDatabasePath(ReliableIdentityStore.DATABASE_NAME)

    override fun readOwnerRow(): OwnerRow? {
        val file = dbFile
        if (!file.exists()) return null
        return RecoverySqliteAccess.openExistingRollbackOnly(file).use { db ->
            checkOwnerSchema(db)
            readRow(db)
        }
    }

    override fun replaceOwnerRow(expected: OwnerRow?, replacement: OwnerRow, current: () -> Boolean) {
        val file = dbFile
        check(current())
        val db = if (expected != null) {
            RecoverySqliteAccess.openExistingRollbackOnly(file, writable = true)
        } else {
            check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
            check(file.createNewFile()) { "Reliable identity database creation conflicted" }
            syncFileAndDirectory(file)
            RecoverySqliteAccess.openReservedNew(file)
        }
        db.use {
            it.execSQL("PRAGMA synchronous=FULL")
            check(it.rawQuery("PRAGMA synchronous", null).use { row -> row.moveToFirst() && row.getInt(0) == 2 })
            it.beginTransaction()
            try {
                if (expected == null) {
                    it.execSQL(OWNER_DDL)
                    checkOwnerSchema(it)
                    check(it.insertOrThrow("owner", null, ContentValues().apply {
                        put("id", 1); put("deviceId", replacement.deviceId); put("body", replacement.sealedBody)
                    }) == 1L)
                } else {
                    checkOwnerSchema(it)
                    check(readRow(it).sameContent(expected)) { "Reliable identity pointer changed" }
                    it.compileStatement(OWNER_CAS).use { statement ->
                        statement.bindString(1, replacement.deviceId)
                        statement.bindBlob(2, replacement.sealedBody)
                        statement.bindString(3, expected.deviceId)
                        statement.bindBlob(4, expected.sealedBody)
                        check(statement.executeUpdateDelete() == 1) { "Reliable identity pointer changed" }
                    }
                }
                check(current() && readRow(it).sameContent(replacement))
                it.setTransactionSuccessful()
            } finally {
                it.endTransaction()
            }
        }
        syncFileAndDirectory(file)
    }

    private fun readRow(db: SQLiteDatabase): OwnerRow =
        db.rawQuery("SELECT id,deviceId,body FROM owner", null).use {
            check(it.count == 1 && it.moveToFirst() && it.getInt(0) == 1)
            val body = it.getBlob(2)
            check(body.size in 1..8192)
            OwnerRow(it.getString(1), body)
        }

    private fun checkOwnerSchema(db: SQLiteDatabase) {
        db.rawQuery("SELECT type,name,sql FROM sqlite_master UNION ALL SELECT type,name,sql FROM sqlite_temp_master", null).use {
            check(it.count == 1 && it.moveToFirst() && it.getString(0) == "table" &&
                it.getString(1) == "owner" && it.getString(2) == OWNER_DDL) {
                "Incompatible reliable identity database schema"
            }
        }
    }

    companion object {
        internal const val OWNER_DDL = "CREATE TABLE owner(id INTEGER PRIMARY KEY CHECK(id=1),deviceId TEXT NOT NULL,body BLOB NOT NULL)"
        internal const val OWNER_CAS = "UPDATE owner SET deviceId=?,body=? WHERE id=1 AND deviceId=? AND body=?"
    }
}

private fun syncFileAndDirectory(file: File) {
    RandomAccessFile(file, "rw").use { it.fd.sync() }
    val fd = Os.open(requireNotNull(file.parentFile).absolutePath, OsConstants.O_RDONLY, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}

private class FileReliablePartitionPreparer(private val context: Context) : ReliablePartitionPreparer {
    override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
        val partition = PreparedRecoveryPartition(UUID.randomUUID().toString().replace("-", ""), owner)
        val file = context.getDatabasePath(partition.fileName)
        check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        check(file.createNewFile())
        SqliteReliableJournal.openPrepared(context, partition,
            AndroidReliablePayloadProtection.forExistingCredentialKey()).close()
        syncFileAndDirectory(file)
        return partition
    }
}
