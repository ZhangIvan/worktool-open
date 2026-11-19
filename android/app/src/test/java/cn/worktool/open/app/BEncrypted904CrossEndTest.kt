package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.EnvelopeCodec
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.crypto.X25519
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameVerifier
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.transport.Cancellable
import cn.worktool.open.core.protocol.transport.Scheduler
import cn.worktool.open.core.protocol.transport.TransportListener
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.feature.executor.exec.CommandExecutor
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.runtime.NeverPausedPauseManager
import cn.worktool.open.feature.executor.runtime.UiDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * B 包加密 904 双向链（Kotlin 侧,桥模式）：从桥目录读取 Go 真实加密会话导出的
 * 下行原字节（hello_ack 明文协商确认 + dispatch/904 请求 encryptType=2 原字节），
 * 用**生产派生路径**（X25519(设备临时私钥, 服务端公钥)+HKDF(salt=sessionId)，
 * 与 Go DeriveSessionKey 同构）构造 SessionCrypto，经真实会话入口（FrameVerifier
 * →handleControlPayload）解密消费；dispatch 实际执行落台账后，904 请求触发真实
 * sendJournalReplay——**加密出向帧（encryptType=2）原字节**写回桥目录，供同一
 * Go 活会话回放。负例在 Go 侧（错误密钥/错误会话/跨设备条目）。
 *
 * 输入文件由编排保证在等待窗口内出现（Go 侧先建立加密会话并导出）；真实时钟
 * （两端 ±30s ts 窗口按真实时间运行，桥间隔秒级）。仅合成身份与密钥。
 */
class BEncrypted904CrossEndTest {
    private val codec = EnvelopeCodec()

    private class CountingGetMyInfoExecutor(val clicks: AtomicInteger) : CommandExecutor {
        override val commandType: Int get() = MessageTypes.GET_MY_INFO
        override fun riskLevel(intent: CommandIntent) = cn.worktool.open.feature.executor.risk.RiskLevel.L0
        override fun buildPlan(intent: CommandIntent): ExecutionPlan = ExecutionPlan(
            commandType = commandType,
            riskLevel = cn.worktool.open.feature.executor.risk.RiskLevel.L0,
            target = "synthetic-self",
            paramsSummary = "b-encrypted-ledger",
            steps = listOf(PlanStep("noop-execute", "执行（计数）") { _ ->
                clicks.incrementAndGet()
                StepOutcome.success()
            }),
        )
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

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        val sent = mutableListOf<String>()
        @Volatile var open = false
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            open = true
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            open = false
            listener?.onClosed(code, reason)
        }
        fun serverMessage(text: String) = listener?.onMessage(text)
        class Factory(private val t: FakeTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private class Bridge private constructor(
        val tokenHex: String,
        val deviceId: String,
        val xPrivHex: String,
        val serverPubHex: String,
        val sessionId: String,
        val commandId: String,
        val epoch: Long,
        val helloAck: String,
        val dispatch: String,
        val control904: String,
    ) {
        companion object {
            fun awaitFile(dir: File, name: String, timeoutMs: Long): String {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val f = File(dir, name)
                    if (f.isFile) return f.readText(Charsets.UTF_8)
                    Thread.sleep(250)
                }
                throw AssertionError("bridge input missing within budget: $name")
            }
            fun load(dir: File): Bridge {
                val ctx = Json.parseToJsonElement(awaitFile(dir, "context.json", 150_000)).jsonObject
                fun s(k: String) = ctx[k]!!.jsonPrimitive.content
                return Bridge(
                    tokenHex = s("tokenHex"), deviceId = s("deviceId"),
                    xPrivHex = s("xPrivHex"), serverPubHex = s("serverPubHex"),
                    sessionId = s("sessionId"), commandId = s("commandId"),
                    epoch = s("epoch").toLong(),
                    helloAck = awaitFile(dir, "00-helloack.frame", 30_000),
                    dispatch = awaitFile(dir, "01-dispatch.frame", 30_000),
                    control904 = awaitFile(dir, "02-904.frame", 30_000),
                )
            }
        }
    }

    /** X25519 raw 私钥（32B hex）→ JDK PrivateKey（PKCS#8 RFC 8410 前缀包装）。 */
    private fun importRawPrivate(rawHex: String): java.security.PrivateKey {
        val raw = Hex.decode(rawHex)
        require(raw.size == 32) { "x25519 raw 私钥须 32B" }
        val pkcs8Prefix = Hex.decode("302e020100300506032b656e04220420")
        return X25519.decodePrivatePkcs8(pkcs8Prefix + raw)
    }

    @Test
    fun encrypted904BothDirectionsThroughRealSessionEntries() {
        val dirEnv = System.getenv("WT_B_BRIDGE_DIR")
        assumeNotNull(dirEnv)
        val dir = File(dirEnv!!)
        check(dir.isDirectory) { "bridge dir missing: $dirEnv" }
        // 就绪信号：JVM/测试已运行且即将轮询输入——Go 侧见信号才建立会话，
        // 使会话 45s 读时限只覆盖秒级桥往返（不放宽任何生产时间窗）。
        val ready = File(dir, "kotlin-ready")
        check(ready.createNewFile()) { "refuse stale ready signal" }
        val b = Bridge.load(dir)

        // 生产派生路径：X25519(设备临时私钥, 服务端公钥)+HKDF(salt=sessionId)。
        val crypto = SessionCrypto.derive(
            importRawPrivate(b.xPrivHex), Hex.decode(b.serverPubHex), b.sessionId)

        val transport = FakeTransport()
        val clicks = AtomicInteger()
        val events = mutableListOf<String>()
        val loop = DeviceSessionLoop(
            credentials = DeviceCredentials(
                deviceId = b.deviceId,
                deviceTokenHex = b.tokenHex,
                tokenVersion = 1,
                wsPath = "/api/v2/device-sessions/${b.sessionId}",
            ),
            baseUrl = "wss://synthetic.invalid",
            sessionCrypto = crypto,
            journal = InMemoryJournalStore(),
            scheduler = ImmediateScheduler(),
            clock = { System.currentTimeMillis() },
            registry = ExecutorRegistry.of(CountingGetMyInfoExecutor(clicks)),
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(transport),
            onEvent = { events.add(it) },
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )
        loop.start()
        // 真实会话入口消费 Go 原字节：hello_ack（明文确认）→ dispatch（GCM 解密执行）
        // → 904 请求（GCM 解密触发补报）。
        transport.serverMessage(b.helloAck)
        transport.serverMessage(b.dispatch)
        assertEquals("真实加密 dispatch 被执行一次", 1, clicks.get())
        transport.serverMessage(b.control904)
        assertTrue("904 补报事件缺失: $events", events.any { it.contains("904 补报已入队") })

        // 识别 904 回报帧：加密帧（encryptType=2）不携带 list 字段（listPresent=
        // false），须解密后判型；明文帧沿 P1 形态判 list。
        fun is904Report(obj: kotlinx.serialization.json.JsonObject): Boolean {
            if (obj["socketType"]?.jsonPrimitive?.content != "2") return false
            return if (obj["encryptType"]?.jsonPrimitive?.content == "2") {
                val meta = obj["meta"]!!.jsonObject
                val plain = crypto.decryptList(
                    obj["encryptedList"]!!.jsonPrimitive.content,
                    meta["seq"]!!.jsonPrimitive.content.toLong(),
                    meta["eventId"]!!.jsonPrimitive.content,
                    meta["ts"]!!.jsonPrimitive.content.toLong())
                (plain as? kotlinx.serialization.json.JsonArray)?.any {
                    (it as? kotlinx.serialization.json.JsonObject)?.get("type")
                        ?.jsonPrimitive?.content == "904"
                } == true
            } else {
                obj["list"]?.let { codec.beans(it).any { b -> b.type == MessageTypes.JOURNAL_REPLAY } } == true
            }
        }
        val reports = transport.sent.mapNotNull { text ->
            Json.parseToJsonElement(text).jsonObject.takeIf(::is904Report)
        }
        assertEquals("恰好一次 904 回报", 1, reports.size)
        val report = reports[0]
        // 加密契约:回报帧 encryptType=2、encryptedList 非空、list 为空占位。
        assertEquals("2", report["encryptType"]?.jsonPrimitive?.content)
        val encryptedListHex = report["encryptedList"]?.jsonPrimitive?.content
        assertNotNull("回报帧缺 encryptedList", encryptedListHex)
        assertTrue(
            "加密帧不得携带明文 list",
            report["list"] == null || report["list"].toString() == "[]" ||
                report["list"].toString() == "\"\"",
        )
        val meta = report["meta"]!!.jsonObject
        assertNotNull("回报帧缺 hmac", meta["hmac"])

        // 双向自证（不替代服务端判定，仅锁定导出物形态）：本地解密回报密文应得
        // 到与台账一致的 entries（commandId/epoch/待确认语义）。
        val plain = crypto.decryptList(
            encryptedListHex!!,
            meta["seq"]!!.jsonPrimitive.content.toLong(),
            meta["eventId"]!!.jsonPrimitive.content,
            meta["ts"]!!.jsonPrimitive.content.toLong(),
        )
        val entries = (plain as kotlinx.serialization.json.JsonArray).single().jsonObject["entries"] as kotlinx.serialization.json.JsonArray
        assertEquals(1, entries.size)
        val entry = entries.first().jsonObject
        assertEquals(b.commandId, entry["commandId"]!!.jsonPrimitive.content)
        assertEquals(b.epoch, entry["epoch"]!!.jsonPrimitive.content.toLong())
        assertEquals("", entry["outcome"]!!.jsonPrimitive.content)

        // 原字节导出（FakeTransport.send 收到的原样字符串，不重排不重签）。
        val original = transport.sent.last { text -> is904Report(Json.parseToJsonElement(text).jsonObject) }
        val out = File(dir, "03-up-904.frame")
        check(out.createNewFile()) { "refuse stale bridge export: 03-up-904.frame" }
        out.writeText(original, Charsets.UTF_8)
        loop.stop()

        // 负例（Kotlin 侧，同方法尾以保证执行顺序）：错误密钥派生的 crypto 对 Go
        // 密文解密必失败（AEADBadTag）。
        val wrongCrypto = SessionCrypto.derive(
            importRawPrivate("11".repeat(32)), Hex.decode(b.serverPubHex), b.sessionId)
        val control = Json.parseToJsonElement(b.control904).jsonObject
        val controlMeta = control["meta"]!!.jsonObject
        var failed = false
        try {
            wrongCrypto.decryptList(
                control["encryptedList"]!!.jsonPrimitive.content,
                controlMeta["seq"]!!.jsonPrimitive.content.toLong(),
                controlMeta["eventId"]!!.jsonPrimitive.content,
                controlMeta["ts"]!!.jsonPrimitive.content.toLong())
        } catch (_: Exception) {
            failed = true
        }
        assertTrue("错误密钥解密 Go 密文必须失败", failed)
    }
}
