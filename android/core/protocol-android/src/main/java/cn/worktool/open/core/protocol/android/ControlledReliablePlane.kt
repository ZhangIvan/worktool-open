package cn.worktool.open.core.protocol.android

import android.content.Context
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import cn.worktool.open.core.protocol.reliable.ReliableJournal
import cn.worktool.open.core.protocol.reliable.ReliableMode
import java.io.File

/**
 * 受控可靠面工厂（Wave11 RELIABLE-PLANE-DESIGN §3.2；protocol-android 公共入口，唯一）。
 *
 * 身份只能来自协商配对断言（[install]），scope=owner.realm——**绝不**接受调用者自填
 * realm/incarnation/seed/dbPath（公共可见性≠授权，工厂内部校验是权威）。非 Lab 变体
 * 由 app 层 [cn.worktool.open.app.ReliablePlaneAssembly] 编译期恒 false ⇒ [open] 恒
 * null（零 IO）。任一校验失败 ⇒ null（零构造）。
 */
object ControlledReliablePlane {

    /** 会话可靠面句柄：持 journal+mode；close 幂等（文件锁释放 + mode 断连；不删任何文件）。 */
    class ReliablePlaneHandle internal constructor(
        private val journal: ReliableJournal,
        @Volatile private var activeMode: ReliableMode?,
    ) {
        /** 关闭后 null，保留旧引用也不能重新就绪。 */
        val mode: ReliableMode? get() = activeMode

        @Synchronized
        fun close() {
            val mode = activeMode ?: return
            activeMode = null
            try {
                mode.hold("reliable_plane_retired")
            } finally {
                journal.close()
            }
        }
    }

    /**
     * 打开受控可靠面。config=false ⇒ 直接 null（零 IO——不触碰身份库/分区/密钥）；
     * true 时校验链全过才构造：身份库存在 ∧ owner.deviceId==credentials.deviceId ∧
     * owner 的版本、端点和凭据摘要匹配 ∧ 分区文件在场 ⇒ openPrepared 开活
     * journal ⇒ ReliableMode(journal)。任一失配/缺失/异常 ⇒ null（不修复不重建）。
     */
    fun open(context: Context, config: Boolean, endpoint: String, credentials: DeviceCredentials): ReliablePlaneHandle? {
        if (!config) return null // 非 Lab 编译位恒 false：零 IO 直接拒绝（不触碰 context）
        val app = context.applicationContext
        return try {
            openControlled(
                config,
                endpoint,
                credentials,
                storeLoader = { ReliableIdentityStore.android(app) },
                partitionFile = { partition -> app.getDatabasePath(partition.fileName) },
                openJournal = { partition ->
                    validateRecoveryRollbackFile(app.getDatabasePath(partition.fileName))
                    SqliteReliableJournal.openPrepared(app, partition,
                        AndroidReliablePayloadProtection.forExistingCredentialKey(), initialize = false)
                },
            )
        } catch (_: Exception) {
            null // fail-closed：身份/密钥/库任一不可用 ⇒ 零构造
        }
    }

    /**
     * 配对/换发断言安装入口（PairingActivity/SessionRuntime 在凭据提交锁内调用；
     * install 失败由调用方记录状态行，不回滚配对/换发——绑定缺席=可靠面缺席）。
     */
    fun install(
        context: Context,
        grant: RecoveryBindingGrant,
        endpoint: String,
        credentials: DeviceCredentials,
        previous: DeviceCredentials? = null,
        current: () -> Boolean = { true },
    ) {
        ReliableIdentityStore.android(context.applicationContext).install(grant, endpoint, credentials, previous, current)
    }

    /** 合成测试核心：端口注入形态（V7 工厂门在此层证伪/证实）。 */
    internal fun openControlled(
        config: Boolean,
        endpoint: String,
        credentials: DeviceCredentials,
        storeLoader: () -> ReliableIdentityStore,
        partitionFile: (PreparedRecoveryPartition) -> File,
        openJournal: (PreparedRecoveryPartition) -> ReliableJournal,
    ): ReliablePlaneHandle? {
        // 门 1：装配位关闭 ⇒ 恒 null 零 IO（不触碰身份库/分区/密钥——非 Lab 编译位即此形态）。
        if (!config) return null
        val store = storeLoader()
        // 门 2：身份库存在（缺库 ⇒ null，不建库不修复）。
        val owner = store.current() ?: return null
        // 门 3：owner 与本次会话凭据逐字段一致（deviceId/tokenVersion；不放宽比较）。
        if (!owner.binds(endpoint, credentials)) return null
        // 门 4：分区文件在场（被删 ⇒ null 不重建——历史分区不复活）。
        val partition = owner.partition
        if (!partitionFile(partition).isFile) return null
        val journal = try {
            openJournal(partition)
        } catch (_: Exception) {
            return null // 打开失败（文件锁被占/库异常/密钥不可用）⇒ 零构造，不修复
        }
        return try {
            ReliablePlaneHandle(journal, ReliableMode(journal))
        } catch (_: Exception) {
            try { journal.close() } catch (_: Exception) { }
            null
        }
    }
}
