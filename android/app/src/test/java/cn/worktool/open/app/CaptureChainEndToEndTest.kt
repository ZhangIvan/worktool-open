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

    private val descriptorHash = sha256Hex("e2e-synthetic-descriptor")
    private val grantId = "a".repeat(32)

    private fun reviewBytes() = """
        {"version":1,"profileId":"e2e-profile","descriptorSha256":"$descriptorHash",
        "pageEvidenceSha256":"${sha256Hex("e2e-page")}","roomReaderEvidenceSha256":"${sha256Hex("e2e-room-reader")}",
        "installedVersion":{"versionName":"5.0.13","versionCode":84802},
        "validity":{"validFrom":0,"expiresAt":${Long.MAX_VALUE}},
        "scope":{"scopeKind":"display_title_class","title":"synthetic-room","roomType":1,
        "allowVisibleSnapshots":true,"allowSameTitleRooms":true}}
    """.trim().toByteArray(Charsets.UTF_8)

    private fun activeRegistry(): CaptureProfileRegistry {
        val registry = CaptureProfileRegistry()
        val spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy(titleDepth = 3)
        // W4-L3 sealed origin：实机出身携带绑定本材料的合成签署（signed-by/at/version）。
        val signOff = CalibrationProvenanceSignOff.of(
            "e2e-profile", descriptorHash, "synthetic-e2e-signer", /* signedAtMillis = */ 1L, /* version = */ 1)
        val result = registry.install(CaptureProfileRegistry.InstallMaterial(
            profileId = "e2e-profile",
            descriptorBytes = "e2e-synthetic-descriptor".toByteArray(),
            reviewRecordBytes = reviewBytes(),
            origin = CaptureInstallOrigin.DeviceCalibrated(spec, signOff!!),
        ))
        assertTrue(result is CaptureProfileRegistry.InstallResult.Accepted)
        assertTrue(registry.review("e2e-profile", "synthetic-e2e-reviewer"))
        assertTrue(registry.select("e2e-profile"))
        return registry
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

    private fun syntheticTree(content: String = "synthetic-private-body"): Node {
        val sender = node("android.view.ViewGroup", textNode("synthetic-sender"))
        val body = node("android.widget.RelativeLayout", textNode(content))
        val outer = node("android.widget.RelativeLayout",
            node("android.widget.ImageView"), node("android.widget.FrameLayout", body))
        val row = node("android.widget.FrameLayout", sender, outer)
        return node("android.widget.FrameLayout", node("android.widget.ListView", row))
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

    private fun newLoop(transport: FakeTransport, journal: cn.worktool.open.core.protocol.delivery.JournalStore): DeviceSessionLoop {
        val credentials = DeviceCredentials(
            deviceId = "device-e2e", deviceTokenHex = tokenHex, tokenVersion = 1,
            wsPath = "/api/v2/device-sessions/capture-e2e",
        )
        return DeviceSessionLoop(
            credentials = credentials,
            baseUrl = "wss://example.com",
            sessionCrypto = crypto,
            journal = journal,
            scheduler = ManualScheduler(),
            clock = { now },
            registry = cn.worktool.open.feature.executor.exec.ExecutorRegistry.of(),
            driverProvider = { StubDriver() },
            pauseManager = NeverPausedPauseManager(),
            transportFactory = object : WsTransport.Factory {
                override fun create(): WsTransport = transport
            },
            executionQueueFactory = { DirectCommandExecutionQueue() },
            onEvent = { },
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

    // ---- the full chain ----

    @Test
    fun `full chain consent-first observe journal encrypted-submit server-accept confirm revoke-stop`() {
        val registry = activeRegistry()
        val active = registry.activeProfile()!!
        val approval = active.profile.approval
        val identity = active.profile.identity
        assertNotNull(approval)

        // consent gate wired to the registry review hash (SessionRuntime composition shape)
        var consent: CaptureConsent? = null
        val reviewFor: (CaptureScope) -> String? = { scope ->
            if (scope.string("profileId") == approval.profileId &&
                scope.string("profileHash") == identity.assetSha256 &&
                scope.string("appVersion") == "5.0.13(84802)" &&
                scope.title == approval.title && scope.roomType == approval.roomType
            ) approval.reviewRecordSha256 else null
        }
        consent = CaptureConsent("e2e-device-identity", reviewFor, { now }, { monotonic })

        // extractor: authorization gate BEFORE any tree read (block 2b)
        var authorized = false
        var treeReads = 0
        var tree = syntheticTree()
        val extractor = MessageCollectionProfiles(listOf(active.profile.copy(
            authorizationCurrent = { authorized && consent!!.allowed(1, approval, identity) },
            readRoom = { VerifiedRoom("synthetic-room", 1) },
        ))).create(identity, active.reviewRecordBytes) { treeReads += 1; tree }!!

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
        val gate = ContinuousMessageCollection(
            extractor = extractor,
            generation = { loop.observationGeneration() },
            admit = { gen, bean -> admits += 1; loop.admitLeasedObservation(gen, bean) { consent!!.allowsBean(gen, bean) } },
        )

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
                put("profileHash", descriptorHash); put("appVersion", "5.0.13(84802)")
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
        authorized = true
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
                put("profileHash", descriptorHash); put("appVersion", "5.0.13(84802)")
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
        val registry = activeRegistry()
        val active = registry.activeProfile()!!
        val approval = active.profile.approval
        val identity = active.profile.identity
        val consent = CaptureConsent("e2e-device-identity",
            { scope -> if (scope.string("profileId") == "e2e-profile") approval.reviewRecordSha256 else null },
            { now }, { monotonic })
        val (g, n) = consent.begin(1)!!
        consent.receive(1, buildJsonObject {
            put("type", 904); put("request", "capture_scope_v1"); put("nonce", n)
            put("status", "ok"); put("serverTime", now); put("leaseExpiresAt", now + 10_000)
            put("scopes", JsonArray(listOf(buildJsonObject {
                put("grantId", grantId); put("profileId", "e2e-profile")
                put("profileHash", descriptorHash); put("appVersion", "5.0.13(84802)")
                put("title", "synthetic-room"); put("roomType", 1)
                put("scopeKind", "display_title_class")
                put("allowVisibleSnapshots", true); put("allowSameTitleRooms", true)
                put("approvedAt", now - 1_000); put("expiresAt", now + 10_000)
            })))
        })
        assertTrue(consent.decide(g, grantId, true))
        var authorized = true
        var treeReads = 0
        // the SECOND read (post-parse re-verification) observes the grant disappearing
        val extractor = MessageCollectionProfiles(listOf(active.profile.copy(
            authorizationCurrent = { authorized && consent.allowed(1, approval, identity) },
            readRoom = { VerifiedRoom("synthetic-room", 1) },
        ))).create(identity, active.reviewRecordBytes) {
            treeReads += 1
            if (treeReads >= 2) authorized = false // grant revoked mid-read
            syntheticTree()
        }!!
        val beans = try {
            extractor.extract(event())
        } catch (_: Exception) {
            emptyList()
        }
        // grant loss after the first read yields no publishable observation
        assertTrue(beans.isEmpty())
        assertEquals(2, treeReads)
    }
}
