package cn.worktool.open.core.protocol.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/**
 * 受控可靠面身份库（Wave11 RELIABLE-PLANE-DESIGN §3.1，Wave11 rebased）。
 *
 * 单 SQLite `worktool_reliable_identity_v1.db`，owner 表单行 = 当前身份指针：
 * 明文列 deviceId（供 AAD 绑定）+ 密封列 body（realm/pairingIncarnation/tokenVersion/
 * partitionId，[ReliablePayloadProtection] AES-GCM 密封，AAD=
 * `worktool.reliable.identity.v1|<deviceId>`）。保护密钥 = [AndroidReliablePayloadProtection.forExistingCredentialKey]
 * （wt_protocol_credential_key，配对已建，不新建密钥；缺钥=错误非重置）。
 *
 * 写入唯一入口 [install]（配对/换发断言）：新 tokenVersion ⇒ 先经 [ReliablePartitionPreparer]
 * 建新分区（PreparedRecoveryPartition 机制：文件 createNewFile + openPrepared + close +
 * 目录 fsync，照 AndroidIndependentRecoveryStore.prepare 形态）再单事务换指针行；
 * 旧分区文件保留不删（历史不删）。缺库/半库/解密失败 ⇒ error 或 null（不修复不重置）。
 */
internal class ReliableIdentityStore internal constructor(
    private val rows: OwnerRowAccess,
    private val protection: ReliablePayloadProtection,
    private val preparer: ReliablePartitionPreparer,
) {

    /** 当前身份快照；库/行不存在 ⇒ null；半库/篡改/解密失败 ⇒ error。 */
    fun current(): ReliableOwnerSnapshot? {
        val row = rows.readOwnerRow() ?: return null
        return openOwner(row)
    }

    /**
     * 配对/换发断言安装（唯一写入口；调用方须已在凭据提交锁内）。
     * 初装/重配对仅接受 tokenVersion=1；续约要求同 deviceId+realm+incarnation 且
     * tokenVersion 严格 +1。失败 ⇒ error（不产生半份状态：分区建好但指针未换=幂等重试安全）。
     */
    fun install(grant: RecoveryBindingGrant): ReliableOwnerSnapshot {
        val prior = current()
        if (prior == null) {
            check(grant.tokenVersion == 1) { "初装仅接受 tokenVersion=1 的配对断言" }
        } else if (prior.deviceId == grant.deviceId && prior.realm == grant.realm &&
            prior.pairingIncarnation == grant.pairingIncarnation
        ) {
            check(grant.tokenVersion == prior.tokenVersion + 1) { "续约 tokenVersion 必须严格 +1" }
        } else {
            // 重配对：新身份链（incarnation/realm/deviceId 任一变化），从 1 重新起算。
            check(grant.tokenVersion == 1) { "重配对身份必须 tokenVersion=1" }
        }
        val partition = preparer.prepare(
            RecoveryOwner(BINDING_ORIGIN, grant.realm, grant.deviceId, grant.pairingIncarnation, grant.tokenVersion))
        check(partition.owner.realm == grant.realm && partition.owner.deviceId == grant.deviceId &&
            partition.owner.pairing == grant.pairingIncarnation && partition.owner.tokenVersion == grant.tokenVersion)
        val next = ReliableOwnerSnapshot(grant.deviceId, grant.realm, grant.pairingIncarnation, grant.tokenVersion, partition.id)
        rows.writeOwnerRow(grant.deviceId, protection.seal(aadFor(grant.deviceId), encodeBody(next)))
        val readBack = current()
        check(readBack == next) { "身份指针写入未确认" }
        return readBack
    }

    private fun openOwner(row: OwnerRow): ReliableOwnerSnapshot {
        val deviceId = row.deviceId
        check(deviceId.matches(Regex("[A-Za-z0-9._-]{8,64}"))) { "身份行 deviceId 形状非法" }
        // Tamper/half-state fails here (AAD 绑定 deviceId + 密封体校验)；不修复不重置。
        val body = protection.open(aadFor(deviceId), row.sealedBody)
        return decodeBody(body).also {
            check(it.deviceId == deviceId) { "身份行 deviceId 与密封体不一致" }
        }
    }

    companion object {
        internal const val DATABASE_NAME = "worktool_reliable_identity_v1.db"
        internal const val BINDING_ORIGIN = "paired-recovery-binding"

        internal fun aadFor(deviceId: String) = "worktool.reliable.identity.v1|$deviceId"

        internal fun encodeBody(owner: ReliableOwnerSnapshot): ByteArray = buildJsonObject {
            put("deviceId", owner.deviceId); put("realm", owner.realm)
            put("pairingIncarnation", owner.pairingIncarnation)
            put("tokenVersion", owner.tokenVersion); put("partitionId", owner.partitionId)
        }.toString().toByteArray(Charsets.UTF_8)

        internal fun decodeBody(bytes: ByteArray): ReliableOwnerSnapshot {
            val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            check(o.keys == setOf("deviceId", "realm", "pairingIncarnation", "tokenVersion", "partitionId")) {
                "身份密封体字段集不精确"
            }
            val snapshot = ReliableOwnerSnapshot(
                deviceId = o.getValue("deviceId").jsonPrimitive.content,
                realm = o.getValue("realm").jsonPrimitive.content,
                pairingIncarnation = o.getValue("pairingIncarnation").jsonPrimitive.content,
                tokenVersion = o.getValue("tokenVersion").jsonPrimitive.int,
                partitionId = o.getValue("partitionId").jsonPrimitive.content,
            )
            check(snapshot.partitionId.matches(Regex("[0-9a-f]{32}")) && snapshot.realm.matches(Regex("[0-9a-f]{64}")) &&
                snapshot.pairingIncarnation.matches(Regex("[0-9a-f]{64}")) &&
                snapshot.deviceId.matches(Regex("[A-Za-z0-9._-]{8,64}")) && snapshot.tokenVersion >= 1) {
                "身份密封体形状非法"
            }
            return snapshot
        }

        /** Android 落地装配：真实 SQLite 指针行 + 凭据密钥密封 + 分区文件准备器。 */
        fun android(context: Context): ReliableIdentityStore {
            val app = context.applicationContext
            return ReliableIdentityStore(
                SqliteOwnerRowAccess(app),
                AndroidReliablePayloadProtection.forExistingCredentialKey(),
                FileReliablePartitionPreparer(app),
            )
        }
    }
}

/** 当前身份快照（读侧校验形状后返回）。 */
internal data class ReliableOwnerSnapshot(
    val deviceId: String,
    val realm: String,
    val pairingIncarnation: String,
    val tokenVersion: Int,
    val partitionId: String,
) {
    /** 该身份对应的日志分区（openPrepared 入参形态）。 */
    val partition: PreparedRecoveryPartition
        get() = PreparedRecoveryPartition(partitionId,
            RecoveryOwner(ReliableIdentityStore.BINDING_ORIGIN, realm, deviceId, pairingIncarnation, tokenVersion))
}

/** 指针行存储端口：Android SQLite 实现 + 模块内合成测试实现。 */
internal interface OwnerRowAccess {
    /** null = 库/行不存在；存在但半库/异常 ⇒ error。 */
    fun readOwnerRow(): OwnerRow?
    /** 单事务替换唯一指针行（首写同事务建表）。 */
    fun writeOwnerRow(deviceId: String, sealedBody: ByteArray)
}

internal data class OwnerRow(val deviceId: String, val sealedBody: ByteArray)

/** 分区准备端口：照 AndroidIndependentRecoveryStore.prepare 形态（真实文件 + openPrepared + fsync）。 */
internal interface ReliablePartitionPreparer {
    fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition
}

/** Android SQLite 指针行（rollback journal 模式，无 sidecar；见 RecoveryStorageSafety）。 */
private class SqliteOwnerRowAccess(private val context: Context) : OwnerRowAccess {
    private val dbFile: File get() = context.getDatabasePath(ReliableIdentityStore.DATABASE_NAME)

    override fun readOwnerRow(): OwnerRow? {
        val file = dbFile
        if (!file.exists()) return null
        validateRecoveryRollbackFile(file)
        return RecoverySqliteAccess.openExistingRollbackOnly(file).use { db ->
            checkOwnerSchema(db)
            db.rawQuery("SELECT deviceId,body FROM owner WHERE id=1", null).use { row ->
                check(row.count == 1) { "身份指针行缺失（半库；不修复）" }
                check(row.moveToFirst())
                OwnerRow(row.getString(0), row.getBlob(1))
            }
        }
    }

    override fun writeOwnerRow(deviceId: String, sealedBody: ByteArray) {
        val file = dbFile
        val db = if (file.exists()) {
            validateRecoveryRollbackFile(file)
            RecoverySqliteAccess.openExistingRollbackOnly(file, writable = true)
        } else {
            check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
            check(file.createNewFile()) { "身份库文件创建失败" }
            fsyncFile(file)
            RecoverySqliteAccess.openReservedNew(file)
        }
        db.use {
            durability(it)
            it.beginTransaction()
            try {
                it.execSQL("CREATE TABLE IF NOT EXISTS owner(id INTEGER PRIMARY KEY CHECK(id=1)," +
                    "deviceId TEXT NOT NULL,body BLOB NOT NULL)")
                check(it.insertWithOnConflict("owner", null, ContentValues().apply {
                    put("id", 1); put("deviceId", deviceId); put("body", sealedBody)
                }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                it.setTransactionSuccessful()
            } finally {
                it.endTransaction()
            }
        }
        fsyncFile(file)
    }

    private fun checkOwnerSchema(db: SQLiteDatabase) {
        check(db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='owner'", null).use { it.count == 1 }) {
            "身份库缺 owner 表（半库；不修复）"
        }
    }

    private fun durability(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
        check(db.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst(); it.getInt(0) == 2 })
    }

    private fun fsyncFile(file: File) {
        RandomAccessFile(file, "rw").use { it.fd.sync() }
        val fd = Os.open(requireNotNull(file.parentFile).absolutePath, OsConstants.O_RDONLY, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)); Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }
}

/** 分区准备（真实文件形态；与 AndroidIndependentRecoveryStore.prepare 同构）。 */
private class FileReliablePartitionPreparer(private val context: Context) : ReliablePartitionPreparer {
    override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
        val partition = PreparedRecoveryPartition(UUID.randomUUID().toString().replace("-", ""), owner)
        val file = context.getDatabasePath(partition.fileName)
        check(file.createNewFile())
        SqliteReliableJournal.openPrepared(context, partition,
            AndroidReliablePayloadProtection.forExistingCredentialKey()).close()
        RandomAccessFile(file, "rw").use { it.fd.sync() }
        return partition
    }
}
