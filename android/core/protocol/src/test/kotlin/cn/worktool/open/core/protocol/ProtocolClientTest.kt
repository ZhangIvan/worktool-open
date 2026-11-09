/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.delivery.JournalState
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.session.FrameVerifier
import cn.worktool.open.core.protocol.transport.FakeTransport
import cn.worktool.open.core.protocol.transport.ManualScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ProtocolClient 门面接线测试（V2Session 全链路：hello → 上报帧 → 对端整链验签；
 * 入向帧 → onCommand）。传输用 fake（网络栈冒烟见 OkHttpSmokeTest）。
 */
class ProtocolClientTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val credentials = DeviceCredentials(
        deviceId = "device-9f2c7b41",
        deviceTokenHex = tokenHex,
        tokenVersion = 1,
        wsPath = "/api/v2/device-sessions/5f0f6e58-7a9b-4c1d-8e2f-3a4b5c6d7e80",
    )

    /** hello_ack 独立控制帧（与设备同 token 签名；seq=1，空载荷 digest）。 */
    private fun helloAckText(now: Long): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "4c8e2a6f1b9d7305e8a4c2f6d0b3a917"
        val hmac = FrameAuth.hmacHex(Hex.decode(tokenHex), "", eventId, 1, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", buildJsonObject {
                    put("ver", 2); put("ts", now); put("nonce", nonce); put("hmac", hmac)
                    put("seq", 1); put("eventId", eventId); put("commandId", ""); put("tokenVersion", 1)
                })
            },
        )
    }

    @Test
    fun `V2Session-hello 首帧与上报帧可被对端整链验签`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        var now = 1_793_613_604_000L

        val session = ProtocolClient.V2Session(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = scheduler,
            clock = { now },
            capabilities = ProtocolClient.Capabilities(
                clientVersion = "0.1.0",
                encryptTypeMax = 2,
                commands = listOf(203, 204),
            ),
            lastEpoch = { journal.appliedEpoch() },
            lastReceivedSeq = { 0L },
            onCommand = { _, _, _ -> },
            onRejected = { },
            transportFactory = FakeTransport.Factory(transport),
        )
        session.start()

        // hello 首帧（seq=1）
        val hello = Json.parseToJsonElement(transport.sent.first()).jsonObject
        assertEquals("hello", hello["type"]!!.jsonPrimitive.content)
        assertEquals(1L, hello["meta"]!!.jsonObject["seq"]!!.jsonPrimitive.content.toLong())

        // 上报帧经 AtLeastOnce 队列（先落盘）发送（seq=2）
        now += 1_000
        val sent = session.sendReport(
            WeworkMessageBean(type = MessageTypes.TYPE_RECEIVE_MESSAGE_LIST, roomType = 2, textType = 1),
        )
        assertTrue(sent)
        assertEquals(1, journal.entries().size) // 先落盘语义
        // journal 条目 = 帧自身 eventId（服务端按 eventId 幂等去重）
        val reportMeta = Json.parseToJsonElement(transport.sent[1]).jsonObject["meta"]!!.jsonObject
        assertEquals(reportMeta["eventId"]!!.jsonPrimitive.content, journal.entries().first().eventId)
        assertEquals(2, transport.sent.size)

        // 对端（服务端同构）验签：hello（空载荷帧，HMAC 直接复算 + schema 校验）与
        // 上报帧（信封形态走 FrameVerifier 整链）
        val helloMeta = hello["meta"]!!.jsonObject
        val helloValid = cn.worktool.open.core.protocol.validation.SessionHelloValidator.validate(hello)
        assertTrue("hello schema: $helloValid", helloValid.isEmpty())
        val helloHmacOk = cn.worktool.open.core.protocol.crypto.FrameAuth.verifyHmac(
            Hex.decode(tokenHex),
            helloMeta["hmac"]!!.jsonPrimitive.content,
            "", helloMeta["eventId"]!!.jsonPrimitive.content,
            helloMeta["seq"]!!.jsonPrimitive.content.toLong(),
            helloMeta["ts"]!!.jsonPrimitive.content.toLong(),
            helloMeta["nonce"]!!.jsonPrimitive.content,
            cn.worktool.open.core.protocol.crypto.FrameAuth.payloadDigestOfList(null),
        )
        assertTrue("hello 帧逐字节验签", helloHmacOk)
        val serverVerifier = FrameVerifier(
            codec = EnvelopeCodec(),
            deviceToken = { Hex.decode(tokenHex) },
            tokenVersion = { 1 },
            crypto = null,
            clock = { now },
            // 服务端计数器已消费 hello（seq=1，python 规范客户端 send_hello 同款
            // in_seq=1 预置）→ 上报帧期望 seq=2（hello 后帧连续 +1，spec §5.4.2）
            sequencer = cn.worktool.open.core.protocol.session.SessionSequencer().apply { resetForReconnect(1) },
        )
        val v2 = serverVerifier.verify(transport.sent[1])
        assertTrue("上报帧验签: $v2", v2 is FrameVerifier.Verification.Accepted)
        assertEquals(1, journal.entries().count { it.state == JournalState.DONE }) // 发送成功即 DONE（H1：不再依赖 ack）
        session.stop()
    }

    @Test
    fun `V2Session-入向帧验签通过回调 onCommand`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val now = 1_793_613_604_000L
        val received = mutableListOf<Int>()

        val session = ProtocolClient.V2Session(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = null,
            scheduler = scheduler,
            clock = { now },
            capabilities = ProtocolClient.Capabilities("0.1.0", 2, listOf(203)),
            onCommand = { frame, _, dup -> if (!dup) received.add(frame.list.first().type) },
            onRejected = { },
            transportFactory = FakeTransport.Factory(transport),
        )
        session.start()

        // 服务端下发：seq=1 指令帧（用对端构造器同构生成）
        val serverBuilder = cn.worktool.open.core.protocol.session.FrameBuilder(
            codec = EnvelopeCodec(),
            deviceToken = { Hex.decode(tokenHex) },
            tokenVersion = { 1 },
            crypto = null,
            clock = { now },
            sequencer = cn.worktool.open.core.protocol.session.SendSequencer(),
        )
        val command = serverBuilder.build(
            socketType = 2,
            commandId = "c1d2e3f4-a5b6-4c7d-8e9f-0a1b2c3d4e5f",
            apiSend = 1,
            list = listOf(WeworkMessageBean(type = 203, roomType = 1)),
        )
        transport.serverMessage(command.text)
        assertEquals(listOf(203), received)
        session.stop()
    }

    @Test
    fun `V2Session-断线重连 flushPending 重放帧按同 eventId 重建`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        var now = 1_793_613_604_000L

        val session = ProtocolClient.V2Session(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = journal,
            scheduler = scheduler,
            clock = { now },
            capabilities = ProtocolClient.Capabilities("0.1.0", 2, listOf(203)),
            lastEpoch = { journal.appliedEpoch() },
            lastReceivedSeq = { 0L },
            onCommand = { _, _, _ -> },
            onRejected = { },
            transportFactory = FakeTransport.Factory(transport),
        )
        session.start()
        // H1 DONE 化后重放语义：只有**发送失败**的条目才留在 journal 待重放——
        // 先断线再入队（发送失败 → 条目保持未完成），重连 flushPending 补发。
        transport.close(1006, "net-gone")
        // 结果回执(seq=2，经 AtLeastOnce 先落盘；发送失败不上网)
        assertTrue(session.sendExecResult("cmd-replay", WeworkMessageBean(type = 203, errorCode = 0)))
        assertEquals(1, journal.entries().size)
        assertTrue(
            "发送失败条目保持未完成（待重放）",
            journal.entries().single().state != JournalState.DONE,
        )
        // 固化帧文本 = journal 落盘内容（首投未上网，原样文本仅存 journal）
        val original = Json.parseToJsonElement(journal.entries().single().frameText).jsonObject
        val origMeta = original["meta"]!!.jsonObject

        // 断线 60s（越过 ts±30s 与 nonce 5min 窗口）→ 重连：hello seq 恒 1（计数器
        // 在构造 hello 前复位）。2026-11-09 503 闭环修复：业务帧 flush 已移至
        // hello_ack 之后——连接打开（onConnected）不再直接 flush 业务队列，握手未
        // 完成前零业务帧。
        now += 60_000
        scheduler.advance(10_000) // 退避重连触发（greeting → onConnected；不 flush）
        assertEquals("hello_ack 前零业务帧（hello + 重连 hello = 2）", 2, transport.sent.size)

        // hello_ack（会话建立）→ 此后才恢复业务发送（flushPending 重放）
        transport.serverMessage(helloAckText(now))

        assertEquals("hello + 重连 hello + 重放帧 = 3 帧", 3, transport.sent.size)
        val hello2 = Json.parseToJsonElement(transport.sent[1]).jsonObject
        assertEquals(1L, hello2["meta"]!!.jsonObject["seq"]!!.jsonPrimitive.content.toLong())
        val rebuilt = Json.parseToJsonElement(transport.sent[2]).jsonObject
        val rebuiltMeta = rebuilt["meta"]!!.jsonObject

        assertEquals("重放帧 eventId 须与原帧一致（§5.4.3 去重键）", origMeta["eventId"]!!, rebuiltMeta["eventId"]!!)
        assertEquals("载荷逐值一致（同 payloadDigest）", original["list"]!!, rebuilt["list"]!!)
        assertTrue(
            "nonce 须新鲜",
            origMeta["nonce"]!!.jsonPrimitive.content != rebuiltMeta["nonce"]!!.jsonPrimitive.content,
        )
        assertEquals("重放帧 seq = hello(1) 后下一帧序", 2L, rebuiltMeta["seq"]!!.jsonPrimitive.content.toLong())
        assertTrue(
            "重放帧 HMAC 按新信封重算",
            cn.worktool.open.core.protocol.crypto.FrameAuth.verifyHmac(
                Hex.decode(tokenHex),
                rebuiltMeta["hmac"]!!.jsonPrimitive.content,
                "cmd-replay",
                rebuiltMeta["eventId"]!!.jsonPrimitive.content,
                2L, now,
                rebuiltMeta["nonce"]!!.jsonPrimitive.content,
                cn.worktool.open.core.protocol.crypto.FrameAuth.payloadDigestOfList(rebuilt["list"]),
            ),
        )
        session.stop()
    }

    @Test
    fun `V2Session-鉴权失败帧触发 onRejected 并断连`() {        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val now = 1_793_613_604_000L
        val rejectedRules = mutableListOf<String>()

        val session = ProtocolClient.V2Session(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = null,
            journal = null,
            scheduler = scheduler,
            clock = { now },
            capabilities = ProtocolClient.Capabilities("0.1.0", 2, listOf(203)),
            onCommand = { _, _, _ -> },
            onRejected = { rejectedRules.add(it.rule) },
            transportFactory = FakeTransport.Factory(transport),
        )
        session.start()

        // 非法 JSON → 4400 → onRejected + 断连
        transport.serverMessage("!!!not-json!!!")
        assertEquals(listOf("format"), rejectedRules)
        // stop 已由门面自动执行（鉴权类失败关闭会话）；FakeTransport.open == false
        assertTrue(!transport.open)
    }
    private fun durableSession(journal: InMemoryJournalStore, transport: FakeTransport, now: Long): ProtocolClient.V2Session =
        ProtocolClient.V2Session(credentials, "wss://example.com", null, journal, ManualScheduler(), { now },
            ProtocolClient.Capabilities("fixture", 0, listOf(503)), onCommand = { _, _, _ -> },
            onRejected = {}, transportFactory = FakeTransport.Factory(transport))

    @Test
    fun `durable503 send false has no replayable payload and old pending503 remains held`() {
        val now = 1_793_613_604_000L
        for (result in listOf(false, true)) {
            val journal = InMemoryJournalStore()
            val transport = FakeTransport()
            val session = durableSession(journal, transport, now)
            session.start(); transport.serverMessage(helloAckText(now))
            val generation = session.queryOutputGeneration()
            transport.open = false // WS authority still OPEN; transport rejects the single send
            var identityPersisted = false
            val persist: (String, String) -> Unit = { event, digest ->
                identityPersisted = journal.recordQuery503Receipt(cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry(
                    "durable", if(result) cn.worktool.open.core.protocol.delivery.Query503Phase.RESULT else cn.worktool.open.core.protocol.delivery.Query503Phase.BODY,
                    event, digest, credentials.deviceId, "wss://example.com", now, now + 86_400_000))
            }
            val sent = if(result) session.sendDurableQuery503Result(generation, "durable", WeworkMessageBean(type=503), persist)
                else session.sendDurableQuery503Body(generation, "durable", WeworkMessageBean(type=503), persist)
            assertTrue(identityPersisted); assertTrue(sent != null && !sent.wireAccepted)
            assertTrue(journal.entries().isEmpty())
            assertTrue(!session.canPublishQueryOutput(generation))
            session.stop()
            // Seed an old failed 503 frame from the preceding implementation, plus
            // an ordinary message whose established retry semantics must survive.
            val old = cn.worktool.open.core.protocol.session.FrameBuilder(EnvelopeCodec(), { credentials.deviceToken }, { 1 }, clock={now}, sequencer=cn.worktool.open.core.protocol.session.SendSequencer())
            for (type in listOf(503, 101)) {
                val frame=old.build(socketType=2,commandId="old-$type",list=listOf(WeworkMessageBean(type=type)))
                journal.append(cn.worktool.open.core.protocol.delivery.JournalEntry(frame.eventId,frame.text,now,JournalState.INFLIGHT,1))
            }
            val nextTransport=FakeTransport(); val next=durableSession(journal,nextTransport,now)
            next.start();nextTransport.serverMessage(helloAckText(now))
            assertEquals(2,nextTransport.sent.size) // hello + ordinary101, never durable or old503
            assertTrue(journal.query503Receipts(now).single().confirmedAt==0L)
            assertTrue(next.sendQuery503ReceiptProbe("durable",sent!!.eventId,if(result) cn.worktool.open.core.protocol.delivery.Query503Phase.RESULT else cn.worktool.open.core.protocol.delivery.Query503Phase.BODY,sent.payloadDigest))
            assertEquals(3,nextTransport.sent.size)
            assertTrue(nextTransport.sent.last().contains("query503_receipt_v1"))
            next.stop()
        }
    }

    @Test
    fun `durable result requires original ready generation and rechecks after persistence`() {
        val now=1_793_613_604_000L;val journal=InMemoryJournalStore();val transport=FakeTransport()
        val session=durableSession(journal,transport,now)
        session.start();var persisted=0
        var gen=session.queryOutputGeneration()
        assertTrue(session.sendDurableQuery503Result(gen,"not-ready",WeworkMessageBean(type=503)){_,_->persisted++}==null)
        transport.serverMessage(helloAckText(now));gen=session.queryOutputGeneration()
        assertTrue(session.sendDurableQuery503Result(gen-1,"old-generation",WeworkMessageBean(type=503)){_,_->persisted++}==null)
        assertEquals(0,persisted)
        val sent=session.sendDurableQuery503Result(gen,"stopped-during-save",WeworkMessageBean(type=503)){_,_->persisted++;session.stop()}
        assertTrue(sent!=null && !sent.wireAccepted);assertEquals(1,persisted);assertEquals(1,transport.sent.size)
        assertTrue(session.sendDurableQuery503Result(gen,"stopped",WeworkMessageBean(type=503)){_,_->persisted++}==null)
        assertTrue(!session.sendQuery503ReceiptProbe("stopped","event",cn.worktool.open.core.protocol.delivery.Query503Phase.RESULT,"a".repeat(64)))
    }
    @Test
    fun `old encrypted503 and unknown queued command stay held while known non503 is unchanged`() {
        val now=1_793_613_604_000L;val journal=InMemoryJournalStore()
        val builder=cn.worktool.open.core.protocol.session.FrameBuilder(EnvelopeCodec(),{credentials.deviceToken},{1},clock={now},sequencer=cn.worktool.open.core.protocol.session.SendSequencer())
        journal.recordInboundStart("old-encrypted503",503,1)
        journal.recordInboundStart("old-known101",101,2)
        for(id in listOf("old-encrypted503","old-unknown","old-known101","old-receipt-only")) {
            val built=builder.build(socketType=2,commandId=id,list=listOf(WeworkMessageBean(type=101)))
            // Opaque queued ciphertext is classified from durable local metadata;
            // this fixture tests replay eligibility, not ciphertext decryption.
            val map=Json.parseToJsonElement(built.text).jsonObject.toMutableMap()
            map.remove("list");map["encryptType"]=kotlinx.serialization.json.JsonPrimitive(2)
            map["encryptedList"]=kotlinx.serialization.json.JsonPrimitive("opaque-ciphertext")
            journal.append(cn.worktool.open.core.protocol.delivery.JournalEntry(built.eventId,kotlinx.serialization.json.JsonObject(map).toString(),now,JournalState.INFLIGHT,1))
            if(id=="old-receipt-only") journal.recordQuery503Receipt(cn.worktool.open.core.protocol.delivery.Query503ReceiptEntry(id,
                cn.worktool.open.core.protocol.delivery.Query503Phase.BODY,built.eventId,built.payloadDigest,credentials.deviceId,"wss://example.com",now-100,now-1))
        }
        journal.pruneQuery503Receipts(now) // must not erase the sole opaque503 classification
        val restored=journal.snapshot();val transport=FakeTransport();val session=durableSession(restored,transport,now)
        session.start();transport.serverMessage(helloAckText(now))
        assertEquals(2,transport.sent.size) // hello + known101 only
        assertTrue(transport.sent.last().contains("old-known101"))
        assertEquals(3,restored.entries().count{it.state!=JournalState.DONE})
        assertTrue(restored.query503Receipts(now).isEmpty()) // expired fence never re-enters probes
        session.stop()
    }
    @Test
    fun `durable persistence failure and probe rejection retire transport before ordinary send`() {
        val now=1_793_613_604_000L
        for (failure in listOf("persist", "probe")) {
            val journal=InMemoryJournalStore();val transport=FakeTransport();val session=durableSession(journal,transport,now)
            session.start();transport.serverMessage(helloAckText(now));val generation=session.queryOutputGeneration()
            if(failure=="persist") {
                try {
                    session.sendDurableQuery503Result(generation,"fails-before-send",WeworkMessageBean(type=503)){_,_->throw IllegalStateException("fixture-save-failure")}
                    throw AssertionError("persistence failure swallowed")
                } catch(_:IllegalStateException) { }
                assertTrue(!transport.open) // retirement closes even a physically healthy socket
            } else {
                transport.open=false
                assertTrue(!session.sendQuery503ReceiptProbe("probe-failure","event",cn.worktool.open.core.protocol.delivery.Query503Phase.BODY,"a".repeat(64)))
            }
            val sentBefore=transport.sent.size
            session.sendReport(WeworkMessageBean(type=101),commandId="ordinary")
            assertEquals(sentBefore,transport.sent.size)
            assertTrue(!session.canPublishQueryOutput(generation))
            assertTrue(session.reconnectAttempts()>0)
            session.stop()
        }
    }
}
