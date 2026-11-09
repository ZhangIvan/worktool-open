package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.core.protocol.*
import cn.worktool.open.core.protocol.crypto.*
import cn.worktool.open.core.protocol.delivery.InMemoryJournalStore
import cn.worktool.open.core.protocol.session.*
import cn.worktool.open.core.protocol.transport.*
import cn.worktool.open.feature.executor.commands.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.ports.*
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Ignore
import org.junit.Test

/** Source-only acceptance specification, NOT executed evidence.
 * Entry: loop.start -> V2Session/WsSession greeting -> FrameAuth -> Canonicalizer.
 * Commands also use FrameBuilder -> FrameAuth -> Canonicalizer and inbound verification.
 * Keep ignored until that dependency is explicitly authorized. No replacement crypto seam.
 */
@Ignore("Pending authorization: real session path invokes Canonicalizer; source only")
class BatchCellSessionWiringTest {
    private val codec = EnvelopeCodec()
    private val now = 1_793_664_000_000L
    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private val commandId = "c1d2e3f4-a5b6-4c7d-8e9f-0a1b2c3d4e5f"
    private val target = "SYNTHETIC_PRIVATE_NAME"
    private val texts = listOf("SYNTHETIC_BODY_ONE", "https://synthetic.invalid/private-body")

    private class Node(override var text: String? = null,
        override val viewIdResourceName: String? = null,
        override val className: String = "android.widget.TextView",
        override val isClickable: Boolean = false,
        override val isEditable: Boolean = false,
        override val isScrollable: Boolean = false) : UiNode {
        override val contentDescription: String? = null
        override val bounds = NodeRect(0, 0, 100, 100)
        override var parent: UiNode? = null
        val children = mutableListOf<Node>()
        override val childCount get() = children.size
        override fun childAt(index: Int) = children.getOrNull(index)
        fun add(n: Node): Node { children += n; n.parent = this; return this }
        override fun performAction(action: Int, textArgument: String?): Boolean {
            if (action == NodeAction.SET_TEXT) { if (!isEditable) return false; text = textArgument; return true }
            return isClickable
        }
    }
    private class Driver(target: String, val reject: Int = -1, val interrupt: Int = -1) : UiDriver {
        private fun group(scroll: Boolean = false) = Node(className = "android.view.ViewGroup", isScrollable = scroll)
        val conversation = Node(target, "com.tencent.wework:id/ibi", isClickable = true)
        val input = Node(viewIdResourceName = "com.tencent.wework:id/iu5", className = "android.widget.EditText", isClickable = true, isEditable = true)
        val send = Node(viewIdResourceName = "com.tencent.wework:id/chat_send_btn", isClickable = true)
        val home = group().add(group().add(Node("企业微信")))
            .add(group(true).add(group().add(conversation).add(Node("last message"))))
            .add(group().add(Node("消息", isClickable = true)).add(Node("通讯录", isClickable = true)))
        val chat = group().add(group().add(Node(target, "com.tencent.wework:id/o6j", isClickable = true)))
            .add(group(true)).add(group().add(input).add(send))
        private var root: Node = home
        private var time = 0L
        var sends = 0
        val actions = mutableListOf<String>()
        override fun currentRoot(): UiNode = root
        override fun click(node: UiNode): Boolean {
            actions += "click:${node.viewIdResourceName}:${node.text}"
            if (node === conversation) root = chat
            if (node === send) {
                sends++
                if (sends == reject) return false
                input.text = null
                if (sends == interrupt) throw IllegalStateException("SYNTHETIC_SECRET_EXCEPTION")
            }
            return node.isClickable
        }
        override fun inputText(node: UiNode, text: String): Boolean {
            actions += "input:$text"
            return node.performAction(NodeAction.SET_TEXT, text)
        }
        override fun scroll(node: UiNode, direction: ScrollDirection) = true
        override fun goBack(): Boolean { actions += "back"; root = home; return true }
        override fun sleep(ms: Long) { actions += "sleep:$ms"; time += ms }
        override fun nowMillis() = time
    }
    private class Transport : WsTransport {
        var listener: TransportListener? = null
        val sent = mutableListOf<String>()
        override fun connect(url: String, listener: TransportListener) { this.listener = listener; listener.onOpen() }
        override fun send(text: String): Boolean { sent += text; return true }
        override fun close(code: Int, reason: String) = Unit
        fun inbound(text: String) { listener!!.onMessage(text) }
    }
    private class QuietScheduler : Scheduler {
        override fun schedule(delayMillis: Long, task: () -> Unit) = object : Cancellable { override fun cancel() = Unit }
    }
    private fun builder() = FrameBuilder(codec, { token }, { 1 }, null, { now }, SendSequencer().apply { next() })
    private fun hello(): String {
        val id = java.util.UUID.randomUUID().toString()
        val nonce = "7e3b98e90a47796c8e86633fddac8d8f"
        val hmac = FrameAuth.hmacHex(token, "", id, 1, now, nonce, FrameAuth.payloadDigestOfList(null))
        return buildJsonObject {
            put("type", "hello_ack"); put("serverTime", now); put("resumeFromSeq", 1)
            put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
            put("meta", codec.metaElement(FrameMeta(2, now, nonce, hmac, 1, id, "", 1)))
        }.toString()
    }
    private fun command(type: Int, b: FrameBuilder, epoch: Long = 1, normalized: Boolean = false) = b.build(
        socketType = 2, commandId = commandId, apiSend = 1,
        list = listOf(WeworkMessageBean(type, extras = buildMap {
            put("epoch", JsonPrimitive(epoch))
            if (type == 229) {
                put("nameList", JsonArray(listOf(JsonPrimitive(target))))
                put("weworkMessageList", JsonArray(texts.map { body -> buildJsonObject {
                    put("textType", 1); put("receivedContent", body)
                } }))
            } else {
                put("titleList", JsonArray(listOf(JsonPrimitive(target))))
                val contents = if (normalized) listOf(JsonPrimitive(""), JsonPrimitive(7), JsonNull, JsonPrimitive(" ")) + texts.map(::JsonPrimitive) else texts.map(::JsonPrimitive)
                put("receivedContent", JsonPrimitive(JsonArray(contents).toString()))
            }
        }))
    ).text
    private class Run(val loop: DeviceSessionLoop, val wire: Transport, val journal: InMemoryJournalStore,
        val driver: Driver, val server: FrameBuilder)
    private fun setup(enabled: Boolean, reject: Int = -1, interrupt: Int = -1, pauseAt: Int = -1,
        dryRun: Boolean = false, store: InMemoryJournalStore = InMemoryJournalStore()): Run {
        val wire = Transport()
        val driver = Driver(target, reject, interrupt)
        var batch: List<TargetOutcome> = emptyList()
        val sink = BatchOutcomeSink { _, rows -> batch = rows }
        val timeouts = StepTimeouts(awaitNodeMs = 300, pollMs = 100)
        val loop = DeviceSessionLoop(
            credentials = DeviceCredentials("synthetic-device", tokenHex, 1, wsPath = "/synthetic"),
            baseUrl = "wss://synthetic.invalid", sessionCrypto = null, journal = store,
            scheduler = QuietScheduler(), clock = { now },
            registry = ExecutorRegistry.of(SendMultiMessageExecutor(sink, timeouts = timeouts), SendBatchTextExecutor(sink, timeouts = timeouts)),
            driverProvider = { driver }, pauseManager = object : PauseManager {
                override fun isPaused() = pauseAt >= 0 && driver.sends >= pauseAt
                override fun pauseSource(): String = "synthetic"
            }, transportFactory = object : WsTransport.Factory { override fun create(): WsTransport = wire },
            takeBatchOutcomes = { batch.also { batch = emptyList() } }, dryRunGate = { dryRun },
            terminalDetailsEnabled = enabled,
            executionQueueFactory = { DirectCommandExecutionQueue() },
        )
        loop.start()
        wire.inbound(hello())
        return Run(loop, wire, store, driver, builder())
    }
    private fun results(wire: Transport) = wire.sent.map { Json.parseToJsonElement(it).jsonObject }
        .filter { (it["socketType"] as? JsonPrimitive)?.intOrNull == 3 }
    private fun bean(frame: JsonObject) = codec.beans(frame["list"]!!).single()
    private fun detail(run: Run): JsonObject {
        val frame = results(run.wire).single()
        assertEquals(commandId, frame["meta"]!!.jsonObject["commandId"]!!.jsonPrimitive.content)
        val result = bean(frame)
        assertEquals(commandId, Json.parseToJsonElement(result.metaJson!!).jsonObject["dispatchId"]!!.jsonPrimitive.content)
        val d = result.extras["terminalDetails"]!!.jsonObject
        assertEquals(setOf("version", "commandType", "targetCount", "unitCount", "coverage", "cells"), d.keys)
        assertEquals(1, d["version"]!!.jsonPrimitive.int)
        assertEquals(result.type, d["commandType"]!!.jsonPrimitive.int)
        assertEquals(1, d["targetCount"]!!.jsonPrimitive.int)
        assertEquals(2, d["unitCount"]!!.jsonPrimitive.int)
        d["cells"]!!.jsonArray.forEachIndexed { i, cell ->
            assertEquals(setOf("targetIndex", "unitIndex", "state", "errorCode"), cell.jsonObject.keys)
            assertEquals(0, cell.jsonObject["targetIndex"]!!.jsonPrimitive.int)
            assertEquals(i, cell.jsonObject["unitIndex"]!!.jsonPrimitive.int)
        }
        (texts + target + "SYNTHETIC_SECRET_EXCEPTION").forEach { assertFalse(d.toString().contains(it)) }
        assertNull(result.rawMsg)
        return d
    }
    private fun states(d: JsonObject) = d["cells"]!!.jsonArray.map { it.jsonObject["state"]!!.jsonPrimitive.content }
    @Test fun actual229And238ProduceBoundedLocalObservations() {
        listOf(229,238).forEach { type ->
            val r = setup(true)
            try {
                r.wire.inbound(command(type,r.server))
                assertEquals(2,r.driver.sends)
                assertEquals(listOf("LOCAL_COMPLETED","LOCAL_COMPLETED"),states(detail(r)))
            } finally { r.loop.stop() }
        }
    }
    @Test fun disabledMatchesLegacyFieldsAndActions() {
        listOf(229,238).forEach { type ->
            val off=setup(false);val on=setup(true)
            try {
                off.wire.inbound(command(type,off.server));on.wire.inbound(command(type,on.server))
                val a=bean(results(off.wire).single());val b=bean(results(on.wire).single())
                assertFalse(a.extras.containsKey("terminalDetails"))
                assertEquals(a,b.copy(extras=b.extras - "terminalDetails"))
                assertEquals(off.driver.actions,on.driver.actions)
            } finally { off.loop.stop();on.loop.stop() }
        }
    }
    @Test fun partialFailureAndPostEffectExceptionKeepUnknownDistinct() {
        listOf(229,238).forEach { type ->
            val partial=setup(true,reject=2);val uncertain=setup(true,interrupt=2)
            try {
                partial.wire.inbound(command(type,partial.server));uncertain.wire.inbound(command(type,uncertain.server))
                assertEquals(listOf("LOCAL_COMPLETED","LOCAL_FAILED"),states(detail(partial)))
                assertEquals(listOf("LOCAL_COMPLETED","UNKNOWN"),states(detail(uncertain)))
                assertEquals(ExecutorErrorCodes.ACTION_REJECTED,bean(results(partial.wire).single()).errorCode)
                assertEquals(ExecutorErrorCodes.STEP_ERROR,bean(results(uncertain.wire).single()).errorCode)
                assertEquals(2,partial.driver.sends);assertEquals(2,uncertain.driver.sends)
            } finally { partial.loop.stop();uncertain.loop.stop() }
        }
    }
    @Test fun pausedRemainsNonterminalAndDryRunDoesNotInventDetail() {
        listOf(229,238).forEach { type ->
            val paused=setup(true,pauseAt=1);val dry=setup(true,dryRun=true)
            try {
                paused.wire.inbound(command(type,paused.server));dry.wire.inbound(command(type,dry.server))
                assertEquals(1,paused.driver.sends);assertTrue(results(paused.wire).isEmpty())
                assertTrue(paused.journal.entries().isEmpty())
                assertEquals(0,dry.driver.sends)
                assertFalse(bean(results(dry.wire).single()).extras.containsKey("terminalDetails"))
            } finally { paused.loop.stop();dry.loop.stop() }
        }
    }
    @Test fun normalized238DimensionsExcludeBlankAndNonStringUnits() {
        val r=setup(true)
        try { r.wire.inbound(command(238,r.server,normalized=true));assertEquals(2,r.driver.sends);detail(r) }
        finally { r.loop.stop() }
    }
    @Test fun duplicateReReportKeepsIdentityAndDoesNotRepeatActions() {
        val r=setup(true)
        try {
            r.wire.inbound(command(229,r.server));r.wire.inbound(command(229,r.server,epoch=2))
            val frames=results(r.wire)
            assertEquals(2,frames.size);assertEquals(2,r.driver.sends)
            assertEquals(frames[0]["list"],frames[1]["list"])
            assertEquals(frames[0]["meta"]!!.jsonObject["eventId"],frames[1]["meta"]!!.jsonObject["eventId"])
        } finally { r.loop.stop() }
    }
    @Test fun legacyOutboxSnapshotReloadKeepsOriginalDetailsWithoutReexecution() {
        val first=setup(true)
        first.wire.inbound(command(238,first.server))
        val expected=results(first.wire).single()["list"]
        val restored=first.journal.snapshot()
        assertEquals(first.journal.entries().map { it.frameText },restored.entries().map { it.frameText })
        first.loop.stop()
        // New session flushes pending durable-format entries, even when new collection is disabled.
        // This is the in-memory snapshot model, not SQLite or proof of physical disk durability.
        val second=setup(false,store=restored)
        try {
            assertEquals(0,second.driver.sends)
            assertEquals(expected,results(second.wire).single()["list"])
        } finally { second.loop.stop() }
    }
}
