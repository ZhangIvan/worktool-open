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

/**
 * W2E（AtLeastOnceQueue 终态尾丢缺口）故障注入回归：
 * 「发送成功即 DONE」（docs/16 H1）的终态回执（socketType=3）在连接断开时可能尾丢
 * （发送缓冲未 flush 到对端）——journal 已 DONE 不再重放 → 服务端永远收不到终态 →
 * ACK 死线后 execution_unknown。修复面（方向 b，零协议改动）：
 * - 重连 hello_ack 后对「出向接纳成功且服务端回执 echo（rememberReceipt 面，socket3
 *   同 commandId 重签回写）未观测」的终态以**同 eventId + 新 nonce/ts/seq + 重算
 *   HMAC** 幂等补发（spec §5.4.3 幂等键；服务端 eventId 去重回原确认/按新结果处理，
 *   双路幂等）；
 * - 回执 echo 观测（confirmExecResultReceipt，DeviceSessionLoop 回执消费分支接线）
 *   后不再补发；
 * - 首投失败（journal 未 DONE）条目不经直连补发——flushPending 重放唯一负责，不双发。
 */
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

    // ---- ① 尾丢主路径：send=true DONE → 断开（对端未收）→ 重连 hello_ack → 同 eventId 幂等补发 ----

    @Test
    fun `终态尾丢-重连hello_ack后同eventId幂等补发`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        val events = mutableListOf<String>()
        val session = newSession(transport, scheduler, journal, onTransportEvent = { events.add(it) })
        session.start()
        transport.serverMessage(helloAckText()) // 会话建立（hello_ack seq=1）

        // 终态回执上网成功（ws.send true → journal DONE，H1）；对端 echo 未到
        assertTrue(session.sendExecResult("cmd-w2e-1", WeworkMessageBean(type = 203, errorCode = 0)))
        val original = terminalFrames(transport, "cmd-w2e-1").single()
        val origMeta = original["meta"]!!.jsonObject
        assertEquals("发送成功即 DONE（H1 不变）", JournalState.DONE, journal.entries().single().state)

        // 故障注入：连接即断——终态帧尾丢（发送缓冲未 flush 到对端），journal 已 DONE 不再重放
        transport.close(1006, "tail-loss")
        now += 60_000 // 越过 ts±30s / nonce 5min 冻结窗口
        scheduler.advance(10_000) // 退避重连 → 新 hello（seq 复位为 1）
        transport.serverMessage(helloAckText()) // 新会话建立 → W2E 补发（先于 flushPending）

        val terminals = terminalFrames(transport, "cmd-w2e-1")
        assertEquals("尾丢终态重连补发恰好一帧", 2, terminals.size)
        val resent = terminals[1]
        val resentMeta = resent["meta"]!!.jsonObject
        assertEquals("补发帧 eventId 与原帧一致（§5.4.3 幂等键）", origMeta["eventId"]!!.jsonPrimitive.content, resentMeta["eventId"]!!.jsonPrimitive.content)
        assertEquals("载荷逐值一致（同 payloadDigest，服务端同 ID 同 digest 幂等回执原确认）", original["list"]!!, resent["list"]!!)
        assertTrue("nonce 须新鲜（原样重发会被冻结入站规则拒收）", origMeta["nonce"]!!.jsonPrimitive.content != resentMeta["nonce"]!!.jsonPrimitive.content)
        assertEquals("补发帧 seq = 重连 hello(1) 后下一帧序", 2L, resentMeta["seq"]!!.jsonPrimitive.content.toLong())
        assertTrue(
            "补发帧 HMAC 按新信封重算（整链可验签）",
            FrameAuth.verifyHmac(
                token,
                resentMeta["hmac"]!!.jsonPrimitive.content,
                "cmd-w2e-1",
                resentMeta["eventId"]!!.jsonPrimitive.content,
                2L, now,
                resentMeta["nonce"]!!.jsonPrimitive.content,
                FrameAuth.payloadDigestOfList(resent["list"]),
            ),
        )
        assertEquals("journal 条目仍单条（不因补发新增/重放）", 1, journal.entries().size)
        assertTrue("补发诊断留痕", events.any { it.contains("W2E 终态回执重连补发") })
        session.stop()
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

    // ---- ④ 补发后再次断开（echo 仍缺席）：下次重连继续补发（at-least-once 不封顶于一次） ----

    @Test
    fun `补发后又断开-echo仍缺席-再次重连继续补发`() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val journal = InMemoryJournalStore()
        val session = newSession(transport, scheduler, journal)
        session.start()
        transport.serverMessage(helloAckText())
        assertTrue(session.sendExecResult("cmd-w2e-4", WeworkMessageBean(type = 203, errorCode = 0)))

        // 第一次尾丢 → 重连补发（帧 2）
        transport.close(1006, "tail-loss-1")
        now += 60_000; scheduler.advance(10_000); transport.serverMessage(helloAckText())
        assertEquals(2, terminalFrames(transport, "cmd-w2e-4").size)

        // 补发帧再次尾丢（echo 仍缺席）→ 再次重连继续补发（同 eventId，第三次上网）
        transport.close(1006, "tail-loss-2")
        now += 60_000; scheduler.advance(10_000); transport.serverMessage(helloAckText())
        val terminals = terminalFrames(transport, "cmd-w2e-4")
        assertEquals("echo 缺席期间每次重连均补发（at-least-once）", 3, terminals.size)
        val ids = terminals.map { it["meta"]!!.jsonObject["eventId"]!!.jsonPrimitive.content }.toSet()
        assertEquals("三次上网同一 eventId（幂等键不变）", 1, ids.size)
        session.stop()
    }
}
