/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.delivery.JournalState
import cn.worktool.open.core.protocol.transport.Cancellable
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reconnect must not replay completed results. Historical unsafe expectations are
 * archived in independent-takeover evidence; pending queue contract is retained. */
class TerminalReceiptResendTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private val credentials = DeviceCredentials(
        deviceId = "device-w2e",
        deviceTokenHex = tokenHex,
        tokenVersion = 1,
        wsPath = "/api/v2/device-sessions/w2e-tail-loss",
    )
    private var now = 1_793_613_604_000L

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
                    override fun cancel() {
                        synchronized(lock) { cancelled.add(id) }
                    }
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
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            if (open) {
                open = false
                listener?.onClosed(code, reason)
            }
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private var helloAckCount = 0

    /** hello_ack（seq 每连接恒 1；每次唯一 nonce——冻结入站 nonce 5min 去重规则）。 */
    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() })
        val seq = 1L // 每连接自 1 起算（测试装配 lastReceivedSeq 恒 0 → 重连期望复位为 1）
        val hmac = FrameAuth.hmacHex(token, "", eventId, seq, now, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            kotlinx.serialization.json.buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", now)
                put("resumeFromSeq", seq.toInt())
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", kotlinx.serialization.json.buildJsonObject {
                    put("ver", 2); put("ts", now); put("nonce", nonce); put("hmac", hmac)
                    put("seq", seq); put("eventId", eventId); put("commandId", ""); put("tokenVersion", 1)
                })
            },
        )
    }

    private fun newSession(
        transport: FakeTransport,
        scheduler: ManualScheduler,
        journal: InMemoryJournalStore?,
        onCommand: (V2Frame, kotlinx.serialization.json.JsonElement, Boolean) -> Unit = { _, _, _ -> },
        onTransportEvent: ((String) -> Unit)? = null,
    ): ProtocolClient.V2Session = ProtocolClient.V2Session(
        credentials = credentials,
        baseUrl = "wss://example.com",
        sessionCrypto = null,
        journal = journal,
        scheduler = scheduler,
        clock = { now },
        capabilities = ProtocolClient.Capabilities("0.1.0", 2, listOf(203)),
        lastEpoch = { journal?.appliedEpoch() ?: 0L },
        lastReceivedSeq = { 0L },
        onCommand = onCommand,
        onRejected = { },
        transportFactory = FakeTransport.Factory(transport),
        onTransportEvent = onTransportEvent,
    )

    private fun frames(t: FakeTransport): List<kotlinx.serialization.json.JsonObject> =
        synchronized(t.sent) { t.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

    /** 出向 socketType=3 且 meta.commandId 匹配的终态回执帧。 */
    private fun terminalFrames(t: FakeTransport, commandId: String) = frames(t).filter {
        it["socketType"]?.jsonPrimitive?.content == MessageTypes.SOCKET_RAW_CONFIRM.toString() &&
            it["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content == commandId
    }


    @Test
    fun `completed result variants never automatically resend on reconnect`() {
        for (type in listOf(203, 502, 503, 508, 514)) for (withJournal in listOf(false, true)) {
            val transport = FakeTransport()
            val scheduler = ManualScheduler()
            val journal = if (withJournal) InMemoryJournalStore() else null
            val session = newSession(transport, scheduler, journal)
            session.start()
            transport.serverMessage(helloAckText())
            val id = "completed-$type-$withJournal"
            assertTrue(session.sendExecResult(id, WeworkMessageBean(type = type, errorCode = 0,
                extras = mapOf("syntheticPrivateBody" to kotlinx.serialization.json.JsonPrimitive("must-not-replay")))))
            val original = terminalFrames(transport, id).single()
            repeat(2) {
                transport.close(1006, "tail-loss")
                now += 60_000
                scheduler.advance(10_000)
                // No completed result before or after authenticated hello_ack.
                assertEquals(listOf(original), terminalFrames(transport, id))
                transport.serverMessage(helloAckText())
                assertEquals(listOf(original), terminalFrames(transport, id))
            }
            if (journal != null) assertEquals(JournalState.DONE, journal.entries().single().state)
            session.stop()
        }
    }

    // ---- ② 回执 echo 观测后停止补发；未知/空 commandId 无副作用 ----

    @Test
    fun `回执echo观测后不再补发-确认口无副作用`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        val session = newSession(transport, scheduler, journal)
        session.start()
        transport.serverMessage(helloAckText())
        assertTrue(session.sendExecResult("cmd-w2e-2", WeworkMessageBean(type = 203, errorCode = 0)))
        assertEquals(1, terminalFrames(transport, "cmd-w2e-2").size)

        // 服务端回执 echo 已被上层（DeviceSessionLoop 回执消费分支）观测 → 标记确认
        session.confirmExecResultReceipt("cmd-w2e-2")
        // 确认口边界：未知/空 commandId 无副作用
        session.confirmExecResultReceipt("cmd-unknown")
        session.confirmExecResultReceipt("")

        transport.close(1006, "normal-break")
        now += 60_000
        scheduler.advance(10_000)
        transport.serverMessage(helloAckText())
        assertEquals("echo 已观测（服务端已持久该终态）→ 重连不补发", 1, terminalFrames(transport, "cmd-w2e-2").size)
        session.stop()
    }

    // ---- ③ 首投失败（journal 未 DONE）：不经直连补发，flushPending 重放唯一（不双发） ----

    @Test
    fun `首投失败终态-flushPending重放唯一-不双发`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        val session = newSession(transport, scheduler, journal)
        session.start()
        transport.serverMessage(helloAckText())
        transport.close(1006, "offline-before-send")
        // 断线期入队：ws.send false → 条目未 DONE（wireAccepted=false）
        assertTrue(session.sendExecResult("cmd-w2e-3", WeworkMessageBean(type = 203, errorCode = 1)))
        assertTrue(journal.entries().single().state != JournalState.DONE)

        now += 60_000
        scheduler.advance(10_000)
        transport.serverMessage(helloAckText())

        val terminals = terminalFrames(transport, "cmd-w2e-3")
        assertEquals("journal 重放恰好一帧（W2E 直连补发不叠加 → 不双发）", 1, terminals.size)
        assertEquals(
            "重放帧 eventId = 原帧 eventId",
            journal.entries().single().eventId,
            terminals.single()["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content,
        )
        session.stop()
    }

    @Test
    fun `reconnect keeps explicit 503 metadata only probe without completed result replay`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        val session = newSession(transport, scheduler, journal)
        session.start()
        transport.serverMessage(helloAckText())
        assertTrue(session.sendExecResult("completed-query", WeworkMessageBean(type = 503, errorCode = 0)))
        transport.close(1006, "disconnect")
        now += 60_000
        scheduler.advance(10_000)
        assertTrue(!session.sendQuery503ReceiptProbe("completed-query", "original-body-event",
            cn.worktool.open.core.protocol.delivery.Query503Phase.BODY, "a".repeat(64)))
        transport.serverMessage(helloAckText())
        assertTrue(session.sendQuery503ReceiptProbe("completed-query", "original-body-event",
            cn.worktool.open.core.protocol.delivery.Query503Phase.BODY, "a".repeat(64)))
        val probe = frames(transport).last()["list"]!!.let {
            (it as kotlinx.serialization.json.JsonArray).single().jsonObject
        }
        assertEquals(setOf("type", "request", "eventId", "phase", "payloadDigest"), probe.keys)
        assertEquals("query503_receipt_v1", probe["request"]!!.jsonPrimitive.content)
        assertEquals("original-body-event", probe["eventId"]!!.jsonPrimitive.content)
        assertEquals(1, terminalFrames(transport, "completed-query").size)
        assertEquals(1, journal.entries().size)
        session.stop()
    }

}
