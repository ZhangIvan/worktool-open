/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.android

import android.content.Context
import cn.worktool.open.core.protocol.delivery.JournalEntry
import cn.worktool.open.core.protocol.delivery.JournalState
import cn.worktool.open.core.protocol.delivery.Query503Phase
import cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry
import cn.worktool.open.core.protocol.reliable.LogicalEvent
import cn.worktool.open.core.protocol.reliable.ReliableScope
import junit.framework.Assert.assertEquals
import junit.framework.Assert.assertFalse
import junit.framework.Assert.assertNotNull
import junit.framework.Assert.assertNull
import junit.framework.Assert.assertTrue
import junit.framework.TestCase

/**
 * 合成持久恢复测试包 · store 级（2026-11-19 生产收敛 WF2）。
 *
 * **DoD = 编译通过即可；运行需连接设备/模拟器——本轮 NOT_RUN，如实标注**（同
 * core:accessibility AndroidUiNodeInstrumentationTest 先例；本机无 AVD/system-image，
 * 未获设备运行授权）。运行步骤见交付包 RUN-STEPS.txt。
 *
 * 覆盖（生产 SQLiteOpenHelper 真实消费者——JVM 测试只能用 InMemory 等价实现，
 * 不能代替）：出向 journal 关闭/重开回放与幂等去重；入向命令门禁跨实例去重与
 * epoch 水位；503 持久确认全字段匹配/跨配对失效/探针上限/过期清扫；可靠面合成
 * 库事件与指令结果跨重开保持；库文件损毁诚实抛错。**只使用合成独立数据库名，
 * 绝不触碰真实账户库**（默认 worktool_protocol_journal.db 禁用；命名沿
 * SqliteReliableJournal.openSynthetic 先例）。
 */
class SqliteJournalStorePersistenceInstrumentationTest : junit.framework.TestCase() {

    /** 上下文经 WtJunit3Runner 注入（公共 API 自定义 runner；未安装=如实失败）。 */
    private val context: Context
        get() = WtInstrumentationContext.installed?.targetContext
            ?: error("WtJunit3Runner 未安装——须经 adb instrument 以 runner 驱动，无独立 main 运行")
    private var seq = 0

    private fun syntheticDb(): String = "worktool_synthetic_journal_persist_${System.nanoTime()}"

    private fun newStore(dbName: String): SqliteJournalStore = SqliteJournalStore(context, dbName)

    private fun entry(id: String, frame: String = """{"synthetic":true,"id":"$id"}""", at: Long = 1_793_664_000_000) =
        JournalEntry(eventId = id, frameText = frame, createdAt = at + seq++)

    private fun receipt(commandId: String, phase: Query503Phase = Query503Phase.BODY, digest: String = "dig-$commandId") =
        Query503ReceiptEntry(
            commandId = commandId, phase = phase, eventId = "evt-$commandId", payloadDigest = digest,
            deviceId = "synthetic-device-a", endpoint = "https://synthetic.invalid/",
            createdAt = 1_793_664_000_000, expiresAt = 1_793_670_400_000,
        )

    /** 出向 journal：实例 A 落盘 → 丢弃实例（模拟进程关闭/句柄重开）→ 实例 B 同库名重开 →
     *  全量回放（eventId 不变=服务端幂等前提）、DONE 状态与 prune 窗口跨重开保持。 */
    fun testOutboundJournalSurvivesCloseAndReopen() {
        val db = syntheticDb()
        val storeA = newStore(db)
        storeA.append(entry("e-1"))
        storeA.append(entry("e-2"))
        storeA.append(entry("e-1")) // INSERT OR IGNORE 幂等：同 eventId 不重复
        assertEquals("落盘后同实例可见", 2, storeA.entries().size)
        storeA.update("e-1", JournalState.DONE, attempts = 3)
        // 模拟关闭：丢弃实例 A（生产=进程退出/句柄重开；接口无 close()——重开=同名新实例，
        // 同 SqliteJournalStore.reserveCaptureProbe 注释的跨实例文件语义）。
        val storeB = newStore(db)
        val replayed = storeB.entries()
        assertEquals("重开后全量回放（不含幂等去重重复行）", 2, replayed.size)
        assertEquals(listOf("e-1", "e-2"), replayed.map { it.eventId })
        val done = replayed.first { it.eventId == "e-1" }
        assertEquals("DONE 状态跨重开保持", JournalState.DONE, done.state)
        assertEquals(3, done.attempts)
        storeB.pruneDone(keep = 0)
        assertEquals("pruneDone 跨重开生效（DONE 被清）", 1, newStore(db).entries().size)
        context.deleteDatabase(db)
    }

    /** 入向命令门禁：首次启动 true（允许副作用）→ 同 commandId 重放 false（跨实例去重）；
     *  epoch 水位跨重开保持且不回退、inboundType 可回读。 */
    fun testInboundGateDedupAndEpochPersistAcrossReopen() {
        val db = syntheticDb()
        val a = newStore(db)
        assertTrue("首次启动允许副作用", a.recordInboundStart("cmd-1", type = 203, epoch = 7))
        assertFalse("重放不得再次放行副作用", a.recordInboundStart("cmd-1", type = 203, epoch = 7))
        a.setAppliedEpoch(7)
        val b = newStore(db)
        assertFalse("跨实例（模拟重启）重放仍去重", b.recordInboundStart("cmd-1", type = 203, epoch = 7))
        assertEquals(203, b.inboundType("cmd-1")!!)
        assertEquals("epoch 水位跨重开保持", 7L, b.appliedEpoch())
        b.setAppliedEpoch(3)
        assertEquals("拒旧：水位不回退", 7L, b.appliedEpoch())
        context.deleteDatabase(db)
    }

    /** 503 持久确认：记录幂等、sent/confirmed 推进须全字段匹配；错配身份/端点/digest
     *  零行不推进（跨配对/跨端点/伪造确认失效）；探针上限与过期清扫跨重开。 */
    fun testQuery503ReceiptIdentityMatchAndExpiry() {
        val db = syntheticDb()
        val a = newStore(db)
        assertTrue(a.recordQuery503Receipt(receipt("q-1")))
        assertFalse("同 commandId+phase 幂等不重复", a.recordQuery503Receipt(receipt("q-1")))
        assertTrue(a.markQuery503Sent("evt-q-1", now = 1_793_664_000_500))
        val b = newStore(db)
        val persisted = b.query503Receipts(now = 1_793_664_001_000).single()
        assertTrue("sent 跨重开保持", persisted.sent())
        assertFalse(persisted.confirmed())
        // 全字段匹配推进。
        assertTrue(
            b.confirmQuery503Receipt(
                "q-1", Query503Phase.BODY, "evt-q-1", "dig-q-1",
                expectedDeviceId = "synthetic-device-a", expectedEndpoint = "https://synthetic.invalid/",
                now = 1_793_664_002_000,
            ),
        )
        // 错配面（跨配对设备/跨端点/伪造 digest/空身份）：全部零行不推进（新记录上验证）。
        assertTrue(b.recordQuery503Receipt(receipt("q-2")))
        b.markQuery503Sent("evt-q-2", now = 1_793_664_000_500)
        val wrong = listOf(
            Triple("other-device", "https://synthetic.invalid/", "dig-q-2"),
            Triple("synthetic-device-a", "https://other.invalid/", "dig-q-2"),
            Triple("synthetic-device-a", "https://synthetic.invalid/", "forged-digest"),
            Triple("", "https://synthetic.invalid/", "dig-q-2"),
        )
        for ((dev, ep, dg) in wrong) {
            assertFalse(
                "错配确认须零行: dev=$dev",
                b.confirmQuery503Receipt("q-2", Query503Phase.BODY, "evt-q-2", dg, dev, ep, now = 1_793_664_003_000),
            )
        }
        assertFalse(b.query503Receipt("q-2", Query503Phase.BODY)!!.confirmed())
        // 探针上限与过期清扫。
        assertTrue(b.bumpQuery503Probe("evt-q-2", maxAttempts = 2))
        assertTrue(b.bumpQuery503Probe("evt-q-2", maxAttempts = 2))
        assertFalse("探针达上限后不得再增", b.bumpQuery503Probe("evt-q-2", maxAttempts = 2))
        assertEquals(2, b.query503Receipt("q-2", Query503Phase.BODY)!!.probeAttempts)
        b.pruneQuery503Receipts(now = 1_793_671_000_000)
        assertNull("过期清扫后不再可见", newStore(db).query503Receipt("q-2", Query503Phase.BODY))
        context.deleteDatabase(db)
    }

    /** 可靠面合成库（openSynthetic 命名空间隔离）：report 事件跨重开回放、
     *  confirm 后不再 due、指令结果 one-per-command 可回读。 */
    fun testReliableSyntheticJournalReopenKeepsState() {
        val ns = "wf2persist${System.nanoTime() % 100_000_000}"
        val scope = ReliableScope("synthetic-review", "synthetic-device", "synthetic-pair", 1)
        val protection = object : ReliablePayloadProtection {
            override fun seal(identity: String, plain: ByteArray): ByteArray = plain
            override fun open(identity: String, sealed: ByteArray): ByteArray = sealed
        }
        val payload = kotlinx.serialization.json.JsonArray(
            listOf(kotlinx.serialization.json.JsonObject(mapOf("synthetic" to kotlinx.serialization.json.JsonPrimitive(true)))),
        )
        val event = LogicalEvent.create(
            scope, id = "11111111-2222-3333-4444-555555555555", command = "",
            purpose = "report", payload = payload, now = 1_793_664_000_000,
        )
        val a = SqliteReliableJournal.openSynthetic(context, ns, scope, protection)
        assertTrue(a.append(event))
        assertFalse("重复事件按不可变体判重", a.append(event))
        val b = SqliteReliableJournal.openSynthetic(context, ns, scope, protection)
        assertEquals("可靠事件跨重开回放（PENDING due）", listOf(event.id), b.due(now = 1_793_664_001_000, limit = 8).map { it.event.id })
        // confirm 载荷按 ackMatches 契约构造：kind=reliable_ack + disposition=DURABLE_INGESTED
        // + 事件体除 payload/kind 外全字段同值。
        val ackFields = mapOf(
            "kind" to kotlinx.serialization.json.JsonPrimitive("reliable_ack"),
            "disposition" to kotlinx.serialization.json.JsonPrimitive("DURABLE_INGESTED"),
        ) + event.body.filterKeys { it != "payload" && it != "kind" }
        val ack = kotlinx.serialization.json.JsonObject(ackFields)
        assertTrue("confirm 须接纳同构 ack", b.confirm(event.id, ack))
        assertEquals("confirm 后不再 due", 0, b.due(now = 1_793_664_002_000, limit = 8).size)
        assertNull("无指令结果时 per-command 查询为空", b.resultForCommand("00000000-0000-0000-0000-000000000000"))
        b.close()
        a.close()
        context.deleteDatabase("worktool_synthetic_reliable_v1_$ns.db")
    }

    /** 库文件损毁（真实写盘失败形态）：打开诚实抛 SQLiteException，不静默重建伪空库。 */
    fun testCorruptDatabaseFileFailsHonest() {
        val db = "worktool_synthetic_journal_corrupt_${System.nanoTime()}"
        val file = context.getDatabasePath(db)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x53, 0x51, 0x4c, 0x69, 0x74, 0x65, 0x00, 0x7f))
        try {
            val store = newStore(db)
            store.entries()
            junit.framework.Assert.fail("损毁库文件读取须抛 SQLiteException（诚实失败），不得静默伪空库")
        } catch (expected: android.database.sqlite.SQLiteException) {
            assertNotNull(expected.message)
        } finally {
            context.deleteDatabase(db)
        }
    }
}
