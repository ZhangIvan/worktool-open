package cn.worktool.open.app

import cn.worktool.open.core.accessibility.rules.*
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.crypto.FrameAuth
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.FrameBuilder
import cn.worktool.open.core.protocol.session.SendSequencer
import cn.worktool.open.core.protocol.transport.*
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.runtime.*
import cn.worktool.open.feature.executor.ports.*
import cn.worktool.open.feature.executor.query.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic profile screens through the real loop, registry, runner and query output scope. */
class QueryRuleAttemptWiringTest {

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private val codec = EnvelopeCodec()

    private class ImmediateScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable = object : Cancellable {
            override fun cancel() = Unit
        }
    }

    private class FakeTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val sent = mutableListOf<String>()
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

    /** 服务端侧帧构造器（与设备同 token；ts 由 clock 注入——TTL 场景给旧时间）。 */
    private fun serverBuilder(ts: Long) = FrameBuilder(
        codec = codec,
        deviceToken = { token },
        tokenVersion = { 1 },
        crypto = null,
        clock = { ts },
        sequencer = SendSequencer().apply { next() },
    )

    private fun helloAckText(): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = "7e3b98e90a47796c8e86633fddac8d8f"
        val ts = now
        val hmac = FrameAuth.hmacHex(token, "", eventId, 1, ts, nonce, digest)
        return Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            kotlinx.serialization.json.buildJsonObject {
                put("type", "hello_ack")
                put("serverTime", ts)
                put("resumeFromSeq", 1)
                put("heartbeatIntervalSeconds", 15)
                put("sessionTimeoutSeconds", 45)
                put("meta", codec.metaElement(FrameMeta(2, ts, nonce, hmac, 1, eventId, "", 1)))
            },
        )
    }

    private fun commandFrame(builder: FrameBuilder, commandId: String): String = builder.build(
        socketType = MessageTypes.SOCKET_MESSAGE_LIST,
        commandId = commandId,
        apiSend = 1,
        list = listOf(WeworkMessageBean(type = 503, extras = mapOf("epoch" to JsonPrimitive(1), "queryReceiptVersion" to JsonPrimitive(1)))),
    ).text

    private class Node(
        override val text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String = "android.widget.TextView",
        override val windowId: Int = 1,
        val clickAction: (() -> Boolean)? = null,
    ) : UiNode {
        val children = mutableListOf<Node>()
        override var parent: UiNode? = null
        fun add(child: Node): Node { children.add(child); child.parent = this; return this }
        override val packageName = "com.tencent.wework"
        override val isVisibleToUser = true
        override val isEnabled = true
        override val contentDescription: String? = null
        override val isClickable get() = clickAction != null
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = children.size
        override val bounds = NodeRect(0, 0, 100, 100)
        override fun childAt(index: Int) = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean =
            action == NodeAction.CLICK && clickAction?.invoke() == true
    }

    private class World(val label: String, missingName: Boolean = false) : UiDriver {
        val profile = Node(className = "android.view.ViewGroup", windowId = 2).apply {
            add(Node(label, if (missingName) "synthetic:absent-name" else "synthetic:profile-name", windowId = 2))
            add(Node("corp-$label", "synthetic:profile-corp", windowId = 2))
        }
        val home: Node = Node(className = "android.view.ViewGroup").apply {
            // G5 校准 2026-11-12：Tab 定位以底栏容器 ibe 限定（合成树按校准结构建模）。
            add(Node(viewIdResourceName = "com.tencent.wework:id/ibe", className = "android.widget.LinearLayout").apply {
                add(Node("通讯录"))
                add(Node("我", clickAction = { root = profile; true }))
            })
        }
        var root: Node = home
        var elapsed = 0L
        override fun currentRoot(): UiNode = root
        override fun click(node: UiNode) = node.performAction(NodeAction.CLICK)
        override fun inputText(node: UiNode, text: String) = false
        override fun scroll(node: UiNode, direction: ScrollDirection) = false
        override fun goBack(): Boolean { root = home; return true }
        override fun sleep(ms: Long) { elapsed += ms }
        override fun nowMillis() = elapsed
    }

    private class SwitchingDriver(var world: World) : UiDriver, QueryWindowDriverFactory {
        override fun currentRoot() = world.currentRoot()
        override fun click(node: UiNode) = world.click(node)
        override fun inputText(node: UiNode, text: String) = world.inputText(node, text)
        override fun scroll(node: UiNode, direction: ScrollDirection) = world.scroll(node, direction)
        override fun goBack() = world.goBack()
        override fun sleep(ms: Long) = world.sleep(ms)
        override fun nowMillis() = world.nowMillis()
        override fun openQueryWindowDriver() = QueryWindowGuard(this,
            { QueryWindowObservation(world.root, world.root.windowId) }, { world.goBack() })
    }

    private inline fun <reified T> unused(): T = java.lang.reflect.Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { _, method, _ -> error("Unexpected unused port: ${method.name}") } as T

    @Test fun customProfileRulesSurviveActualAttemptRebindingAndFailureDoesNotPublish() {
        val rules = WeworkScreenRules(RuleConfig(1, listOf(
            SelectorDef(WeworkSelectorIds.ME_NAME, MatchSpec(resourceId = "synthetic:profile-name")),
            SelectorDef(WeworkSelectorIds.ME_CORP, MatchSpec(resourceId = "synthetic:profile-corp")),
        )))
        var basePublications = 0
        val bindings = ExecutorBindings(
            querySink = QueryResultSink { _, _ -> basePublications++; error("Unbound query publication") },
            files = unused(),
            structured = StructuredResultSink { _, _ -> basePublications++; error("Unbound structured publication") },
            batch = unused(),
            report = unused(), session = unused(), loop = unused(), console = unused(), queue = unused(),
            resources = unused(), logs = unused(), logUpload = unused(), remoteFiles = unused(),
            qrJoin = unused(), appConfig = unused(), corp = unused(),
            deviceConfig = unused(),
        )
        val queryInstances = mutableListOf<QueryResultSink>()
        val sinkInstances = mutableListOf<StructuredResultSink>()
        val registries = mutableListOf<ExecutorRegistry>()
        val factory: (QueryResultSink, StructuredResultSink) -> ExecutorRegistry = { query, structured ->
            val rebound = bindings.withQueryOutputs(query, structured)
            assertSame(bindings.files, rebound.files)
            assertSame(bindings.cacheCleanGuard, rebound.cacheCleanGuard)
            assertSame(bindings.logSnippetGuard, rebound.logSnippetGuard)
            assertSame(query, rebound.querySink)
            assertSame(structured, rebound.structured)
            queryInstances.add(query)
            sinkInstances.add(structured)
            ExecutorRegistry.defaultFullBatch(rebound, rules).also { registries.add(it) }
        }
        val baseRegistry = ExecutorRegistry.defaultFullBatch(bindings, rules)
        val wire = FakeTransport()
        val driver = SwitchingDriver(World("attempt-one"))
        val results = mutableListOf<Boolean>()
        val journal = InMemoryJournalStore()
        val loop = DeviceSessionLoop(
            credentials = DeviceCredentials(deviceId = "device-rules", deviceTokenHex = tokenHex, tokenVersion = 1,
                wsPath = "/api/v2/device-sessions/rules"),
            baseUrl = "wss://example.com", sessionCrypto = null,
            journal = journal, scheduler = ImmediateScheduler(), clock = { now },
            registry = baseRegistry, queryRegistryFactory = factory,
            driverProvider = { driver }, pauseManager = NeverPausedPauseManager(),
            transportFactory = FakeTransport.Factory(wire), retryCountProvider = { 0 },
            onExecResult = { _, _, _, ok -> results.add(ok) },
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )
        val builder = serverBuilder(now)
        loop.start()
        wire.serverMessage(helloAckText())
        try {
            fun command(suffix: String) {
                val id = "11111111-aaaa-4bbb-8ccc-0000000000$suffix"
                val before = results.size
                wire.serverMessage(commandFrame(builder, id))
                assertEquals("local publication is not a confirmed outcome", before, results.size)
                for (phase in cn.worktool.open.core.protocol.delivery.Query503Phase.values()) {
                    val receipt = journal.query503Receipt(id, phase) ?: continue
                    wire.serverMessage(builder.build(socketType = 3, commandId = id, apiSend = 1,
                        list = listOf(WeworkMessageBean(type = 503, extras = mapOf(
                            "queryReceipt" to JsonPrimitive(phase.wireName), "eventId" to JsonPrimitive(receipt.eventId),
                            "payloadDigest" to JsonPrimitive(receipt.payloadDigest))))).text)
                }
            }
            fun reports() = wire.sent.map { Json.parseToJsonElement(it).jsonObject }
                .filter { it["socketType"]?.jsonPrimitive?.intOrNull == 2 }
            fun assertReport(index: Int, suffix: String, name: String) {
                val frame = reports()[index]
                assertEquals("11111111-aaaa-4bbb-8ccc-0000000000$suffix",
                    frame.getValue("meta").jsonObject.getValue("commandId").jsonPrimitive.content)
                val bean = codec.beans(frame.getValue("list")).single()
                assertEquals(503, bean.type)
                assertEquals(buildJsonObject {
                    put("name", name); put("corporation", "corp-$name")
                    put("alias", ""); put("gender", ""); put("job", ""); put("phone", "")
                    put("showName", name); put("sumInfo", "$name corp-$name"); put("workSign", "")
                }, JsonObject(bean.extras))
            }
            command("81")
            assertEquals(listOf(true), results)
            assertEquals(1, reports().size)
            assertReport(0, "81", "attempt-one")
            driver.world = World("attempt-two")
            command("82")
            assertEquals(listOf(true, true), results)
            assertEquals(2, reports().size)
            assertReport(0, "81", "attempt-one")
            assertReport(1, "82", "attempt-two")
            driver.world = World("attempt-failed", missingName = true)
            command("83")
            assertEquals(listOf(true, true, false), results)
            assertEquals(2, reports().size)
            assertReport(0, "81", "attempt-one")
            assertReport(1, "82", "attempt-two")
            assertEquals(0, basePublications)
            assertEquals(3, queryInstances.size)
            assertEquals(3, sinkInstances.size)
            for (i in sinkInstances.indices) {
                assertNotSame(bindings.querySink, queryInstances[i])
                assertNotSame(bindings.structured, sinkInstances[i])
                assertNotSame(baseRegistry, registries[i])
                for (j in 0 until i) {
                    assertNotSame(queryInstances[j], queryInstances[i])
                    assertNotSame(sinkInstances[j], sinkInstances[i])
                    assertNotSame(registries[j], registries[i])
                }
            }
            // The earlier closed scope cannot claim a later attempt's output ownership.
            assertTrue(runCatching {
                sinkInstances.first().onStructuredResult(503, buildJsonObject { put("name", "late-old") })
            }.isFailure)
            assertEquals(2, reports().size)
        } finally { loop.stop() }
    }
}
