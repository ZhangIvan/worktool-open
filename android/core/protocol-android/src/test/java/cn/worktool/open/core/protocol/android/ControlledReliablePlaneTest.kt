package cn.worktool.open.core.protocol.android

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import cn.worktool.open.core.protocol.reliable.CommandState
import cn.worktool.open.core.protocol.reliable.DurableCommand
import cn.worktool.open.core.protocol.reliable.LogicalEvent
import cn.worktool.open.core.protocol.reliable.OutRecord
import cn.worktool.open.core.protocol.reliable.OutState
import cn.worktool.open.core.protocol.reliable.ReliableJournal
import cn.worktool.open.core.protocol.reliable.ReliableMode
import cn.worktool.open.core.protocol.reliable.ReliableScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wave11 V7 工厂门（ControlledReliablePlane.openControlled 合成端口层）：
 * config=false ⇒ 恒 null 零 IO；owner/凭据失配 ⇒ null；分区文件被删 ⇒ null 不重建。
 * Android 落地（Context/Keystore/SQLite）为 compile-only 适配（同仓既有口径）。
 */
class ControlledReliablePlaneTest {

    @get:Rule val temporary = TemporaryFolder()

    private class SyntheticProtection : ReliablePayloadProtection {
        private val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")
        override fun seal(identity: String, plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
            return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
        }
        override fun open(identity: String, sealed: ByteArray): ByteArray {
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

    private class FilePreparer(private val dir: File) : ReliablePartitionPreparer {
        var prepared = 0
        override fun prepare(owner: RecoveryOwner): PreparedRecoveryPartition {
            prepared++
            val partition = PreparedRecoveryPartition("%032x".format(prepared), owner)
            check(File(dir, partition.fileName).createNewFile())
            return partition
        }
    }

    private val realm = "ce".repeat(32)
    private val incarnation = "df".repeat(32)
    private val device = "synthetic-device"

    private class Harness(rows: MemoryRows, preparer: FilePreparer, val dir: File) {
        val store = ReliableIdentityStore(rows, SyntheticProtection(), preparer)
        val rows = rows
        val preparer = preparer
        var storeLoads = 0
        var journalOpens = 0
        var closedJournals = 0
        val openedJournals = mutableListOf<FakeJournal>()
        fun open(config: Boolean, credentials: DeviceCredentials, endpoint: String = ENDPOINT) =
            ControlledReliablePlane.openControlled(
            config, endpoint, credentials,
            storeLoader = { storeLoads++; store },
            partitionFile = { partition -> File(dir, partition.fileName) },
            openJournal = { partition ->
                journalOpens++
                FakeJournal(ReliableScope(partition.owner.realm, partition.owner.deviceId,
                    partition.owner.pairing, partition.owner.tokenVersion))
                    .also { openedJournals.add(it) }
            },
        )
    }

    private fun harness(): Harness {
        val rows = MemoryRows()
        val dir = temporary.newFolder()
        val preparer = FilePreparer(dir)
        return Harness(rows, preparer, dir).also {
            it.store.install(RecoveryBindingGrant(realm, device, incarnation, 1, 0), ENDPOINT, credentials())
        }
    }

    private fun credentials(deviceId: String = device, tokenVersion: Int = 1) =
        DeviceCredentials(deviceId, "ab".repeat(32), tokenVersion, pairedSigningPublicKeyHex = "bc".repeat(32))

    private companion object {
        const val ENDPOINT = "https://synthetic.invalid"
    }

    private class FakeJournal(override val scope: ReliableScope) : ReliableJournal {
        val rows = linkedMapOf<String, OutRecord>()
        var closed = false
        override fun append(event: LogicalEvent): Boolean { rows[event.id] = OutRecord(event, OutState.PENDING, 0, 0); return true }
        override fun resultForCommand(commandId: String): LogicalEvent? = null
        override fun get(id: String): OutRecord? = rows[id]
        override fun due(now: Long, limit: Int): List<OutRecord> = emptyList()
        override fun attempted(id: String, now: Long): Boolean = false
        override fun confirm(id: String, ack: JsonObject): Boolean = false
        override fun command(id: String): DurableCommand? = null
        override fun admit(command: DurableCommand): DurableCommand = command
        override fun claim(id: String): Boolean = false
        override fun unknown(id: String) {}
        override fun complete(id: String, result: LogicalEvent): Boolean = false
        override fun holdResultRaw(id: String, payload: JsonArray, reason: String) {}
        override fun commands(limit: Int): List<DurableCommand> = emptyList()
        override fun recoverStarted() {}
        override fun close() { closed = true }
    }

    @Test
    fun `V7-config=false-恒 null 且零 IO（无文件创建、无库读取）`() {
        val h = harness()
        val handle = h.open(config = false, credentials = credentials())
        assertNull(handle)
        assertEquals("零身份库读取", 0, h.storeLoads)
        assertEquals("零 journal 打开", 0, h.journalOpens)
        assertEquals("临时目录无新建文件（preparer 未跑）", 1, h.dir.listFiles()!!.size) // 仅 install 的分区
    }

    @Test
    fun `V7-owner deviceId 失配-null 且不开 journal`() {
        val h = harness()
        assertNull(h.open(config = true, credentials = credentials(deviceId = "other-device-0001")))
        assertEquals(1, h.storeLoads)
        assertEquals(0, h.journalOpens)
    }

    @Test
    fun `V7-owner tokenVersion 失配-null 且不开 journal`() {
        val h = harness()
        assertNull(h.open(config = true, credentials = credentials(tokenVersion = 2)))
        assertEquals(0, h.journalOpens)
    }

    @Test
    fun `V7-分区文件被删-null 不重建（无新文件、不开 journal）`() {
        val h = harness()
        val partitionId = h.store.current()!!.partitionId
        val file = File(h.dir, PreparedRecoveryPartition(partitionId,
            RecoveryOwner(ReliableIdentityStore.BINDING_ORIGIN, realm, device, incarnation, 1)).fileName)
        assertTrue(file.delete())
        assertNull(h.open(config = true, credentials = credentials()))
        assertEquals(0, h.journalOpens)
        assertTrue("被删分区未重建", !file.exists())
    }

    @Test
    fun `V7-身份库不存在-null`() {
        val rows = MemoryRows() // 无行
        val dir = temporary.newFolder()
        val store = ReliableIdentityStore(rows, SyntheticProtection(), FilePreparer(dir))
        var loads = 0
        assertNull(ControlledReliablePlane.openControlled(true, ENDPOINT, credentials(),
            storeLoader = { loads++; store },
            partitionFile = { File(dir, it.fileName) },
            openJournal = { error("不可达") }))
        assertEquals(1, loads)
    }

    @Test
    fun `V7-全匹配-构造 handle-校验链语义-close 幂等`() {
        val h = harness()
        val handle = h.open(config = true, credentials = credentials())
        assertTrue(handle != null)
        val mode = handle!!.mode
        assertTrue(mode != null)
        assertEquals(realm, mode!!.scope.scope)
        assertEquals(device, mode.scope.deviceId)
        assertEquals(incarnation, mode.scope.pairingIncarnation)
        assertEquals(1, mode.scope.tokenVersion)
        assertEquals(1, h.journalOpens)
        handle.close()
        handle.close() // 幂等
        assertNull(handle.mode)
        assertTrue(h.openedJournals.single().closed)
    }

    @Test
    fun `V8-句柄持活 mode-与 ReliableMode 语义兼容`() {
        val h = harness()
        val handle = h.open(config = true, credentials = credentials())!!
        val mode: ReliableMode = handle.mode!!
        mode.beginHello("synthetic-hello")
        mode.helloAccepted()
        assertTrue(mode.acceptReady(JsonObject(mode.scope.fields() + mapOf(
            "kind" to kotlinx.serialization.json.JsonPrimitive("reliable_ready"),
            "helloEventId" to kotlinx.serialization.json.JsonPrimitive("synthetic-hello")))))
        handle.close()
        assertNull(handle.mode)
    }

    @Test
    fun sameDeviceAndVersionWithDifferentTokenCannotReadOldPartition() {
        val h = harness()
        val replaced = credentials().copy(deviceTokenHex = "12".repeat(32))
        assertNull(h.open(true, replaced))
        assertEquals(0, h.journalOpens)
    }

    @Test
    fun anotherEndpointAndPrefixCannotReadCurrentPartition() {
        val h = harness()
        assertNull(h.open(true, credentials(), "https://other.invalid"))
        assertNull(h.open(true, credentials(), "$ENDPOINT/other-tenant"))
        assertEquals(0, h.journalOpens)
        val current = requireNotNull(h.open(true, credentials(), "wss://SYNTHETIC.INVALID:443/"))
        current.close()
        assertEquals(1, h.journalOpens)
    }

    @Test
    fun retiredHandleCannotBecomeReadyThroughLateHello() {
        val h = harness()
        val handle = requireNotNull(h.open(true, credentials()))
        val oldMode = requireNotNull(handle.mode)
        handle.close()
        oldMode.beginHello("late-hello")
        oldMode.helloAccepted()
        val ready = JsonObject(oldMode.scope.fields() + mapOf(
            "kind" to kotlinx.serialization.json.JsonPrimitive("reliable_ready"),
            "helloEventId" to kotlinx.serialization.json.JsonPrimitive("late-hello"),
        ))
        assertTrue(!oldMode.acceptReady(ready))
        assertTrue(!oldMode.canSend())
        assertTrue(h.openedJournals.single().closed)
    }

    /** 文件承载合成分区：记录持久文件，句柄 close→重开（新 start 形态）后历史仍在。 */
    private class FileJournal(private val file: File, override val scope: ReliableScope) : ReliableJournal {
        private fun payload() = JsonArray(listOf(JsonObject(mapOf("synthetic" to kotlinx.serialization.json.JsonPrimitive(1)))))
        private fun readIds(): List<String> =
            if (file.isFile) file.readLines().filter { it.isNotBlank() } else emptyList()
        override fun append(event: LogicalEvent): Boolean {
            File(file.parentFile, event.id).createNewFile()
            file.appendText(event.id + "\n")
            return true
        }
        override fun resultForCommand(commandId: String): LogicalEvent? = null
        override fun get(id: String): OutRecord? =
            if (File(file.parentFile, id).isFile) OutRecord(
                LogicalEvent.create(scope, id, "", "report", payload(), 1L), OutState.PENDING, 0, 0) else null
        override fun due(now: Long, limit: Int): List<OutRecord> = emptyList()
        override fun attempted(id: String, now: Long): Boolean = false
        override fun confirm(id: String, ack: JsonObject): Boolean = false
        override fun command(id: String): DurableCommand? = null
        override fun admit(command: DurableCommand): DurableCommand = command
        override fun claim(id: String): Boolean = false
        override fun unknown(id: String) {}
        override fun complete(id: String, result: LogicalEvent): Boolean = false
        override fun holdResultRaw(id: String, payload: JsonArray, reason: String) {}
        override fun commands(limit: Int): List<DurableCommand> = emptyList()
        override fun recoverStarted() {}
        override fun close() {}
    }

    @Test
    fun `V8-journal 打开往返-close 幂等-重开历史保留`() {
        val dir = temporary.newFolder()
        val scope = ReliableScope(realm, device, incarnation, 1)
        val journal = FileJournal(File(dir, "partition.index"), scope)
        val handle = ControlledReliablePlane.ReliablePlaneHandle(journal, ReliableMode(journal))
        val mode = handle.mode!!
        val eventId = "11111111-1111-4111-8111-111111111111"
        assertTrue(mode.journal.append(LogicalEvent.create(scope, eventId, "", "report",
            JsonArray(listOf(JsonObject(mapOf("synthetic" to kotlinx.serialization.json.JsonPrimitive(1))))), 1L)))
        handle.close()
        handle.close() // 幂等
        assertNull(handle.mode)
        // 重开（新 start 经新句柄）：历史保留——记录仍在分区文件
        val reopened = FileJournal(File(dir, "partition.index"), scope)
        val handle2 = ControlledReliablePlane.ReliablePlaneHandle(reopened, ReliableMode(reopened))
        assertEquals(eventId, reopened.get(eventId)!!.event.id)
        handle2.close()
    }
}
