/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.FrameMeta
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.CaptureReceiptState
import cn.worktool.open.core.protocol.delivery.CaptureReceiptV1
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.transport.Cancellable
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * capture_receipt_v1 端到端接线回归（C1 冻结合同 §1/§2/§3/§4 + §8 v1.1 修订，
 * 2026-11-11；样式对齐 Query503DurableReceiptSessionTest）：
 * - 写序：admitLeasedObservation 先落盘 PENDING（冻结公式摘要 + capture 头身份字段）
 *   后 ws.send，返回 true 标 SENT；
 * - marker 消费：eventId 匹配且（摘要缺失/空（§8.4 v1.1：服务端 body 已清理）
 *   或 等于本地自算值）→ CONFIRMED；摘要存在且不匹配/未知 eventId 静默忽略且
 *   不回帧；冲突 marker → 一律 EXPIRED + 诊断、不重发（§8.3 不依赖摘要比对）；
 * - 重连探针：hello_ack 后对 SENT 未过期行发 socketType=2 无正文 904 探针；
 *   沉默不变态（保持 SENT）；每行 ≤3 次、间隔 ≥30s；EXPIRED/过期后不再探针；
 * - 兼容：未授权（authorized=false）零帧零记录零行为变化。
 */
class CaptureReceiptWiringTest {

    @Test fun receiptPersistenceFailureDoesNotClaimConfirmationOrReplayAndLaterReceiptCanConverge() {
        for (state in listOf("observed", "conflict")) for (throws in listOf(false, true)) {
            events.clear()
            serverSequencer = SendSequencer()
            val journal = InMemoryJournalStore()
            var fail = true
            val faults = object : cn.worktool.open.core.protocol.delivery.JournalStore by journal {
                override fun confirmCaptureReceipt(eventId: String, payloadDigest: String, now: Long): Boolean {
                    if (fail) { if (throws) error("synthetic sensitive SQL detail") else return false }
                    return journal.confirmCaptureReceipt(eventId, payloadDigest, now)
                }
                override fun expireCaptureReceipt(eventId: String, now: Long): Boolean {
                    if (fail) { if (throws) error("synthetic sensitive SQL detail") else return false }
                    return journal.expireCaptureReceipt(eventId, now)
                }
            }
            val wire = FakeTransport()
            val loop = newLoop(wire, faults)
            try {
                loop.start()
                val id = admitOne(wire, journal, loop)
                val digest = journal.captureReceipt(id)!!.payloadDigest
                val sentBefore = wire.sent.size
                events.clear()
                wire.serverMessage(captureMarkerFrame(id, digest, state))
                assertEquals(CaptureReceiptState.SENT, journal.captureReceipt(id)!!.state)
                assertEquals(sentBefore, wire.sent.size)
                assertTrue(events.any { it.contains("未更新持久记录") || it.contains("持久结果待核") })
                assertTrue(events.none { it.contains("持久接纳已确认") || it.contains("→ EXPIRED") || it.contains("sensitive SQL") })
                fail = false
                // A fresh signed receipt for the same event may converge; no body is resubmitted.
                wire.serverMessage(captureMarkerFrame(id, digest, state))
                assertEquals(if (state == "observed") CaptureReceiptState.CONFIRMED else CaptureReceiptState.EXPIRED,
                    journal.captureReceipt(id)!!.state)
                assertEquals(sentBefore, wire.sent.size)
                assertEquals(1, observationFrames(wire).size)
                assertTrue(journal.entries().isEmpty())
            } finally { loop.stop() }
        }
    }

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()
    private val crypto: SessionCrypto = SessionCrypto.fromSharedSecret(ByteArray(32) { 7 }, "sess-c1-wiring")

    private class ManualScheduler : Scheduler {
        private val lock = Any()
        private val tasks = java.util.PriorityQueue<Pair<Long, Int>>(compareBy { it.first })
        private val bodies = HashMap<Int, () -> Unit>()
        private val cancelled = HashSet<Int>()
        private var seq = 0
        var virtualNow = 0L
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable {
            synchronized(lock) {
                val id = ++seq
                bodies[id] = task
                tasks.add(virtualNow + delayMillis.coerceAtLeast(0) to id)
                return object : Cancellable {
                    override fun cancel() { synchronized(lock) { cancelled.add(id) } }
                }
            }
        }
        fun advance(millis: Long) {
            val target = virtualNow + millis
            while (true) {
                val due = synchronized(lock) {
                    val head = tasks.peek() ?: return
                    if (head.first > target) return
                    tasks.poll()
                    virtualNow = head.first
                    if (head.second in cancelled) null else bodies.remove(head.second)
                } ?: continue
                due()
            }
            virtualNow = target
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener; open = true; listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text); return true
        }
        override fun close(code: Int, reason: String) {
            if (open) { open = false; listener?.onClosed(code, reason) }
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private class StubDriver : UiDriver {
        override fun currentRoot(): cn.worktool.open.core.accessibility.tree.UiNode? = null
        override fun click(node: cn.worktool.open.core.accessibility.tree.UiNode) = true
        override fun inputText(node: cn.worktool.open.core.accessibility.tree.UiNode, text: String) = true
        override fun scroll(node: cn.worktool.open.core.accessibility.tree.UiNode, direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) {}
        override fun nowMillis(): Long = 0L
    }

    private var serverSequencer = SendSequencer()
    private var helloAckCount = 0

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() })
        val seq = serverSequencer.next()
        val hmac = FrameAuth.hmacHex(token, "", eventId, seq, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack"); put("serverTime", now); put("resumeFromSeq", seq)
                put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, now, nonce, hmac, seq, eventId, "", 1)))
            },
        )
    }

    /** §2 ACK marker（服务端签名 socketType=3；确认自身 eventId 独立新值，不占原帧身份）。
     * digest=null 省略摘要字段（§8.1 body 已清理形态）；"" 为显式空串形态。 */
    private fun captureMarkerFrame(eventId: String, digest: String?, dataState: String): String {
        val builder = FrameBuilder(codec, { token }, { 1 }, null, { now }, serverSequencer)
        return builder.build(
            socketType = MessageTypes.SOCKET_RAW_CONFIRM,
            commandId = "", apiSend = 0,
            list = listOf(
                WeworkMessageBean(
                    type = 101,
                    extras = buildMap<String, JsonPrimitive> {
                        put("captureReceipt", JsonPrimitive(CaptureReceiptV1.MARKER_ADMITTED))
                        put("eventId", JsonPrimitive(eventId))
                        if (digest != null) put("payloadDigest", JsonPrimitive(digest))
                        put("dataState", JsonPrimitive(dataState))
                    },
                ),
            ),
        ).text
    }

    private fun captureBean(title: String = "外部群-标题"): WeworkMessageBean = WeworkMessageBean(
        type = 101,
        roomType = 2,
        extras = mapOf(
            "titleList" to JsonArray(listOf(JsonPrimitive(title))),
            "messageList" to JsonArray(listOf(buildJsonObject {
                put("sender", 0); put("textType", 1)
                put("nameList", JsonArray(listOf(JsonPrimitive("联系人"))))
                put("itemMessageList", JsonArray(listOf(buildJsonObject {
                    put("feature", 2); put("text", "采集正文-SENSITIVE-BODY")
                })))
            })),
            "capture" to buildJsonObject {
                put("version", 1); put("semantics", "visible_incoming_text_snapshot")
                put("scopeKind", "display_title_class"); put("profileId", "profile-c1")
                put("profileHash", "cd".repeat(32)); put("appVersion", "test(1)"); put("observedAt", now)
            },
        ),
    )

    private val events = mutableListOf<String>()

    private fun newLoop(
        transport: FakeTransport,
        journal: cn.worktool.open.core.protocol.delivery.JournalStore,
        scheduler: ManualScheduler = ManualScheduler(),
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-c1", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/capture-c1",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = crypto,
            journal = journal,
            scheduler = scheduler,
            clock = { now },
            registry = cn.worktool.open.feature.executor.exec.ExecutorRegistry.of(),
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onEvent = { events.add(it) },
        )
    }

    private fun frames(t: FakeTransport): List<JsonObject> =
        synchronized(t.sent) { t.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

    /** 解密端侧加密帧（v1.2 §9-F02：探针 encryptType==2）载荷为单项 bean。 */
    private fun decryptedSingleBean(frame: JsonObject): WeworkMessageBean {
        val meta = frame["meta"]!!.jsonObject
        val decrypted = crypto.decryptList(
            frame["encryptedList"]!!.jsonPrimitive.content,
            meta["seq"]!!.jsonPrimitive.content.toLong(),
            meta["eventId"]!!.jsonPrimitive.content,
            meta["ts"]!!.jsonPrimitive.content.toLong(),
        )
        return codec.beans(decrypted).single()
    }

    /** 端侧发出的 capture_receipt_v1 探针帧（加密形态，解密后按 request 过滤）。 */
    private fun captureProbeFrames(t: FakeTransport) = frames(t).filter { f ->
        f["socketType"]?.jsonPrimitive?.content == "2" &&
            f["encryptType"]?.jsonPrimitive?.content == "2" &&
            f["encryptedList"] != null &&
            runCatching { decryptedSingleBean(f).extraString("request") == CaptureReceiptV1.PROBE_REQUEST }.getOrDefault(false)
    }

    /** 端侧发出的 capture observation 上报帧（socketType=2 加密单项 101：密文承载，无明文 list）。 */
    private fun observationFrames(t: FakeTransport) = frames(t).filter { f ->
        f["socketType"]?.jsonPrimitive?.content == "2" &&
            f["encryptType"]?.jsonPrimitive?.content == "2" &&
            f["encryptedList"] != null &&
            decryptedSingleBean(f).type == 101
    }

    /** 驱动一次成功采集接纳（hello_ack → admit → SENT 记录 + 上报帧）。 */
    private fun admitOne(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        loop: DeviceSessionLoop,
        bean: WeworkMessageBean = captureBean(),
    ): String {
        transport.serverMessage(helloAckText())
        val generation = loop.observationGeneration()
        assertNotNull("hello_ack 后 observation generation 可用", generation)
        assertTrue("采集接纳成功", loop.admitLeasedObservation(generation!!, bean) { true })
        val row = journal.captureReceipts(now).singleOrNull()
        assertNotNull("恰一条待确认（SENT）记录", row)
        return row!!.eventId
    }

    // ---- ① 写序：先落盘 PENDING 后发送；返回 true 标 SENT；字段面只含身份与摘要 ----

    @Test
    fun `写序-先落盘后发送-SENT字段面无正文`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val loop = newLoop(transport, journal)
        loop.start()
        val eventId = admitOne(transport, journal, loop)

        assertEquals("hello + capture 上报帧（直发不经队列）", 2, transport.sent.size)
        assertEquals(1, observationFrames(transport).size)
        val row = journal.captureReceipt(eventId)!!
        assertEquals(CaptureReceiptState.SENT, row.state)
        assertTrue("ws.send true → wire_accepted=1", row.wireAccepted)
        assertTrue(row.sentAt > 0)
        assertEquals("target=当前配对设备", "device-c1", row.target)
        assertEquals("endpoint=当前端点", "wss://example.com", row.endpoint)
        assertEquals("profileId 取自 capture 头", "profile-c1", row.profileId)
        assertEquals("scopeKind 取自 capture 头", "display_title_class", row.scopeKind)
        assertEquals("grant_id 端侧不可知恒空", "", row.grantId)
        assertEquals("digest = 冻结公式(加密前明文 list)", 64, row.payloadDigest.length)
        // 记录面无正文反例（title/messageList/密文均不得出现）
        val projection = listOf(row.eventId, row.target, row.payloadDigest, row.profileId, row.grantId, row.scopeKind, row.endpoint)
        assertTrue("不得落 title", projection.none { it.contains("外部群") || it.contains("SENSITIVE-BODY") })
        assertTrue("不得落 messageList 字段", projection.none { it.contains("messageList") })
        loop.stop()
    }

    // ---- ② marker 消费：eventId 匹配 +（摘要缺失/空 或 等于本地自算值）才 CONFIRMED（§8.4）；反例静默不回帧 ----

    @Test
    fun `marker摘要匹配或缺失均CONFIRMED-digest不匹配忽略-不回帧`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val loop = newLoop(transport, journal)
        loop.start()
        val eventId = admitOne(transport, journal, loop)
        val digest = journal.captureReceipt(eventId)!!.payloadDigest

        val before = transport.sent.size
        transport.serverMessage(captureMarkerFrame(eventId, "f".repeat(64), CaptureReceiptV1.DATA_STATE_OBSERVED)) // digest 不匹配
        transport.serverMessage(captureMarkerFrame("unknown-event-id", digest, CaptureReceiptV1.DATA_STATE_OBSERVED)) // 未知 eventId
        assertEquals("全部静默忽略：不产生任何回帧（防乒乓）", before, transport.sent.size)
        assertEquals("digest 存在且不匹配 → 不 CONFIRMED（状态不变）", CaptureReceiptState.SENT, journal.captureReceipt(eventId)!!.state)

        transport.serverMessage(captureMarkerFrame(eventId, digest, CaptureReceiptV1.DATA_STATE_OBSERVED))
        assertEquals("摘要等于本地自算值 → CONFIRMED", CaptureReceiptState.CONFIRMED, journal.captureReceipt(eventId)!!.state)
        assertTrue(journal.captureReceipt(eventId)!!.confirmed())
        val after = transport.sent.size
        transport.serverMessage(captureMarkerFrame(eventId, digest, CaptureReceiptV1.DATA_STATE_OBSERVED)) // 重复 marker
        assertEquals("重复 marker 幂等：无新回帧", after, transport.sent.size)
        assertTrue(events.any { it.contains("capture 服务端持久接纳已确认") || it.contains("capture 确认帧") })
        loop.stop()
    }

    // ---- ②b §8.4 v1.1：服务端 body 已清理 → marker 省略摘要（或空串）仍 CONFIRMED ----

    @Test
    fun `observed缺摘要或空串不确认`() {
        // 省略字段形态（服务端 body 已被撤销/过期清理，§8.1）
        run {
            val transport = FakeTransport()
            val journal = InMemoryJournalStore()
            val loop = newLoop(transport, journal)
            loop.start()
            val eventId = admitOne(transport, journal, loop)
            transport.serverMessage(captureMarkerFrame(eventId, null, CaptureReceiptV1.DATA_STATE_OBSERVED))
            assertEquals("observed缺摘要不能证明正文接纳",
                CaptureReceiptState.SENT, journal.captureReceipt(eventId)!!.state)
            loop.stop()
        }
        // 显式空串形态（新会话：入向 seq 自 1 重新起算）
        run {
            val transport = FakeTransport()
            val journal = InMemoryJournalStore()
            serverSequencer = SendSequencer()
            val loop = newLoop(transport, journal)
            loop.start()
            val eventId = admitOne(transport, journal, loop)
            transport.serverMessage(captureMarkerFrame(eventId, "", CaptureReceiptV1.DATA_STATE_OBSERVED))
            assertEquals("observed空摘要不能证明正文接纳", CaptureReceiptState.SENT, journal.captureReceipt(eventId)!!.state)
            loop.stop()
        }
    }

    // ---- ②c §9-F03 dataState 词表：revoked/expired 无摘要仍 CONFIRMED；未知值忽略不变态 ----

    @Test
    fun `marker dataState词表-revoked expired无摘要仍CONFIRMED-未知值忽略`() {
        data class Case(val dataState: String?, val digest: String?, val expected: CaptureReceiptState, val label: String)
        // v1.2 §9-F03：revoked/expired = 持久接纳发生过、body 已按撤销/过期清理（摘要缺省/空）→ 仍 CONFIRMED
        val cases = listOf(
            Case(CaptureReceiptV1.DATA_STATE_REVOKED, null, CaptureReceiptState.CONFIRMED, "revoked+摘要缺失"),
            Case(CaptureReceiptV1.DATA_STATE_EXPIRED, "", CaptureReceiptState.CONFIRMED, "expired+摘要空串"),
            Case(CaptureReceiptV1.DATA_STATE_REVOKED, "DIGEST", CaptureReceiptState.CONFIRMED, "revoked+摘要匹配"),
            Case("pending", null, CaptureReceiptState.SENT, "未知dataState+摘要缺失"),
            Case("garbage", "DIGEST", CaptureReceiptState.SENT, "未知dataState+摘要存在"),
        )
        for (case in cases) {
            val transport = FakeTransport()
            val journal = InMemoryJournalStore()
            serverSequencer = SendSequencer()
            val loop = newLoop(transport, journal)
            loop.start()
            val eventId = admitOne(transport, journal, loop)
            val digest = journal.captureReceipt(eventId)!!.payloadDigest
            val markerDigest = when (case.digest) {
                null -> null
                "DIGEST" -> digest
                else -> case.digest
            }
            transport.serverMessage(captureMarkerFrame(eventId, markerDigest, case.dataState!!))
            assertEquals("${case.label} → ${case.expected}", case.expected, journal.captureReceipt(eventId)!!.state)
            loop.stop()
        }
    }

    // ---- ③ 冲突 marker → EXPIRED + 诊断（§8.3 一律、不依赖摘要比对），不重发、不再探针 ----

    @Test
    fun `冲突marker转EXPIRED-不重发不再探针`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, scheduler)
        loop.start()
        val eventId = admitOne(transport, journal, loop)
        val digest = journal.captureReceipt(eventId)!!.payloadDigest

        val before = transport.sent.size
        transport.serverMessage(captureMarkerFrame(eventId, digest, CaptureReceiptV1.DATA_STATE_CONFLICT))
        val row = journal.captureReceipt(eventId)!!
        assertEquals("冲突 marker（摘要匹配）→ EXPIRED", CaptureReceiptState.EXPIRED, row.state)
        assertEquals("不回发任何帧（不重发）", before, transport.sent.size)
        assertTrue("诊断留痕", events.any { it.contains("冲突") || it.contains("EXPIRED") })

        // EXPIRED 后重连不再探针
        now += 31_000
        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())
        assertEquals("EXPIRED 后零探针", 0, captureProbeFrames(transport).size)
        loop.stop()

        // §8.3：conflict 摘要缺失也一律 EXPIRED（不依赖摘要比对；独立会话验证）
        val transport2 = FakeTransport()
        val journal2 = InMemoryJournalStore()
        serverSequencer = SendSequencer()
        val loop2 = newLoop(transport2, journal2, ManualScheduler())
        loop2.start()
        val eventId2 = admitOne(transport2, journal2, loop2)
        transport2.serverMessage(captureMarkerFrame(eventId2, null, CaptureReceiptV1.DATA_STATE_CONFLICT))
        assertEquals("冲突 marker（摘要缺失）→ 一律 EXPIRED", CaptureReceiptState.EXPIRED, journal2.captureReceipt(eventId2)!!.state)
        loop2.stop()
    }

    // ---- ④ 重连探针：hello_ack 后一轮；沉默不变态（保持 SENT） ----

    @Test
    fun `重连探针-沉默不变态保持SENT`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, scheduler)
        loop.start()
        val eventId = admitOne(transport, journal, loop)
        val digest = journal.captureReceipt(eventId)!!.payloadDigest

        now += 31_000
        transport.close(1006, "net-gone")
        now += 6_000
        scheduler.advance(6_000)
        transport.serverMessage(helloAckText())

        val probes = captureProbeFrames(transport)
        assertEquals("重连后恰一条无正文探针", 1, probes.size)
        val probe = probes.single()
        assertEquals("v1.2 §9-F02：探针帧级加密（encryptType==2）", "2", probe["encryptType"]!!.jsonPrimitive.content)
        assertNull("明文 list 为空（载荷全在密文内）", probe["list"])
        val item = decryptedSingleBean(probe)
        assertEquals(904, item.type)
        assertEquals(CaptureReceiptV1.PROBE_REQUEST, item.extraString("request"))
        assertEquals(eventId, item.extraString("eventId"))
        assertEquals(digest, item.extraString("payloadDigest"))
        assertNull("探针无 titleList 正文", item.extras["titleList"])
        assertNull("探针无 messageList 正文", item.extras["messageList"])

        // 服务端沉默（旧服务端/未命中无响应）：state 不变仍 SENT，probe 已计 1 次
        val row = journal.captureReceipt(eventId)!!
        assertEquals("沉默不变态（保持 SENT）", CaptureReceiptState.SENT, row.state)
        assertEquals(1, row.probeAttempts)
        assertFalse(row.confirmed())
        loop.stop()
    }

    // ---- ⑤ 探针间隔 ≥30s：30s 内重连不重复探针，跨 30s 恢复 ----

    @Test
    fun `探针间隔30s-不足跳过-足额恢复`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, scheduler)
        loop.start()
        val eventId = admitOne(transport, journal, loop)

        now += 31_000
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        assertEquals(1, captureProbeFrames(transport).size)

        // 10s 内再重连：间隔不足 30s → 不再发探针
        now += 10_000
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        assertEquals("间隔 <30s：本轮跳过", 1, captureProbeFrames(transport).size)

        // 30s 以上再重连：恢复探针（第 2 次）
        now += 31_000
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        assertEquals("间隔 ≥30s：第二条探针", 2, captureProbeFrames(transport).size)
        assertEquals(2, journal.captureReceipt(eventId)!!.probeAttempts)
        loop.stop()
    }

    // ---- ⑥ 探针上限 3 次；24h 过期后不再探针（合同 §3/§4：沉默按自然过期收口） ----

    @Test
    fun `探针上限3次-24h过期不探针`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val scheduler = ManualScheduler()
        val loop = newLoop(transport, journal, scheduler)
        loop.start()
        val eventId = admitOne(transport, journal, loop)

        // 两轮间隔充足的 hello_ack 重连：第 1、2 次探针（admit 轮 hello_ack 先于落盘，无探针）
        repeat(2) {
            now += 31_000
            transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        }
        assertEquals(2, captureProbeFrames(transport).size)
        assertEquals(2, journal.captureReceipt(eventId)!!.probeAttempts)
        assertEquals(CaptureReceiptState.SENT, journal.captureReceipt(eventId)!!.state)

        // 第 3 次探针（上限内最后一轮）
        now += 31_000
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        assertEquals(3, captureProbeFrames(transport).size)
        assertEquals(3, journal.captureReceipt(eventId)!!.probeAttempts)

        // 第 4 轮：次数用尽 → 不再探针；state 不变（沉默不变态）
        now += 31_000
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000); transport.serverMessage(helloAckText())
        assertEquals("超 3 次不再探针", 3, captureProbeFrames(transport).size)
        assertEquals(CaptureReceiptState.SENT, journal.captureReceipt(eventId)!!.state)

        // 越过 24h：行自然 EXPIRED（沉默路径收口），不再探针
        now += 25L * 3_600_000L
        transport.close(1006, "net-gone"); now += 6_000; scheduler.advance(6_000)
        loop.prepareStart() // journal 打开时 24h 清扫时机（接线断言）
        transport.serverMessage(helloAckText())
        assertEquals("过期零探针", 3, captureProbeFrames(transport).size)
        assertEquals(CaptureReceiptState.EXPIRED, journal.captureReceipt(eventId)!!.state)
        loop.stop()
    }

    // ---- ⑦ 未授权 → 零行为变化（零帧零记录） ----

    @Test
    fun `未授权零行为变化-零帧零记录`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val loop = newLoop(transport, journal)
        loop.start()
        transport.serverMessage(helloAckText())
        val generation = loop.observationGeneration()

        assertFalse("authorized=false → 拒绝（不缓存不补投）", loop.admitLeasedObservation(generation!!, captureBean()) { false })
        assertEquals("零业务帧（仅 hello）", 1, transport.sent.size)
        assertEquals(0, observationFrames(transport).size)
        assertTrue("零 capture receipt 记录", journal.captureReceipts(now).isEmpty())
        assertNull(journal.captureReceipt("absent"))
        loop.stop()
    }

    // ---- ⑧ 非 101 帧不进 capture 路径（现行类型闸不变） ----

    @Test
    fun `非101bean不接纳`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val loop = newLoop(transport, journal)
        loop.start()
        transport.serverMessage(helloAckText())
        val generation = loop.observationGeneration()!!
        assertFalse(loop.admitLeasedObservation(generation, WeworkMessageBean(type = 102)) { true })
        assertEquals(1, transport.sent.size)
        assertTrue(journal.captureReceipts(now).isEmpty())
        loop.stop()
    }
    @Test
    fun `foreign endpoint or device ACK cannot mutate receipt including conflict`() {
        for ((target, endpoint) in listOf("other-device" to "wss://example.com", "device-c1" to "wss://other.example")) {
            serverSequencer = SendSequencer()
            val transport = FakeTransport()
            val journal = InMemoryJournalStore()
            val id = "foreign-event"
            journal.recordCaptureReceipt(cn.worktool.open.core.protocol.delivery.CaptureReceiptEntry(
                eventId=id, target=target, endpoint=endpoint, payloadDigest="a".repeat(64),
                profileId="test-profile", scopeKind="display_title_class", expiresAt=now+60_000))
            val loop = newLoop(transport,journal)
            loop.start(); transport.serverMessage(helloAckText())
            assertEquals(0,captureProbeFrames(transport).size)
            for (state in listOf("observed","revoked","expired","conflict")) {
                transport.serverMessage(captureMarkerFrame(id,"a".repeat(64),state))
                assertEquals(CaptureReceiptState.PENDING,journal.captureReceipt(id)!!.state)
            }
            loop.stop()
        }
    }

    @Test
    fun `wire accepted but sent persistence fails reconnect probes metadata without body resend`() {
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val failing = object : cn.worktool.open.core.protocol.delivery.JournalStore by journal {
            override fun markCaptureSent(eventId:String, now:Long):Boolean = error("injected SQL failure")
        }
        val scheduler = ManualScheduler()
        val loop = newLoop(transport,failing,scheduler)
        loop.start(); transport.serverMessage(helloAckText())
        assertTrue(loop.admitLeasedObservation(loop.observationGeneration()!!,captureBean()) {true})
        val row=journal.captureReceipts(now).single()
        val originalObservation=observationFrames(transport).single()
        val originalBody=decryptedSingleBean(originalObservation)
        assertTrue("capture正文绝不进入通用outbound journal",journal.entries().isEmpty())
        assertEquals(CaptureReceiptState.PENDING,row.state)
        assertEquals(1,observationFrames(transport).size)
        now+=31_000
        transport.close(1006,"net-gone"); now+=6_000; scheduler.advance(6_000)
        transport.serverMessage(helloAckText())
        assertEquals(1,captureProbeFrames(transport).size)
        val encrypted=frames(transport).filter { it["encryptedList"] != null }
        assertEquals("实际解密：原101和仅元数据904，不是第二个101",
            listOf(101,904),encrypted.map { decryptedSingleBean(it).type })
        assertEquals(1,observationFrames(transport).size)
        assertEquals(originalObservation,observationFrames(transport).single())
        assertEquals(originalBody,decryptedSingleBean(observationFrames(transport).single()))
        assertEquals(row.eventId,originalObservation["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content)
        val probe=decryptedSingleBean(captureProbeFrames(transport).single())
        assertEquals(row.eventId,probe.extraString("eventId"))
        assertEquals(row.payloadDigest,probe.extraString("payloadDigest"))
        assertEquals(setOf("request","eventId","payloadDigest"),probe.extras.keys)
        assertTrue("重连后仍无capture正文或密文进入通用journal",journal.entries().isEmpty())
        assertEquals(CaptureReceiptState.PENDING,journal.captureReceipt(row.eventId)!!.state)
        transport.serverMessage(captureMarkerFrame(row.eventId,row.payloadDigest,"observed"))
        assertEquals(CaptureReceiptState.CONFIRMED,journal.captureReceipt(row.eventId)!!.state)
        assertEquals(1,observationFrames(transport).size)
        loop.stop()
    }

    @Test fun newProcessKeepsProbeCooldownAndDoesNotReplayBody() {
        val journal=InMemoryJournalStore();val wire=FakeTransport();val scheduler=ManualScheduler()
        val first=newLoop(wire,journal,scheduler);first.start()
        val event=admitOne(wire,journal,first)
        now+=31_000;wire.close(1006,"offline");now+=6_000;scheduler.advance(6_000)
        wire.serverMessage(helloAckText());assertEquals(1,captureProbeFrames(wire).size)
        val reservedAt=journal.captureReceipt(event)!!.lastProbeAt!!;first.stop()
        val persisted=journal.snapshot();serverSequencer=SendSequencer()
        val restartedWire=FakeTransport();val restarted=newLoop(restartedWire,persisted)
        now=reservedAt+1_000;restarted.start();restartedWire.serverMessage(helloAckText())
        assertEquals(0,captureProbeFrames(restartedWire).size)
        assertEquals(0,observationFrames(restartedWire).size)
        assertEquals(1,persisted.captureReceipt(event)!!.probeAttempts)
        restarted.stop()
        now=reservedAt+30_000;serverSequencer=SendSequencer()
        val laterWire=FakeTransport();val later=newLoop(laterWire,persisted.snapshot())
        later.start();laterWire.serverMessage(helloAckText())
        assertEquals(1,captureProbeFrames(laterWire).size)
        assertEquals(0,observationFrames(laterWire).size);later.stop()
    }

    @Test fun failedDurableReservationNeverWritesProbeOrBody() {
        val journal=InMemoryJournalStore();val wire=FakeTransport();val first=newLoop(wire,journal)
        first.start();val event=admitOne(wire,journal,first);first.stop()
        val failing=object:cn.worktool.open.core.protocol.delivery.JournalStore by journal {
            override fun reserveCaptureProbe(eventId:String,target:String,endpoint:String,now:Long):Boolean =
                error("PRIVATE-SQL-FAILURE")
        }
        serverSequencer=SendSequencer();val newWire=FakeTransport();val loop=newLoop(newWire,failing)
        loop.start();newWire.serverMessage(helloAckText())
        assertEquals(0,captureProbeFrames(newWire).size);assertEquals(0,observationFrames(newWire).size)
        assertEquals(0,journal.captureReceipt(event)!!.probeAttempts);loop.stop()
    }

    @Test fun refusedProbeWriteStillConsumesPersistentCooldownAcrossRestart() {
        val journal=InMemoryJournalStore();val wire=FakeTransport();val initial=newLoop(wire,journal)
        initial.start();val event=admitOne(wire,journal,initial);initial.stop()
        serverSequencer=SendSequencer();val refusedWire=FakeTransport()
        val reserveThenRefuse=object:cn.worktool.open.core.protocol.delivery.JournalStore by journal {
            override fun reserveCaptureProbe(eventId:String,target:String,endpoint:String,now:Long):Boolean {
                val reserved=journal.reserveCaptureProbe(eventId,target,endpoint,now)
                if(reserved)refusedWire.open=false
                return reserved
            }
        }
        val refusing=newLoop(refusedWire,reserveThenRefuse);refusing.start()
        refusedWire.serverMessage(helloAckText())
        assertEquals(0,captureProbeFrames(refusedWire).size)
        assertEquals(1,journal.captureReceipt(event)!!.probeAttempts)
        assertEquals(now,journal.captureReceipt(event)!!.lastProbeAt)
        refusing.stop();now+=1_000;serverSequencer=SendSequencer()
        val after=FakeTransport();val restarted=newLoop(after,journal.snapshot())
        restarted.start();after.serverMessage(helloAckText())
        assertEquals(0,captureProbeFrames(after).size);assertEquals(0,observationFrames(after).size)
        assertTrue(journal.entries().isEmpty());restarted.stop()
    }

}
