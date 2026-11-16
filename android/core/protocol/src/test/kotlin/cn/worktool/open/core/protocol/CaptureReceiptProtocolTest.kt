/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.CaptureReceiptEntry
import cn.worktool.open.core.protocol.delivery.CaptureReceiptState
import cn.worktool.open.core.protocol.delivery.CaptureReceiptV1
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.transport.FakeTransport
import cn.worktool.open.core.protocol.transport.ManualScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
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
 * capture_receipt_v1 协议层行为（C1 合同 §1/§3）：
 * - **先落盘 PENDING 后 ws.send 写序**（beforeWire 回调时该帧尚未上网）；
 * - 摘要 = 冻结公式 SHA256("incoming-text-snapshot-v1:"+加密前同一明文单 item JSON（无外层数组）)
 *   （旁路串与解密 list 中唯一 item 的原始序列化逐字节一致）；
 * - beforeWire 落盘失败 → 不上网（fail-closed）+ 退役该连接代次；
 * - 无 beforeWire（缺省）既有路径零变化；
 * - 904 探针帧形状（socketType=2、request=capture_receipt_v1、无 capture 正文）。
 */
class CaptureReceiptProtocolTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val credentials = DeviceCredentials(
        deviceId = "device-c1",
        deviceTokenHex = tokenHex,
        tokenVersion = 1,
        wsPath = "/api/v2/device-sessions/c1",
    )
    private val codec = EnvelopeCodec()
    private val crypto: SessionCrypto = SessionCrypto.fromSharedSecret(ByteArray(32) { 3 }, "sess-c1")

    private fun captureBean(title: String = "研发群"): WeworkMessageBean = WeworkMessageBean(
        type = 101,
        roomType = 1,
        extras = mapOf(
            "titleList" to kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(title))),
            "capture" to buildJsonObject {
                put("version", 1); put("semantics", "visible_incoming_text_snapshot")
                put("scopeKind", "display_title_class"); put("profileId", "profile-c1")
                put("profileHash", "ab".repeat(32)); put("appVersion", "test(1)"); put("observedAt", 42L)
            },
        ),
    )

    private fun helloAckText(now: Long): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "4c8e2a6f1b9d7305e8a4c2f6d0b3a917"
        val hmac = FrameAuth.hmacHex(Hex.decode(tokenHex), "", eventId, 1, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack"); put("serverTime", now); put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
                put("meta", buildJsonObject {
                    put("ver", 2); put("ts", now); put("nonce", nonce); put("hmac", hmac)
                    put("seq", 1); put("eventId", eventId); put("commandId", ""); put("tokenVersion", 1)
                })
            },
        )
    }

    private fun newSession(
        transport: FakeTransport,
        journal: InMemoryJournalStore,
        now: Long,
    ): ProtocolClient.V2Session {
        val session = ProtocolClient.V2Session(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = crypto,
            journal = journal,
            scheduler = ManualScheduler(),
            clock = { now },
            capabilities = ProtocolClient.Capabilities("fixture-c1", 2, listOf(101)),
            onCommand = { _, _, _ -> },
            onRejected = { },
            transportFactory = FakeTransport.Factory(transport),
        )
        session.start()
        transport.serverMessage(helloAckText(now))
        return session
    }

    @Test
    fun genericReportRefusesCaptureWithoutConsumingTheConnection() {
        val now = 1_793_700_000_000L
        val transport = FakeTransport()
        val session = newSession(transport, InMemoryJournalStore(), now)
        assertFalse(session.sendReport(captureBean(), encrypt = true))
        assertFalse(session.sendReport(WeworkMessageBean(type = 101, subMessageList = emptyList())))
        assertEquals(1, transport.sent.size)
        assertTrue(session.sendReport(WeworkMessageBean(type = 101)))
        assertEquals(2, transport.sent.size)
        session.stop()
    }

    private fun receipt(digest: String, eventId: String, now: Long): CaptureReceiptEntry =
        CaptureReceiptEntry(
            eventId = eventId, target = credentials.deviceId, payloadDigest = digest,
            profileId = "profile-c1", grantId = "", scopeKind = "display_title_class",
            endpoint = "wss://example.com", expiresAt = now + CaptureReceiptV1.RECORD_TTL_MILLIS,
        )

    @Test
    fun `先落盘 PENDING 后上网-发送返回后标记 SENT`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val generation = session.queryOutputGeneration()

        val bean = captureBean()
        var framesBeforePersist = -1
        var capturedEvent: String? = null
        var capturedDigest: String? = null
        val accepted = session.sendCapturedObservation(generation, bean, { true }) { eventId, digest ->
            framesBeforePersist = transport.sent.size // 此时只允许 hello（本帧尚未上网）
            capturedEvent = eventId
            capturedDigest = digest
            journal.recordCaptureReceipt(receipt(digest, eventId, now))
        }
        assertTrue(accepted)
        val eventId = capturedEvent
        assertNotNull("beforeWire 必须以帧 eventId 调用", eventId)
        assertEquals("写序：落盘时 ws.send 尚未发生（sent 只有 hello）", 1, framesBeforePersist)
        assertEquals("发送成功后帧上网", 2, transport.sent.size)
        assertEquals(CaptureReceiptState.PENDING, journal.captureReceipt(eventId!!)!!.state)

        // 调用方（DeviceSessionLoop 写序）发送返回 true 后标记 SENT
        assertTrue(journal.markCaptureSent(eventId, now + 1))
        val row = journal.captureReceipt(eventId)!!
        assertEquals(CaptureReceiptState.SENT, row.state)
        assertTrue(row.wireAccepted)
        session.stop()
    }

    @Test
    fun `摘要公式-旁路串与加密输入逐字节一致`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val generation = session.queryOutputGeneration()

        val bean = captureBean(title = "标题<含>&U+2028\u2029")
        // v1.2 §9-F01：摘要输入 = 单 capture item 串（无数组包装）
        val expectedItem = codec.listElement(listOf(bean)).single().toString()
        var digestFromHook: String? = null
        var eventIdFromHook: String? = null
        assertTrue(session.sendCapturedObservation(generation, bean, { true }) { eventId, digest ->
            digestFromHook = digest
            eventIdFromHook = eventId
            journal.recordCaptureReceipt(receipt(digest, eventId, now))
        })

        // 冻结公式：SHA256("incoming-text-snapshot-v1:"+单 item 明文) hex（golden fixture 口径）
        assertEquals(CaptureReceiptV1.payloadDigestOf(expectedItem), digestFromHook)

        // 口径证明：旁路单 item 串 = 解密密文（JsonArray）单元素的逐字节序列化
        // （服务端 AdmitCapture 摘要输入 = 同一单 item 原始字节，禁止 Marshal 重排）
        val frame = Json.parseToJsonElement(transport.sent.last()).jsonObject
        assertEquals(2, frame["socketType"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, frame["encryptType"]!!.jsonPrimitive.content.toInt())
        val meta = frame["meta"]!!.jsonObject
        val seq = meta["seq"]!!.jsonPrimitive.content.toLong()
        val eventId = meta["eventId"]!!.jsonPrimitive.content
        val ts = meta["ts"]!!.jsonPrimitive.content.toLong()
        assertEquals(eventIdFromHook, eventId)
        val decrypted = crypto.decryptList(
            frame["encryptedList"]!!.jsonPrimitive.content, seq, eventId, ts,
        )
        assertEquals("加密输入 = [单 item]（数组包装）",
            "[$expectedItem]", decrypted.toString())
        assertEquals("摘要口径 = 解密后的单 item（无包装）",
            expectedItem, (decrypted as kotlinx.serialization.json.JsonArray).single().toString())
        // journal 落盘面无正文/密文（摘要之外只有身份）
        val row = journal.captureReceipt(eventId)!!
        assertFalse(row.payloadDigest.contains("标题"))
        assertFalse(row.payloadDigest.contains("encryptedList"))
        session.stop()
    }

    @Test
    fun `beforeWire 落盘失败-不上网并退役连接代次`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val generation = session.queryOutputGeneration()
        val framesBefore = transport.sent.size

        val accepted = session.sendCapturedObservation(generation, captureBean(), { true }) { _, _ ->
            throw IllegalStateException("fixture-persist-failure")
        }
        assertFalse("落盘失败 fail-closed：发送失败", accepted)
        assertEquals("不得上网", framesBefore, transport.sent.size)
        assertFalse("连接代次退役（序列已分配不可复用）", session.canPublishQueryOutput(generation))
        assertTrue(journal.captureReceipts(now).isEmpty())
        session.stop()
    }

    @Test
    fun `无 beforeWire 缺省路径零变化-不落盘记录`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val generation = session.queryOutputGeneration()
        val framesBefore = transport.sent.size

        assertTrue(session.sendCapturedObservation(generation, captureBean(), { true }))
        assertEquals("既有行为：帧上网", framesBefore + 1, transport.sent.size)
        assertEquals("无记账钩子 = 不产生 capture receipt 记录", 0, journal.captureReceipts(now).size)
        assertNull(journal.captureReceipt("absent"))
        session.stop()
    }

    @Test
    fun `发送拒绝时记录保持 PENDING-不标 SENT`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val generation = session.queryOutputGeneration()
        transport.open = false // WS 层拒绝本次发送

        var eventId: String? = null
        val accepted = session.sendCapturedObservation(generation, captureBean(), { true }) { event, digest ->
            eventId = event
            journal.recordCaptureReceipt(receipt(digest, event, now))
        }
        assertFalse(accepted)
        val row = journal.captureReceipt(eventId!!)!!
        assertEquals("发送拒绝：行保持 PENDING（wire_accepted=0），由 24h 清扫收口", CaptureReceiptState.PENDING, row.state)
        assertFalse(row.wireAccepted)
        assertEquals("PENDING can only enter metadata reconciliation, never body resend",
            listOf(row.eventId), journal.captureReceipts(now).map { it.eventId })
        assertTrue("no captured body in generic retry journal", journal.entries().isEmpty())
        session.stop()
    }

    @Test
    fun `探针帧形状-socketType2 加密无 capture 正文`() {
        val now = 1_793_700_000_000L
        val journal = InMemoryJournalStore()
        val transport = FakeTransport()
        val session = newSession(transport, journal, now)
        val digest = "a".repeat(64)
        val originalEvent = "11111111-2222-4333-8444-555555555555"
        journal.recordCaptureReceipt(receipt(digest, originalEvent, now))
        journal.markCaptureSent(originalEvent, now)

        assertTrue(session.sendCaptureReceiptProbe(originalEvent, digest))
        val frame = Json.parseToJsonElement(transport.sent.last()).jsonObject
        assertEquals("socketType=2", 2, frame["socketType"]!!.jsonPrimitive.content.toInt())
        // v1.2 §9-F02：探针帧级加密（encryptType==2，服务端帧级门禁；帧内仍无 capture 正文）
        assertEquals("加密探针（F02）", 2, frame["encryptType"]!!.jsonPrimitive.content.toInt())
        assertNull("明文 list 必须为空（载荷全在密文内）", frame["list"])
        val meta = frame["meta"]!!.jsonObject
        val decrypted = crypto.decryptList(
            frame["encryptedList"]!!.jsonPrimitive.content,
            meta["seq"]!!.jsonPrimitive.content.toLong(),
            meta["eventId"]!!.jsonPrimitive.content,
            meta["ts"]!!.jsonPrimitive.content.toLong(),
        )
        val probe = codec.beans(decrypted).single()
        assertEquals(904, probe.type)
        assertEquals(CaptureReceiptV1.PROBE_REQUEST, probe.extraString("request"))
        assertEquals(originalEvent, probe.extraString("eventId"))
        assertEquals(digest, probe.extraString("payloadDigest"))
        assertNull("探针不携带任何 capture 正文（titleList/messageList）", probe.extras["titleList"])
        assertNull(probe.extras["messageList"])
        // 探针帧自身 meta.eventId 是新帧身份（不冒充原记录 eventId）
        val probeMetaEventId = meta["eventId"]!!.jsonPrimitive.content
        assertFalse(probeMetaEventId == originalEvent)
        session.stop()
    }

    @Test
    fun `FrameBuilder 旁路默认关闭-暴露时单item口径不改序列化输出`() {
        val builder = FrameBuilder(
            codec = codec, deviceToken = { Hex.decode(tokenHex) }, tokenVersion = { 1 },
            crypto = crypto, clock = { 1L }, sequencer = SendSequencer(),
        )
        val bean = captureBean()
        val plain = builder.build(socketType = 2, list = listOf(bean), encrypt = true)
        assertNull("默认不暴露明文旁路", plain.plaintextCaptureItem)

        val exposed = builder.build(socketType = 2, list = listOf(bean), encrypt = true, exposePlaintextList = true)
        // v1.2 §9-F01：旁路 = 单 capture item 串（无数组包装）
        val expected = codec.listElement(listOf(bean)).single().toString()
        assertEquals(expected, exposed.plaintextCaptureItem)
        assertFalse("无数组包装", exposed.plaintextCaptureItem!!.startsWith("["))
        assertEquals("帧文本/协议摘要不受旁路影响（同载荷同 socketType）",
            plain.frame.socketType, exposed.frame.socketType)
        assertEquals(plain.frame.encryptType, exposed.frame.encryptType)
        assertEquals(FrameAuth.payloadDigestOfEncrypted(exposed.frame.encryptedList!!), exposed.payloadDigest)
        assertEquals(64, CaptureReceiptV1.payloadDigestOf(exposed.plaintextCaptureItem!!).length)
    }

    /**
     * F01/F09 双端共享 golden 向量（合同 v1.2 §9-F01 → **v1.3 §10.3 同步**）。
     * 常量**逐字节复制**自服务端 worktree 共享 fixture：
     *   protocol/fixtures/capture-receipt-golden.json（W3 建；v1.3 按 F09 裁决
     * 重生成为 **W2 生产形态字节**——Kotlin 声明键序（itemMessageList 先于
     * nameList；capture 头 version,semantics,scopeKind,… 序）、kotlinx 无 HTML
     * 转义、字面 `<` 锚定与 Go canonical 形态的差异；root 已对
     * fixture / W2 内嵌常量 / 公式重算三方逐字节核验 MATCH，本批以脚本再复核
     * 内嵌常量与 fixture 文件逐字节相等）。
     * plaintext = 加密前单 capture item JSON 原始字节（512 字节、无数组包装/无空白）；
     * expectedDigest = hex(SHA256("incoming-text-snapshot-v1:" + plaintext))。
     */
    @Test
    fun `共享golden向量-摘要公式逐字节对齐`() {
        val plaintext = """{"type":101,"roomType":1,"titleList":["golden-sample-title"],"messageList":[{"sender":0,"textType":1,"itemMessageList":[{"feature":0,"text":"golden < header"},{"feature":2,"text":"golden < final text"}],"nameList":["golden-sample-name"]}],"capture":{"version":1,"semantics":"visible_incoming_text_snapshot","scopeKind":"display_title_class","profileId":"golden-sample-profile","profileHash":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","appVersion":"1.2.3(400)","observedAt":1760000000000}}"""
        val expectedDigest = "48dc0c8fdf1cfd4c2e670be4775dd827a5be593d189c548dc56e980adf555712"
        assertFalse("口径：单 item 串，无最外层数组包装", plaintext.startsWith("["))
        assertTrue("W2 生产形态锚定：字面 < 未被 HTML 转义（v1.3 §10.3）", plaintext.contains("golden < header"))
        assertEquals("W2 公式输出必须与共享 fixture 期望值逐字节一致（F01/F09）",
            expectedDigest, CaptureReceiptV1.payloadDigestOf(plaintext))
    }
}
