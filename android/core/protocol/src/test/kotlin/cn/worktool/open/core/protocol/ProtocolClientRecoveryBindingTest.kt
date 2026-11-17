/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol

import cn.worktool.open.core.protocol.pair.RECOVERY_BINDING_HEADER
import cn.worktool.open.core.protocol.pair.RecoveryBindingGrant
import cn.worktool.open.core.protocol.session.SessionCrypto
import cn.worktool.open.core.protocol.transport.ManualScheduler
import cn.worktool.open.core.protocol.transport.WsTransport
import cn.worktool.open.core.protocol.transport.TransportListener
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.io.File
import okio.Buffer
import org.junit.Assume.assumeNotNull

/**
 * Wave11 §3.1 ProtocolClient 换发绑定（MockWebServer loopback 夹具）：
 * - requested=true：重建/重协商 POST 附 X-WorkTool-Recovery-Binding: 1；
 *   响应 recoveryBinding 与换发后凭据（deviceId/tokenVersion）一致才回调；
 * - 不一致 ⇒ 丢弃+事件行，不回调；未协商（requested=false）⇒ 无头+不消费。
 * 合成 64hex 身份（realm/incarnation 非真实）。
 */
class ProtocolClientRecoveryBindingTest {

    private val oldTokenHex = "5d".repeat(32)
    private val newTokenHex = "6e".repeat(32)
    private val serverPubHex = "aa".repeat(32)
    private val device = "device-9f2c7b41"
    private val realm = "7a".repeat(32)
    private val incarnation = "8b".repeat(32)

    private class RecordingTransport : WsTransport {
        var listener: TransportListener? = null
        var open = false
        val urls = mutableListOf<String>()
        val sent = mutableListOf<String>()
        override fun connect(url: String, listener: TransportListener) {
            urls.add(url); this.listener = listener; open = true; listener.onOpen()
        }
        override fun send(text: String): Boolean {
            if (!open) return false
            sent.add(text)
            return true
        }
        override fun close(code: Int, reason: String) {
            if (open) { open = false; listener?.onClosed(code, reason) }
        }
        class Factory(private val t: RecordingTransport) : WsTransport.Factory {
            override fun create(): WsTransport = t
        }
    }

    private fun session(
        baseUrl: String,
        transport: RecordingTransport,
        requested: Boolean,
        onBinding: ((cn.worktool.open.core.protocol.pair.RecoveryBindingGrant) -> Unit)?,
        events: MutableList<String> = mutableListOf(),
        scheduler: ManualScheduler = ManualScheduler(),
        credentials: DeviceCredentials = DeviceCredentials(device, oldTokenHex, 1,
            sessionId = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", wsPath = null),
        commit: ((DeviceCredentials, DeviceCredentials, RecoveryBindingGrant?) -> Boolean)? = null,
        finished: ((DeviceCredentials, SessionCrypto?, Boolean) -> Unit)? = null,
        derive: ((String, String) -> SessionCrypto)? = null,
    ): ProtocolClient.V2Session = ProtocolClient.V2Session(
        credentials = credentials,
        baseUrl = baseUrl,
        sessionCrypto = null,
        journal = null,
        scheduler = scheduler,
        clock = { 1_793_664_000_000L },
        capabilities = ProtocolClient.Capabilities("0.1.0", 2, listOf(203)),
        onCommand = { _, _, _ -> },
        onRejected = { },
        httpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build(),
        transportFactory = RecordingTransport.Factory(transport),
        renegotiationSigner = { _, _, _ -> "cd".repeat(32) },
        onTransportEvent = { events.add(it) },
        recoveryBindingRequested = requested,
        commitRecoveryRenewal = if (!requested) null else commit ?: { _, _, grant ->
            if (grant != null) onBinding?.invoke(grant)
            grant != null
        },
        onRecoveryRenewalFinished = finished,
        cryptoRebuilder = derive,
    )

    private fun renegotiatedBody(tokenVersion: Int = 2, bindingVersion: Int? = 2): String {
        val binding = bindingVersion?.let {
            ""","recoveryBinding":{"version":1,"realm":"$realm","deviceId":"$device",""" +
                """"pairingIncarnation":"$incarnation","previousTokenVersion":${it - 1},"tokenVersion":$it}"""
        } ?: ""
        return """{"sessionId":"9f8e7d6c-5b4a-4938-8271-0fedcba98765",""" +
            """"wsPath":"/api/v2/device-sessions/9f8e7d6c-5b4a-4938-8271-0fedcba98765",""" +
            """"serverX25519PublicKey":"$serverPubHex","credentialRotated":true,""" +
            """"deviceToken":"$newTokenHex","tokenVersion":$tokenVersion$binding}"""
    }

    @Test
    fun goHTTPRenewalResponseDeliversTheAuthenticatedBinding() {
        val directory = System.getenv("WT_RECOVERY_HTTP_FIXTURES")
        assumeNotNull(directory)
        val pair = Json.parseToJsonElement(File(requireNotNull(directory), "pair.json").readText()).jsonObject
        val credentials = DeviceCredentials(
            pair.getValue("deviceId").jsonPrimitive.content,
            pair.getValue("deviceToken").jsonPrimitive.content,
            pair.getValue("tokenVersion").jsonPrimitive.content.toInt(),
            sessionId = pair.getValue("sessionId").jsonPrimitive.content,
            wsPath = null,
        )
        val body = File(directory, "renew.json").readBytes()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"RENEGOTIATION_REQUIRED"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody(Buffer().write(body)))
            val received = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val current = session(server.url("/").toString(), RecordingTransport(), requested = true,
                onBinding = { received.add(it) }, credentials = credentials)
            try {
                current.start()
                assertEquals(2, server.requestCount)
                assertEquals("1", server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertEquals("1", server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertEquals(1, received.size)
                assertEquals(credentials.deviceId, received.single().deviceId)
                assertEquals(2, received.single().tokenVersion)
            } finally {
                current.stop()
            }
        }
    }

    @Test
    fun armedRenewalHandsTheNewScopeToTheOwnerWithoutDiallingTheOldLoop() {
        val newSession = "9f8e7d6c-5b4a-4938-8271-0fedcba98765"
        val newCrypto = SessionCrypto.fromSharedSecret(ByteArray(32) { 12 }, newSession)
        for (binding in listOf("confirmed", "write-pending", "missing", "malformed", "unproved")) {
            MockWebServer().use { server ->
                server.start()
                if (binding != "unproved") {
                    server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"RENEGOTIATION_REQUIRED"}"""))
                }
                val body = when (binding) {
                    "missing" -> renegotiatedBody(bindingVersion = null)
                    "malformed" -> "[]"
                    else -> renegotiatedBody()
                }
                server.enqueue(MockResponse().setResponseCode(201).setBody(body))
                val transport = RecordingTransport()
                var commits = 0
                var handoffs = 0
                val current = session(server.url("/").toString(), transport, requested = true, onBinding = null,
                    commit = { previous, renewed, grant ->
                        commits++
                        assertEquals(1, previous.tokenVersion)
                        assertEquals(2, renewed.tokenVersion)
                        assertEquals(newSession, renewed.sessionId)
                        if (binding == "missing") assertNull(grant) else assertEquals(1, grant?.previousTokenVersion)
                        binding == "confirmed"
                    },
                    finished = { replacement, crypto, bound ->
                        handoffs++
                        assertEquals(binding == "confirmed", bound)
                        if (binding == "malformed") {
                            assertEquals(1, replacement.tokenVersion)
                            assertNull(crypto)
                        } else {
                            assertEquals(2, replacement.tokenVersion)
                            assertSame(newCrypto, crypto)
                        }
                    },
                    derive = { sessionId, publicKey ->
                        assertEquals(newSession, sessionId)
                        assertEquals(serverPubHex, publicKey)
                        newCrypto
                    },
                )
                try {
                    current.start()
                    if (binding == "unproved") {
                        assertEquals(1, server.requestCount)
                        assertEquals(1, transport.urls.size)
                        assertEquals(0, handoffs)
                    } else {
                        assertEquals(2, server.requestCount)
                        assertEquals(1, handoffs)
                        assertTrue(transport.urls.isEmpty())
                        assertTrue(transport.sent.isEmpty())
                    }
                    assertEquals(if (binding in listOf("confirmed","write-pending","missing")) 1 else 0, commits)
                } finally {
                    current.stop()
                }
            }
        }
    }

    @Test
    fun `requested=true-401 自愈重协商-两次 POST 均附头-绑定一致才回调`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401)
                .setBody("""{"error":"RENEGOTIATION_REQUIRED","message":"synthetic"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody(renegotiatedBody()))
            val transport = RecordingTransport()
            val bindings = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val session = session(server.url("/").toString(), transport, requested = true, onBinding = { bindings.add(it) })
            try {
                session.start()
                assertEquals(2, server.requestCount)
                assertEquals("1", server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertEquals("1", server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertEquals(1, bindings.size)
                assertEquals(device, bindings.single().deviceId)
                assertEquals(2, bindings.single().tokenVersion)
                assertEquals(realm, bindings.single().realm)
            } finally {
                session.stop(); server.shutdown()
            }
        }
    }

    @Test
    fun `requested=true-绑定 tokenVersion 与换发后凭据不一致-丢弃且留事件行`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401)
                .setBody("""{"error":"RENEGOTIATION_REQUIRED"}"""))
            server.enqueue(MockResponse().setResponseCode(201)
                .setBody(renegotiatedBody(bindingVersion = 1))) // 换发后=2，断言=1 ⇒ 失配
            val transport = RecordingTransport()
            val events = mutableListOf<String>()
            val bindings = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val session = session(server.url("/").toString(), transport, requested = true,
                onBinding = { bindings.add(it) }, events = events)
            try {
                session.start()
                assertEquals(2, server.requestCount)
                assertTrue("不回调", bindings.isEmpty())
                assertTrue("事件行留痕", events.any { it.contains("Recovery binding dropped") })
                assertTrue("Armed renewal must not downgrade to an ordinary socket", transport.urls.isEmpty())
            } finally {
                session.stop(); server.shutdown()
            }
        }
    }

    @Test
    fun `requested=true-绑定 deviceId 失配-不回调`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401)
                .setBody("""{"error":"RENEGOTIATION_REQUIRED"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody(
                renegotiatedBody().replace(""""deviceId":"$device"""", """"deviceId":"other-device-0001"""")))
            val events = mutableListOf<String>()
            val bindings = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val session = session(server.url("/").toString(), RecordingTransport(), requested = true,
                onBinding = { bindings.add(it) }, events = events)
            try {
                session.start()
                assertTrue(bindings.isEmpty())
                assertTrue(events.any { it.contains("credential mismatch") })
            } finally {
                session.stop(); server.shutdown()
            }
        }
    }

    @Test
    fun `requested=false-普通路径零改动-无头且不消费意外字段`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401)
                .setBody("""{"error":"RENEGOTIATION_REQUIRED"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody(renegotiatedBody()))
            val transport = RecordingTransport()
            val events = mutableListOf<String>()
            val bindings = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val session = session(server.url("/").toString(), transport, requested = false,
                onBinding = { bindings.add(it) }, events = events)
            try {
                session.start()
                assertEquals(2, server.requestCount)
                assertNull(server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertNull(server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
                assertTrue("未协商不消费", bindings.isEmpty())
                assertTrue("无绑定相关事件行", events.none { it.contains("Recovery binding") })
                assertTrue(transport.urls.single().endsWith("/api/v2/device-sessions/9f8e7d6c-5b4a-4938-8271-0fedcba98765"))
            } finally {
                session.stop(); server.shutdown()
            }
        }
    }

    @Test
    fun `4404 预携重协商材料路径-201 响应绑定经换发后凭据回调`() {
        MockWebServer().use { server ->
            server.start()
            // 首轮 plain 201（无绑定；WS 帧层 4404 触发下一轮预携材料）
            server.enqueue(MockResponse().setResponseCode(201).setBody(
                """{"sessionId":"11111111-2222-4333-8444-555555555555",""" +
                    """"wsPath":"/api/v2/device-sessions/11111111-2222-4333-8444-555555555555",""" +
                    """"serverX25519PublicKey":"$serverPubHex","deviceToken":"$oldTokenHex","tokenVersion":1}"""))
            // 预携材料重建：201 + 换发 + 绑定
            server.enqueue(MockResponse().setResponseCode(201).setBody(renegotiatedBody()))
            val scheduler = ManualScheduler()
            val transport = RecordingTransport()
            val bindings = mutableListOf<cn.worktool.open.core.protocol.pair.RecoveryBindingGrant>()
            val replacements = mutableListOf<DeviceCredentials>()
            val session = session(server.url("/").toString(), transport, requested = true,
                onBinding = { bindings.add(it) }, scheduler = scheduler,
                finished = { creds, crypto, installed ->
                    assertTrue(installed)
                    assertNull(crypto) // Cold reconnect is not silently upgraded.
                    replacements.add(creds)
                })
            try {
                session.start()
                server.takeRequest() // 首轮 plain
                transport.close(4404, "tokenVersion 校验失败")
                scheduler.advance(120_000)
                val second = server.takeRequest()
                assertEquals("1", second.getHeader(RECOVERY_BINDING_HEADER))
                assertTrue(second.body.readUtf8().contains("renegotiate"))
                assertEquals(1, bindings.size)
                assertEquals(2, bindings.single().tokenVersion)
                assertEquals(2, replacements.single().tokenVersion)
                assertEquals("Retired connection only sent its original hello", 1, transport.sent.size)
                assertEquals(1, transport.urls.size)
            } finally {
                session.stop(); server.shutdown()
            }
        }
    }
}
