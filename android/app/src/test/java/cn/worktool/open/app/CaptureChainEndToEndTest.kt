/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 blocks 2b/2c/2d — 持续采集端到端隔离链（全合成数据，无真实校准宣称）：
 *
 * 合成页面树 → (本机同意 + 服务 grant 检查前置) → 观察 → metadata journal
 * → 加密提交 → 服务端接纳 marker → CONFIRMED receipt → 撤销后停止。
 *
 * 块 2b（授权时序）：树读取/解析之前必须 consent+grant 通过——未授权时树读取计数为 0；
 * grant 中途失效时发布被阻止。
 * 块 2c（metadata-only 铁律）：journal 记录面无正文/标题；跨会话不重放；旧 grant
 * 不自动升级（新实例空 approval，须重新同意）。
 */
class CaptureChainEndToEndTest {

    // ---- synthetic calibrated material (registry lifecycle from block 2a) ----

    private fun sha256Hex(s: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private val grantId = "a".repeat(32)

    private fun reviewBytes(descriptorHash: String) = """
        {"version":1,"profileId":"e2e-profile","descriptorSha256":"$descriptorHash",
        "pageEvidenceSha256":"${sha256Hex("e2e-page")}","roomReaderEvidenceSha256":"${sha256Hex("e2e-room-reader")}",
        "installedVersion":{"versionName":"5.0.13","versionCode":84802},
        "validity":{"validFrom":0,"expiresAt":${Long.MAX_VALUE}},
        "scope":{"scopeKind":"display_title_class","title":"synthetic-room","roomType":1,
        "allowVisibleSnapshots":true,"allowSameTitleRooms":true}}
    """.trim().toByteArray(Charsets.UTF_8)

    private val fixtureVersion = TargetAppVersion("5.0.13", 84802)
    private val descriptor = """
        {"schemaVersion":1,"status":"reviewed-device-calibration",
        "algorithm":"original-apk-received-text-subset-v1",
        "sources":{"j2.w.A_F":"bfe637615089b42d8e3504db577938f6d6c90336e534cff3b2f7e28fd22f023b",
        "r3.e0.z":"b2fa936809a41cae3655ca980190f37565a776c22e18d7eed3af8249ef2d73ba"},
        "target":{"packageName":"com.tencent.wework","versionName":"5.0.13","versionCode":84802}}
    """.trim().toByteArray(Charsets.UTF_8)
    private val reader = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(titleDepth = 2, maxRows = 99)

    private fun loadProfile(
        descriptor: ByteArray,
        reader: RoomPageStructure = this.reader,
        signedAt: Long = 1L,
        onReviewRead: () -> Unit = {},
    ): CaptureProfileLoad {
        val descriptorHash = MessageCollectionProfiles.sha256(descriptor)
        val review = reviewBytes(descriptorHash)
        val signOff = CalibrationProvenanceSignOff.of(
            "e2e-profile", descriptorHash, "synthetic-e2e-signer", signedAt, 1,
            MessageCollectionProfiles.sha256(review), reader,
        )!!
        return BundledCaptureProfiles.load(
            BundledCaptureProfile(fixtureVersion, CaptureInstallOrigin.DeviceCalibrated(reader, signOff)),
            { fixtureVersion },
            { name -> if (name == "message-text-original-profile.json") descriptor else {
                onReviewRead()
                review
            } },
            { now },
        )
    }

    private fun activeProfile(signedAt: Long = 1L): CaptureProfileRegistry.ActiveCaptureProfile =
        loadProfile(descriptor, signedAt = signedAt).profile!!

    @Test fun bundleRefusesMatchingPinsOnDisabledOrUnrecognizedDescriptors() {
        val disabled = java.io.File("src/main/assets/message-text-original-profile.json").readBytes()
        val ready = descriptor.toString(Charsets.UTF_8)
        val invalid = CaptureProfileAvailability.INVALID
        var reviewReads = 0
        val cases = listOf(
            byteArrayOf(0xc3.toByte(), 0x28) to invalid,
            disabled to CaptureProfileAvailability.UNREVIEWED_DESCRIPTOR,
            ready.replace("reviewed-device-calibration", "unknown-status").toByteArray() to invalid,
            ready.replace("original-apk-received-text-subset-v1", "different-algorithm").toByteArray() to invalid,
            ready.replace("bfe637", "afe637").toByteArray() to invalid,
            ready.replace("84802", "84803").toByteArray() to invalid,
            ready.replace("com.tencent.wework", "com.tencent.other").toByteArray() to invalid,
            ready.replace("{\"schemaVersion\":1", "{\"schemaVersion\":1,\"schemaVersion\":1").toByteArray() to invalid,
        )
        for ((bytes, expected) in cases) {
            val load = loadProfile(bytes) { reviewReads++ }
            assertEquals(expected, load.availability)
            assertNull(load.profile)
        }
        assertEquals(invalid, loadProfile(descriptor, reader.copy(listClass = "other.List")) {
            reviewReads++
        }.availability)
        assertEquals(0, reviewReads)
    }

    // ---- synthetic page tree (OriginalApkTextTreeProfile parse shape) ----

    private open class Node(
        override val className: String,
        override val text: String? = null,
    ) : UiNode {
        override val packageName = "com.tencent.wework"
        override val windowId = 7
        override val contentDescription: String? = null
        override val viewIdResourceName: String? = null
        override val isVisibleToUser: Boolean? = true
        override val isEnabled: Boolean? = true
        override val isClickable = false
        override val isScrollable = false
        override val isEditable = false
        val children = mutableListOf<Node>()
        override val childCount get() = children.size
        override val bounds = NodeRect(0, 0, 10, 10)
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean = error("Capture must never act")
    }

    private fun node(cls: String, vararg children: Node) =
        Node(cls).apply { this.children += children.toList() }

    private fun textNode(text: String) = Node("android.widget.TextView", text)

    private fun syntheticTree(
        content: String = "synthetic-private-body",
        title: String = "synthetic-room",
        bodyRead: (() -> Unit)? = null,
    ): Node {
        val sender = node("android.view.ViewGroup", textNode("synthetic-sender"))
        val bodyText = object : Node("android.widget.TextView") {
            override val text: String
                get() {
                    bodyRead?.invoke()
                    return content
                }
        }
        val body = node("android.widget.RelativeLayout", bodyText)
        val outer = node("android.widget.RelativeLayout",
            node("android.widget.ImageView"), node("android.widget.FrameLayout", body))
        val row = node("android.widget.FrameLayout", sender, outer)
        return node(
            "android.widget.FrameLayout",
            node("android.widget.LinearLayout", textNode(title)),
            node("android.widget.ListView", row),
        )
    }

    private class CaptureWindows(private val takeRoot: () -> Node) : WindowCaptureSource<TestCaptureWindow, Node> {
        override val serviceIdentity = Any()
        var current = true
        var collection = listOf(TestCaptureWindow())
        var observations = 0
        var selectedReads = 0
        var beforeWindows: (Int) -> Unit = {}
        var readRootFacts: (Node) -> CaptureRootFacts = { CaptureRootFacts(it.windowId, it.packageName) }
        val releases = mutableListOf<Node>()
        private var active: Node? = null

        override fun isCurrentService() = current
        override fun windows(): List<TestCaptureWindow> {
            beforeWindows(++observations)
            return collection
        }
        override fun flags(window: TestCaptureWindow) = CaptureWindowFlags(window.active, window.focused)
        override fun type(window: TestCaptureWindow) = window.type
        override fun id(window: TestCaptureWindow) = window.id
        override fun geometry(window: TestCaptureWindow) = CaptureWindowGeometry(window.layer, window.bounds)
        override fun activeRoot(): Node = takeRoot().also { active = it }
        override fun root(window: TestCaptureWindow): Node? {
            check(window.active && window.focused)
            selectedReads++
            return active
        }
        override fun rootFacts(root: Node) = readRootFacts(root)
        override fun releaseRoot(root: Node) { releases.add(root) }
    }

    private fun runtimeCapture(
        profile: CaptureProfileRegistry.ActiveCaptureProfile?,
        source: CaptureWindows,
        version: () -> TargetAppVersion? = { fixtureVersion },
        authorized: (MessageCaptureApproval, MessageCalibrationIdentity) -> Boolean = { _, _ -> true },
        bindingCurrent: () -> Boolean = { true },
        generation: () -> Long? = { 1 },
        time: () -> Long = { 0L },
        admit: (Long, WeworkMessageBean) -> Boolean,
    ) = createRuntimeCaptureConsumer(profile, { now }, version, authorized,
        { observed, approval, identity ->
            CaptureObservationAttempt({ bindingCurrent() && authorized(approval, identity) }) { admit(observed, it) }
        }, source, { it }, bindingCurrent, generation, { it() }, time)

    @Test fun runtimeWindowLeaseWithholdsCaptureOnSameIdMetadataOrOwnerDrift() {
        val active = activeProfile()
        for (kind in listOf("layer", "bounds", "addition", "removal", "owner")) {
            var bodies = 0
            var submits = 0
            val tree = syntheticTree(bodyRead = { bodies++ })
            val primary = TestCaptureWindow()
            val extra = TestCaptureWindow(id = 11, active = false, focused = false)
            val source = CaptureWindows { tree }.apply {
                collection = if (kind == "addition") listOf(primary) else listOf(primary, extra)
                beforeWindows = { read ->
                    if (read == 2) {
                        collection = when (kind) {
                            "layer" -> listOf(primary, extra.copy(layer = 9))
                            "bounds" -> listOf(primary, extra.copy(bounds = NodeRect(1, 2, 3, 4)))
                            "addition" -> listOf(primary, extra)
                            "removal" -> listOf(primary)
                            else -> collection
                        }
                        if (kind == "owner") readRootFacts = { CaptureRootFacts(it.windowId, "synthetic.other") }
                    }
                }
            }
            val consumer = runtimeCapture(active, source) { _, _ -> submits++; true }
            consumer.onAccessibilityEvent(event())
            assertEquals(kind, 0, submits)
            assertTrue("$kind must reach the authorized body before detecting drift", bodies > 0)
            assertEquals(kind, 2, source.observations)
            assertEquals(kind, listOf(tree), source.releases)
        }
    }

    @Test fun runtimeWindowLeaseGuardsBindingTimeAndPublicationAfterBodyRead() {
        val wall = now
        for (kind in listOf("service", "lease", "budget", "authorization", "expiry", "version", "generation")) {
            now = wall
            val active = activeProfile()
            var submits = 0
            var authorization = true
            var binding = true
            var clockNanos = 0L
            var version = fixtureVersion
            var generation = 1L
            var bodies = 0
            lateinit var source: CaptureWindows
            val tree = syntheticTree(bodyRead = {
                if (++bodies == 1) when (kind) {
                    "service" -> source.current = false
                    "lease" -> binding = false
                    "budget" -> clockNanos = 2_000_000_001L
                    "authorization" -> authorization = false
                    "expiry" -> now = active.profile.approval.expiresAt
                    "version" -> version = TargetAppVersion("synthetic.version-change", 1)
                    "generation" -> generation++
                }
            })
            source = CaptureWindows { tree }
            val consumer = runtimeCapture(active, source, { version }, { _, _ -> authorization },
                { binding }, { generation }, { clockNanos }) { _, _ -> submits++; true }
            consumer.onAccessibilityEvent(event())
            assertEquals(kind, 0, submits)
            assertTrue(kind, bodies > 0)
            assertEquals(kind, if (kind == "generation") 2 else 1, source.observations)
            assertEquals(kind, listOf(tree), source.releases)
        }
        now = wall
    }

    @Test fun runtimeCaptureRefusesUnreadyOrInvalidEventsBeforeWindowAcquisition() {
        val profile = activeProfile()
        var reads = 0
        var submits = 0
        val source = CaptureWindows { reads++; syntheticTree() }
        runtimeCapture(null, source) { _, _ -> submits++; true }.onAccessibilityEvent(event())
        runtimeCapture(profile, source, authorized = { _, _ -> false }) { _, _ -> submits++; true }
            .onAccessibilityEvent(event())
        runtimeCapture(profile, source, version = { null }) { _, _ -> submits++; true }.onAccessibilityEvent(event())
        val authorized = runtimeCapture(profile, source) { _, _ -> submits++; true }
        authorized.onAccessibilityEvent(event().copy(eventType = -1))
        authorized.onAccessibilityEvent(event().copy(windowId = null))
        assertEquals(0, reads)
        assertEquals(0, source.observations)
        assertEquals(0, submits)
    }

    @Test fun runtimeCaptureRechecksVersionAndBudgetAfterConfirmation() {
        for (failVersion in listOf(true, false)) {
            var versionReads = 0
            var time = 0L
            var sends = 0
            val profile = activeProfile()
            val source = CaptureWindows { syntheticTree() }
            val consumer = runtimeCapture(profile, source, version = {
                if (++versionReads == 4) {
                    if (failVersion) null else {
                        time = 2_000_000_001L
                        fixtureVersion
                    }
                } else fixtureVersion
            }, time = { time }) { _, _ -> sends++; true }
            consumer.onAccessibilityEvent(event())
            assertEquals(4, versionReads)
            assertEquals(2, source.observations)
            assertEquals(2, source.releases.size)
            assertEquals(0, sends)
        }
    }

    @Test fun failedConfirmationCannotBeRetriedAndClosedLeaseCannotExposeTree() {
        val tree = syntheticTree()
        val source = CaptureWindows { tree }
        val lease = openMessageCaptureWindow(source, { it }, { true }, 7, { 0L })!!
        val root = lease.initialRoot
        val child = root.childAt(0)!!
        assertFalse(root.performAction(1))
        source.beforeWindows = { if (it == 2) error("synthetic-private-exception") }
        assertThrows(IllegalStateException::class.java) { lease.confirmRoot() }
        assertThrows(IllegalStateException::class.java) { lease.confirmRoot() }
        assertEquals(2, source.observations)
        lease.close()
        lease.close()
        assertThrows(IllegalStateException::class.java) { root.className }
        assertThrows(IllegalStateException::class.java) { child.childCount }
        assertEquals(listOf(tree), source.releases)

        val stable = CaptureWindows { tree }
        val closed = openMessageCaptureWindow(stable, { it }, { true }, 7, { 0L })!!
        val confirmedRoot = closed.confirmRoot()
        assertFalse(confirmedRoot.performAction(1))
        closed.close()
        assertThrows(IllegalStateException::class.java) { confirmedRoot.childAt(0) }
        assertEquals(listOf(tree), stable.releases)
    }

    @Test fun approvedRowsIgnoreAnotherListAndRejectItsNestingBeforeBodyRead() {
        var foreignReads = 0
        var approvedReads = 0
        val foreignBody = object : Node("android.widget.TextView") {
            override val text: String get() {
                foreignReads++
                error("Out-of-scope body was read")
            }
        }
        val foreignList = node("androidx.recyclerview.widget.RecyclerView",
            node("android.widget.FrameLayout", foreignBody),
        )
        var tree = syntheticTree(bodyRead = { approvedReads++ }).apply { children += foreignList }
        val extractor = activeProfile().extractorWithTestRoots({ now }, { fixtureVersion }, { _, _ -> true }) { tree }!!
        assertEquals(101, extractor.extract(event()).single().type)
        assertTrue(approvedReads > 0)
        assertEquals(0, foreignReads)

        approvedReads = 0
        tree = syntheticTree(bodyRead = { approvedReads++ }).apply {
            children.last().children.single().children += foreignList
        }
        assertTrue(runCatching { extractor.extract(event()) }.isFailure)
        assertEquals(0, approvedReads)
        assertEquals(0, foreignReads)
    }

    private fun event() = AccessibilityEventSnapshot(
        2048, "com.tencent.wework", "MessageListActivity", listOf("stripped-notification"), 1, 7)

    // ---- session harness (mirrors CaptureReceiptWiringTest) ----

    private val tokenHex = "5dbf5c6a4465c44060e763c9cff7711d7eae18c2ef75b96cab1790ef092d08a4"
    private val token = Hex.decode(tokenHex)
    private var now = 1_793_664_000_000L
    private var monotonic = 0L
    private val codec = EnvelopeCodec()
    private val crypto: SessionCrypto = SessionCrypto.fromSharedSecret(ByteArray(32) { 7 }, "sess-e2e-capture")
    private var serverSequencer = SendSequencer()
    private var helloAckCount = 0

    private class FakeTransport : WsTransport {
        val sent = mutableListOf<String>()
        var listener: TransportListener? = null
        override fun connect(url: String, listener: TransportListener) {
            this.listener = listener
            listener.onOpen()
        }
        override fun send(text: String): Boolean {
            sent += text; return true
        }
        override fun close(code: Int, reason: String) { listener?.onClosed(code, reason) }
        fun serverMessage(text: String) = listener?.onMessage(text)
    }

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
        fun runCurrent() {
            while (true) {
                val run = synchronized(lock) {
                    val next = tasks.peek()?.takeIf { it.first <= virtualNow } ?: return
                    tasks.remove()
                    val action = bodies.remove(next.second)
                    if (cancelled.remove(next.second)) null else action
                }
                run?.invoke()
            }
        }

    }

    private class StubDriver : UiDriver {
        override fun currentRoot(): UiNode? = null
        override fun click(node: UiNode) = true
        override fun inputText(node: UiNode, text: String) = true
        override fun scroll(node: UiNode, direction: ScrollDirection) = true
        override fun goBack() = true
        override fun sleep(ms: Long) {}
        override fun nowMillis(): Long = 0L
    }

    private fun helloAckText(sequencer: SendSequencer = serverSequencer): String {
        val digest = FrameAuth.payloadDigestOfList(null)
        val eventId = java.util.UUID.randomUUID().toString()
        val nonce = Hex.encode(ByteArray(16) { (it + (helloAckCount++)).toByte() })
        val seq = sequencer.next()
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

    private fun newLoop(
        transport: FakeTransport,
        journal: cn.worktool.open.core.protocol.delivery.JournalStore,
        scheduler: Scheduler = ManualScheduler(),
        captureResponse: ((Long, JsonObject?) -> Unit)? = null,
    ): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-e2e", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/capture-e2e",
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
            transportFactory = object : WsTransport.Factory {
                override fun create(): WsTransport = transport
            },
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onEvent = { },
            onCaptureScopeResponse = captureResponse,
        )
    }

    private fun frames(t: FakeTransport): List<JsonObject> =
        synchronized(t.sent) { t.sent.toList() }.map { Json.parseToJsonElement(it).jsonObject }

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

    private fun observationFrames(t: FakeTransport) = frames(t).filter { f ->
        f["socketType"]?.jsonPrimitive?.content == "2" &&
            f["encryptType"]?.jsonPrimitive?.content == "2" &&
            f["encryptedList"] != null &&
            runCatching { decryptedSingleBean(f).type == 101 }.getOrDefault(false)
    }

    private inner class SingleCaptureFixture(
        val consumed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        private val persistEffect: (SingleCaptureFixture) -> Unit = {},
        private val clearMessages: Boolean = false,
        private val calibrationReady: Boolean = true,
        private val budgetReady: Boolean = true,
        private val bounded: Boolean = true,
        signedAt: Long = 1L,
    ) : AutoCloseable {
        private val active = activeProfile(signedAt)
        private val scheduler = ManualScheduler()
        private val sessionSequence = SendSequencer()
        private val transport = FakeTransport()
        private val audit = InMemoryJournalStore()
        private lateinit var controller: RuntimeCaptureConsent
        private val loop = newLoop(transport, audit, scheduler) { generation, body -> controller.receive(generation, body) }
        private var nonce = ""
        private var seq = 0
        @Volatile private var attempt: CaptureObservationAttempt? = null
        var installed: TargetAppVersion? = fixtureVersion
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val rootReads = java.util.concurrent.atomic.AtomicInteger()
        private val room = syntheticTree().also {
            if (clearMessages) it.children.last().children.clear()
        }
        private val source = CaptureWindows { rootReads.incrementAndGet(); room }
        private val budget = CaptureAttemptBudget(consumed.toSet()) { id, fingerprint, expires ->
            attempts.incrementAndGet()
            assertEquals(grantId, id)
            assertEquals(64, fingerprint.length)
            assertTrue(expires > now)
            val first = consumed.add(id)
            persistEffect(this)
            first
        }
        private val consumer = createRuntimeCaptureConsumer(
            if (calibrationReady) active else null, { now }, { installed }, { approval, identity ->
                controller.allowed(approval, identity)
            }, { generation, approval, identity ->
                controller.openAttempt(generation, approval, identity) { true }?.also { attempt = it }
            }, source, { it }, { true }, loop::observationGeneration, { it() }, { 0L },
        )

        init {
            val state = CaptureConsent("synthetic-single-pair", active::reviewFor, { now }, { monotonic }) {
                (++seq).toString(16).padStart(32, '0').also { nonce = it }
            }
            controller = RuntimeCaptureConsent(state, loop, scheduler, attemptBudget = budget.takeIf { budgetReady }) { active::reviewFor }
            loop.start()
            transport.serverMessage(helloAckText(sessionSequence))
        }

        fun synchronize(spent: Boolean = false): CaptureConsentRow {
            controller.begin()
            scheduler.runCurrent()
            val response = buildJsonObject {
                put("type", 904); put("request", "capture_scope_v1"); put("nonce", nonce)
                put("status", "ok"); put("serverTime", now); put("leaseExpiresAt", now + 10_000)
                put("scopes", JsonArray(listOf(buildJsonObject {
                    put("grantId", grantId); put("profileId", "e2e-profile")
                    put("profileHash", active.profile.identity.assetSha256); put("appVersion", fixtureVersion.toString())
                    put("title", "synthetic-room"); put("roomType", 1); put("scopeKind", "display_title_class")
                    put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
                    put("approvedAt", now - 1_000); put("expiresAt", now + 10_000)
                    if (bounded) {
                        put("captureMode", CaptureScope.SINGLE_SNAPSHOT); put("budgetSpent", spent)
                    }
                })))
            }
            val builder = FrameBuilder(codec, { token }, { 1 }, crypto, { now }, sessionSequence)
            transport.serverMessage(builder.build(2, commandId = "", encrypt = true,
                reliablePayload = JsonArray(listOf(response))).text)
            return controller.rows().single()
        }

        fun approve(row: CaptureConsentRow): Boolean {
            var approved = false
            dispatchCaptureConsentDecision({ controller }, row, true) { approved = it }
            scheduler.runCurrent()
            return approved
        }

        fun legacyAdmit(): Boolean = controller.admit(loop.observationGeneration()!!,
            OriginalApkTextTreeProfileTest().actualProducerBean().let { original ->
                val supplied = original.extras.getValue("capture").jsonObject
                original.copy(extras = original.extras + ("capture" to JsonObject(supplied + mapOf(
                    "profileId" to JsonPrimitive("e2e-profile"),
                    "profileHash" to JsonPrimitive(active.profile.identity.assetSha256),
                    "appVersion" to JsonPrimitive(fixtureVersion.toString()),
                ))))
            })

        fun receive() = consumer.onAccessibilityEvent(event())
        fun revoke() = controller.revoke()
        fun stop() = controller.stop()
        fun observations() = observationFrames(transport).size

        fun exportBoundedProducer() {
            val frame = observationFrames(transport).single()
            val meta = frame.getValue("meta").jsonObject
            val item = crypto.decryptList(
                frame.getValue("encryptedList").jsonPrimitive.content,
                meta.getValue("seq").jsonPrimitive.content.toLong(),
                meta.getValue("eventId").jsonPrimitive.content,
                meta.getValue("ts").jsonPrimitive.content.toLong(),
            ).let { it as JsonArray }.single().jsonObject
            val header = item.getValue("capture").jsonObject
            assertEquals(JsonPrimitive(grantId), header["grantId"])
            assertEquals(JsonPrimitive(CaptureScope.SINGLE_SNAPSHOT), header["captureMode"])
            val raw = item.toString()
            assertEquals(audit.captureReceipts(now).single().payloadDigest, CaptureReceiptV1.payloadDigestOf(raw))
            val exported = java.io.File("build/contract-fixtures/capture101-bounded-producer.json")
            checkNotNull(exported.parentFile).mkdirs()
            exported.writeText(raw, Charsets.UTF_8)
        }

        fun resubmitObservation() = checkNotNull(attempt).submit(decryptedSingleBean(observationFrames(transport).single()))
        fun pendingReceipts() = audit.captureReceipts(now).size

        override fun close() {
            consumer.close()
            controller.stop()
            loop.stop()
        }
    }

    @Test fun boundedCaptureSharesDurableGrantAndAllowsOnlyOneConcurrentReadAndPublication() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val shared = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        SingleCaptureFixture(shared, persistEffect = {
            started.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }).use { fixture ->
            val row = fixture.synchronize()
            fixture.receive()
            assertEquals(0, fixture.attempts.get())
            assertEquals(0, fixture.rootReads.get())
            assertTrue(fixture.approve(row))
            assertFalse(fixture.legacyAdmit())
            val first = Thread(fixture::receive).apply { isDaemon = true; start() }
            try {
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                fixture.receive()
                assertEquals(1, fixture.attempts.get())
                assertEquals(0, fixture.rootReads.get())
            } finally {
                release.countDown()
                first.join(5_000)
            }
            assertFalse(first.isAlive)
            assertEquals(2, fixture.rootReads.get()) // two endpoint reads for one attempt
            assertEquals(1, fixture.observations())
            assertEquals(1, fixture.pendingReceipts())
            assertFalse(fixture.resubmitObservation())
            assertEquals(1, fixture.observations())
            fixture.exportBoundedProducer()
            val reissued = fixture.synchronize()
            assertEquals(CaptureAttemptBudget.Status.SPENT, reissued.localBudget)
            assertFalse(fixture.approve(reissued))
            fixture.receive()
            assertEquals(1, fixture.observations())
            assertEquals(1, fixture.attempts.get())
        }
        SingleCaptureFixture(shared).use { reopened ->
            val row = reopened.synchronize()
            assertFalse(reopened.approve(row))
            reopened.receive()
            assertEquals(CaptureAttemptBudget.Status.SPENT, row.localBudget)
            assertEquals(0, reopened.attempts.get())
            assertEquals(0, reopened.rootReads.get())
            assertEquals(0, reopened.observations())
        }
    }

    @Test fun boundedCaptureStopsAfterEmptyOrLostAuthorityWithoutReclaiming() {
        for (fault in listOf("empty", "version", "revoke", "stop", "unknown")) {
            SingleCaptureFixture(clearMessages = fault == "empty", persistEffect = { fixture ->
                when (fault) {
                    "version" -> fixture.installed = null
                    "revoke" -> fixture.revoke()
                    "stop" -> fixture.stop()
                    "unknown" -> error("synthetic commit returned unknown")
                }
            }).use { fixture ->
                assertTrue(fixture.approve(fixture.synchronize()))
                fixture.receive()
                fixture.receive()
                assertEquals(fault, 1, fixture.attempts.get())
                assertEquals(fault, if (fault == "empty") 1 else 0, fixture.rootReads.get())
                assertEquals(fault, 0, fixture.observations())
                assertEquals(fault, 0, fixture.pendingReceipts())
                assertEquals(setOf(grantId), fixture.consumed)
            }
        }
    }

    @Test fun boundedUncalibratedOrAlreadySpentByServerCannotStart() {
        SingleCaptureFixture(calibrationReady = false).use { fixture ->
            fixture.synchronize()
            fixture.receive()
            assertEquals(0, fixture.attempts.get())
            assertEquals(0, fixture.rootReads.get())
        }
        SingleCaptureFixture().use { fixture ->
            val row = fixture.synchronize(spent = true)
            assertTrue(row.serverSpent)
            assertFalse(fixture.approve(row))
            fixture.receive()
            assertEquals(0, fixture.attempts.get())
            assertEquals(0, fixture.rootReads.get())
            assertEquals(0, fixture.observations())
        }
    }

    @Test fun unavailableLocalBudgetBlocksBoundedButDoesNotBlockContinuous() {
        SingleCaptureFixture(budgetReady = false).use { fixture ->
            val row = fixture.synchronize()
            assertEquals(CaptureAttemptBudget.Status.UNKNOWN, row.localBudget)
            assertFalse(fixture.approve(row))
            repeat(2) { fixture.receive() }
            assertEquals(0, fixture.rootReads.get())
            assertEquals(0, fixture.observations())
        }
        SingleCaptureFixture(budgetReady = false, bounded = false).use { fixture ->
            val row = fixture.synchronize()
            assertNull(row.localBudget)
            assertTrue(fixture.approve(row))
            repeat(2) { fixture.receive() }
            assertEquals(0, fixture.attempts.get())
            assertEquals(4, fixture.rootReads.get())
            assertEquals(2, fixture.observations())
        }
    }

    @Test fun captureCannotUsePreviouslySelectedCalibrationBeforeItsSigningTime() {
        val original = now
        val signedAt = original - 100L
        try {
            SingleCaptureFixture(signedAt = signedAt).use { fixture ->
                assertTrue(fixture.approve(fixture.synchronize()))
                now = signedAt - 1
                fixture.receive()
                assertEquals(0, fixture.attempts.get())
                assertEquals(0, fixture.rootReads.get())
                assertEquals(0, fixture.observations())
                assertEquals(0, fixture.pendingReceipts())

                now = original
                fixture.receive()
                assertEquals(0, fixture.attempts.get())
                assertEquals(0, fixture.rootReads.get())
                assertEquals(0, fixture.observations())
                assertEquals(0, fixture.pendingReceipts())
            }
        } finally {
            now = original
        }
    }

    @Test fun captureAcceptsCurrentCalibrationAtItsSigningTime() {
        val original = now
        val signedAt = original - 100L
        try {
            SingleCaptureFixture(signedAt = signedAt).use { fixture ->
                assertTrue(fixture.approve(fixture.synchronize()))
                now = signedAt
                fixture.receive()
                assertEquals(1, fixture.attempts.get())
                assertEquals(2, fixture.rootReads.get())
                assertEquals(1, fixture.observations())
                assertEquals(1, fixture.pendingReceipts())
            }
        } finally {
            now = original
        }
    }

    // ---- the full chain ----

    @Test
    fun `full chain consent-first observe journal encrypted-submit server-accept confirm revoke-stop`() {
        val active = activeProfile()
        val approval = active.profile.approval
        val identity = active.profile.identity
        assertNotNull(approval)

        val reviewFor = active::reviewFor
        var consent = CaptureConsent("e2e-device-identity", reviewFor, { now }, { monotonic })
        var treeReads = 0
        var bodyReads = 0
        var installedVersion = fixtureVersion
        var tree = syntheticTree(bodyRead = { bodyReads++ })
        val captureWindows = CaptureWindows { treeReads++; tree }.apply {
            collection += TestCaptureWindow(id = 11, active = false, focused = false)
        }

        // session loop + server transport
        val transport = FakeTransport()
        val journal = InMemoryJournalStore()
        val loop = newLoop(transport, journal)
        loop.start()
        transport.serverMessage(helloAckText())
        val generation = loop.observationGeneration()
        assertNotNull(generation)

        // observation gate: session generation + consent admit (SessionRuntime wiring shape)
        var admits = 0
        val gate = runtimeCapture(
            active, captureWindows, { installedVersion },
            authorized = { approved, installed -> consent.allowed(1, approved, installed) },
            generation = loop::observationGeneration,
        ) { gen, bean ->
            assertEquals("aliased roots from this event released before publication", 1, captureWindows.releases.count { it === tree })
            admits += 1
            loop.admitLeasedObservation(gen, bean) { consent.allowsBean(gen, bean) }
        }

        // --- block 2b: BEFORE consent+grant, events never read the tree ---
        gate.onAccessibilityEvent(event())
        assertEquals("未授权：零树读取（读取即隐私边界）", 0, treeReads)
        assertEquals(0, admits)
        assertTrue(journal.captureReceipts(now).isEmpty())

        // --- grant arrives; local consent still missing: STILL zero tree reads ---
        val (gen, nonce) = consent.begin(1)!!
        assertEquals(1L, gen)
        consent.receive(1, buildJsonObject {
            put("type", 904); put("request", "capture_scope_v1"); put("nonce", nonce)
            put("status", "ok"); put("serverTime", now); put("leaseExpiresAt", now + 10_000)
            put("scopes", JsonArray(listOf(buildJsonObject {
                put("grantId", grantId); put("profileId", "e2e-profile")
                put("profileHash", active.profile.identity.assetSha256); put("appVersion", "5.0.13(84802)")
                put("title", "synthetic-room"); put("roomType", 1)
                put("scopeKind", "display_title_class")
                put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
                put("approvedAt", now - 1_000); put("expiresAt", now + 10_000)
            })))
        })
        gate.onAccessibilityEvent(event())
        assertEquals("服务 grant 同步但本机未同意：仍零树读取", 0, treeReads)

        // --- local consent granted: the chain reads, journals, encrypts, submits ---
        assertTrue(consent.decide(1, grantId, true))
        installedVersion = fixtureVersion.copy(code = 99999)
        gate.onAccessibilityEvent(event())
        assertEquals(0, treeReads) // version code drift with same version name
        installedVersion = fixtureVersion
        tree = syntheticTree(title = "unapproved-room", bodyRead = { bodyReads++ })
        gate.onAccessibilityEvent(event())
        assertEquals(1, treeReads)
        assertEquals(0, bodyReads)
        assertEquals(0, admits)
        tree = syntheticTree(bodyRead = { bodyReads++ })
        treeReads = 0
        monotonic += 1 // keep the lease alive
        gate.onAccessibilityEvent(event())
        assertEquals("同意+grant 后读取发生", 2, treeReads) // first read + post-read re-verification read
        assertEquals(1, admits)
        assertEquals(1, observationFrames(transport).size)
        val row = journal.captureReceipts(now).single()
        assertEquals(CaptureReceiptState.SENT, row.state)
        assertEquals("e2e-profile", row.profileId)

        // --- block 2c: journal record surface is metadata-only ---
        val projection = listOf(row.eventId, row.target, row.payloadDigest, row.profileId,
            row.grantId, row.scopeKind, row.endpoint)
        assertTrue("不落私人正文/标题", projection.none { it.contains("synthetic-private-body") || it.contains("synthetic-room") })
        // the encrypted frame carries the body cryptographically; no plaintext list on the wire frame
        assertTrue(frames(transport).none { it.toString().contains("synthetic-private-body") })

        // --- server acceptance marker -> CONFIRMED receipt ---
        transport.serverMessage(captureMarkerFrame(row.eventId, row.payloadDigest, CaptureReceiptV1.DATA_STATE_OBSERVED))
        assertEquals(CaptureReceiptState.CONFIRMED, journal.captureReceipt(row.eventId)!!.state)

        // --- revoke stops the chain: no further tree reads, no further admits/frames ---
        consent.revokeAll()
        val framesBefore = transport.sent.size
        gate.onAccessibilityEvent(event())
        assertEquals("撤销后不再读取树", 2, treeReads)
        assertEquals(1, admits)
        assertEquals(framesBefore, transport.sent.size)
        // nothing left unconfirmed and no new receipt rows appeared after the revoke
        assertTrue(journal.captureReceipts(now).isEmpty())

        // --- block 2c: no cross-session consent replay; old grant never auto-upgrades ---
        val newSessionConsent = CaptureConsent("e2e-device-identity", reviewFor, { now }, { monotonic })
        val (_, freshNonce) = newSessionConsent.begin(1)!!
        newSessionConsent.receive(1, buildJsonObject {
            put("type", 904); put("request", "capture_scope_v1"); put("nonce", freshNonce)
            put("status", "ok"); put("serverTime", now); put("leaseExpiresAt", now + 10_000)
            put("scopes", JsonArray(listOf(buildJsonObject {
                put("grantId", grantId); put("profileId", "e2e-profile")
                put("profileHash", active.profile.identity.assetSha256); put("appVersion", "5.0.13(84802)")
                put("title", "synthetic-room"); put("roomType", 1)
                put("scopeKind", "display_title_class")
                put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
                put("approvedAt", now - 1_000); put("expiresAt", now + 10_000)
            })))
        })
        // a new session with the SAME server grant does not inherit local consent:
        assertTrue(!newSessionConsent.allowed(1, approval, identity))
        consent = newSessionConsent
        gate.onAccessibilityEvent(event())
        assertEquals("新会话未重新同意：零新增树读取", 2, treeReads)
        assertEquals(1, admits)
        loop.stop()
    }

    @Test
    fun `grant lost between read and publish refuses admission without side effects`() {
        val active = activeProfile()
        val approval = active.profile.approval
        val consent = CaptureConsent("e2e-device-identity",
            { scope -> if (scope.string("profileId") == "e2e-profile") approval.reviewRecordSha256 else null },
            { now }, { monotonic })
        val (g, n) = consent.begin(1)!!
        consent.receive(1, buildJsonObject {
            put("type", 904); put("request", "capture_scope_v1"); put("nonce", n)
            put("status", "ok"); put("serverTime", now); put("leaseExpiresAt", now + 10_000)
            put("scopes", JsonArray(listOf(buildJsonObject {
                put("grantId", grantId); put("profileId", "e2e-profile")
                put("profileHash", active.profile.identity.assetSha256); put("appVersion", "5.0.13(84802)")
                put("title", "synthetic-room"); put("roomType", 1)
                put("scopeKind", "display_title_class")
                put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
                put("approvedAt", now - 1_000); put("expiresAt", now + 10_000)
            })))
        })
        assertTrue(consent.decide(g, grantId, true))
        var authorized = true
        var treeReads = 0
        val extractor = active.extractorWithTestRoots({ now }, { fixtureVersion }, { approved, installed ->
            authorized && consent.allowed(1, approved, installed)
        }) {
            treeReads++
            syntheticTree(bodyRead = { authorized = false })
        }!!
        val beans = try {
            extractor.extract(event())
        } catch (_: Exception) {
            emptyList()
        }
        // Grant loss while reading stops before the second tree acquisition.
        assertTrue(beans.isEmpty())
        assertEquals(1, treeReads)
    }
}
