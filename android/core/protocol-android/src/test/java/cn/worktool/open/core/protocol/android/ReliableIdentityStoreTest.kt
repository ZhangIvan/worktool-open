package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wave11 身份库（ReliableIdentityStore）逻辑回归：合成端口（内存指针行 + JVM
 * AES-GCM 密封 + 临时目录分区文件）。NOT Android SQLite/Keystore 验收（与
 * RecoveryInstallationTest 同口径：Android 落地件为 compile-only 适配）。
 * 全部合成 64hex 身份。
 */
class ReliableIdentityStoreTest {

    @get:Rule val temporary = TemporaryFolder()

    /** JVM AES-GCM 密封（与 AndroidReliablePayloadProtection 同 AAD 语义+版本字节形态）。 */
    private class SyntheticProtection : ReliablePayloadProtection {
        private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        override fun seal(identity: String, plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
            return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
        }
        override fun open(identity: String, sealed: ByteArray): ByteArray {
            require(sealed.size > 29 && sealed[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(1, 13)))
            cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
            return cipher.doFinal(sealed.copyOfRange(13, sealed.size))
        }
    }

    private class MemoryRows : OwnerRowAccess {
        var row: OwnerRow? = null
        override fun readOwnerRow(): OwnerRow? = row
        var beforeReplace: () -> Unit = {}
        override fun replaceOwnerRow(expected: OwnerRow?, replacement: OwnerRow, current: () -> Boolean) {
            beforeReplace()
            val actual = row
            check(current() && (if (expected == null) actual == null else actual?.sameContent(expected) == true))
            row = replacement
        }
    }

    private class FilePreparer(val dir: File) : ReliablePartitionPreparer {
        var prepared = 0
        override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
            prepared++
            val partition = PreparedRecoveryPartition("%032x".format(prepared), owner)
            check(File(dir, partition.fileName).createNewFile())
            return partition
        }
    }

    private val realm = "9c".repeat(32)
    private val incarnation = "ad".repeat(32)
    private val device = "synthetic-device"
    private val endpoint = "https://synthetic.invalid"

    private fun credentials(grant: RecoveryBindingGrant, version: Int = grant.tokenVersion) =
        DeviceCredentials(grant.deviceId, "%02x".format(version).repeat(32), version,
            pairedSigningPublicKeyHex = "aa".repeat(32))

    private fun ReliableIdentityStore.installTest(grant: RecoveryBindingGrant, current: () -> Boolean = { true }) =
        install(grant, endpoint, credentials(grant),
            previous = grant.previousTokenVersion.takeIf { it > 0 }?.let { credentials(grant, it) },
            current = current,
        )

    private fun grant(version: Int = 1, deviceId: String = device, realm: String = this.realm,
        incarnation: String = this.incarnation) = RecoveryBindingGrant(realm, deviceId, incarnation, version, version - 1)

    private fun store(rows: MemoryRows = MemoryRows()): Pair<ReliableIdentityStore, FilePreparer> {
        val preparer = FilePreparer(temporary.newFolder())
        return ReliableIdentityStore(rows, SyntheticProtection(), preparer) to preparer
    }

    private fun partitionFile(partitionId: String, preparer: FilePreparer): File =
        File(preparer.dir, PreparedRecoveryPartition(partitionId,
            RecoveryOwner(ReliableIdentityStore.BINDING_ORIGIN, realm, device, incarnation, 1)).fileName)

    @Test
    fun `install 到 current 往返`() {
        val (identity, _) = store()
        val snapshot = identity.installTest(grant())
        assertEquals(device, snapshot.deviceId)
        assertEquals(realm, snapshot.realm)
        assertEquals(incarnation, snapshot.pairingIncarnation)
        assertEquals(1, snapshot.tokenVersion)
        assertTrue(snapshot.partitionId.matches(Regex("[0-9a-f]{32}")))
        assertEquals(snapshot, identity.current())
    }

    @Test
    fun `空库 current 为 null-不建任何状态`() {
        val (identity, _) = store()
        assertNull(identity.current())
    }

    @Test
    fun `续约 tokenVersion+1-新分区+指针切换+旧分区文件保留`() {
        val (identity, preparer) = store()
        val first = identity.installTest(grant(1))
        val oldFile = partitionFile(first.partitionId, preparer)
        assertTrue(oldFile.isFile)
        val second = identity.installTest(grant(2))
        assertEquals(2, second.tokenVersion)
        assertEquals(2, preparer.prepared)
        assertTrue("旧分区文件保留不删", oldFile.isFile)
        assertTrue("新分区文件在场", partitionFile(second.partitionId, preparer).isFile)
        assertEquals(second, identity.current())
    }

    @Test
    fun `重配对-新 incarnation tokenVersion=1-指针切换+旧分区保留`() {
        val (identity, preparer) = store()
        val first = identity.installTest(grant(1))
        val oldFile = partitionFile(first.partitionId, preparer)
        val rePaired = identity.installTest(grant(1, incarnation = "be".repeat(32)))
        assertEquals("be".repeat(32), rePaired.pairingIncarnation)
        assertEquals(1, rePaired.tokenVersion)
        assertTrue(oldFile.isFile)
        assertEquals(rePaired, identity.current())
    }

    @Test
    fun `非法转移-初装非 1-续约跳版-重配对非 1-一律拒收`() {
        val (fresh, _) = store()
        assertThrows(IllegalStateException::class.java) { fresh.installTest(grant(2)) }
        val (identity, _) = store()
        identity.installTest(grant(1))
        assertThrows(IllegalStateException::class.java) {
            identity.install(grant(3), endpoint, credentials(grant(3)), previous = credentials(grant(1)))
        }
        val installed = identity.current()
        assertEquals(installed, identity.installTest(grant(1))) // Exact repeat is read-only.
        assertThrows(IllegalStateException::class.java) {
            identity.install(grant(1), endpoint, credentials(grant(1)).copy(deviceTokenHex = "ed".repeat(32)))
        }
        assertThrows(IllegalStateException::class.java) {
            identity.installTest(grant(2, incarnation = "be".repeat(32))) // 重配对必须从 1 起
        }
    }

    @Test
    fun `密封体篡改-current 解密失败-error 不修复`() {
        val rows = MemoryRows()
        val (identity, _) = store(rows)
        identity.installTest(grant(1))
        val sealed = rows.row!!.sealedBody.copyOf()
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 0x40).toByte()
        rows.row = OwnerRow(rows.row!!.deviceId, sealed)
        assertThrows(Exception::class.java) { identity.current() }
    }

    @Test
    fun `明文 deviceId 列被换-AAD 失配-current 失败`() {
        val rows = MemoryRows()
        val (identity, _) = store(rows)
        identity.installTest(grant(1))
        rows.row = OwnerRow("tampered-device-1", rows.row!!.sealedBody)
        assertThrows(Exception::class.java) { identity.current() }
    }

    @Test
    fun `半库-随机字节指针行-current 失败`() {
        val rows = MemoryRows()
        val (identity, _) = store(rows)
        rows.row = OwnerRow(device, ByteArray(64) { 0x5a })
        assertThrows(Exception::class.java) { identity.current() }
    }

    @Test
    fun legacyOwnerMayAdvanceOnlyThroughAuthenticatedRenewalToANewPartition() {
        val rows = MemoryRows()
        val (identity, preparer) = store(rows)
        val oldId = "fe".repeat(16)
        val legacy = """{"deviceId":"$device","realm":"$realm","pairingIncarnation":"$incarnation","tokenVersion":1,"partitionId":"$oldId"}"""
        rows.row = OwnerRow(device, SyntheticProtection().seal(ReliableIdentityStore.aadFor(device), legacy.toByteArray()))
        assertTrue(partitionFile(oldId, preparer).createNewFile())
        assertNull(identity.current())
        assertThrows(IllegalStateException::class.java) { identity.installTest(grant(1)) }
        val new = identity.installTest(grant(2))
        assertTrue(new.partitionId != oldId)
        assertTrue(partitionFile(oldId, preparer).isFile)
        assertTrue(new.binds(endpoint, credentials(grant(2))))
        assertEquals(1, preparer.prepared)
    }

    @Test
    fun aNewAuthenticatedRenewalCanHandoffAfterAnEarlierUnconfirmedPointer() {
        val (identity, preparer) = store()
        val old = identity.installTest(grant(1))
        val recovered = identity.installTest(grant(3))
        assertEquals(3, recovered.tokenVersion)
        assertTrue(recovered.partitionId != old.partitionId)
        assertTrue(partitionFile(old.partitionId, preparer).isFile)
        assertEquals(2, preparer.prepared)
    }

    @Test
    fun cancelledOrConflictingWriterCannotPublishThePreparedPartition() {
        val rows = MemoryRows()
        val (identity, _) = store(rows)
        val first = identity.installTest(grant(1))
        var current = true
        rows.beforeReplace = { current = false }
        assertThrows(IllegalStateException::class.java) { identity.installTest(grant(2)) { current } }
        assertEquals(first, identity.current())

        val original = requireNotNull(rows.row)
        val competing = original.copy(sealedBody = original.sealedBody + 0.toByte())
        rows.beforeReplace = { rows.row = competing }
        assertThrows(IllegalStateException::class.java) { identity.installTest(grant(2)) }
        assertTrue(requireNotNull(rows.row).sameContent(competing))
    }

    @Test
    fun `AAD 常量与身份体编码往返`() {
        assertEquals("worktool.reliable.identity.v1|$device", ReliableIdentityStore.aadFor(device))
        val snapshot = ReliableOwnerSnapshot(device, realm, incarnation, 2, "0b".repeat(16),
            "$endpoint:443", "1b".repeat(32))
        val decoded = ReliableIdentityStore.decodeBody(ReliableIdentityStore.encodeBody(snapshot))
        assertEquals(snapshot, decoded)
        assertNotNull(decoded.partition)
        assertEquals("worktool_bound_reliable_v1_${"0b".repeat(16)}.db", decoded.partition.fileName)
    }
}
