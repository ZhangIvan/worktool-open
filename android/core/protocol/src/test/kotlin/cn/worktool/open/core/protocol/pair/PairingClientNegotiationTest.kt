/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.pair

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.io.File
import okio.Buffer
import org.junit.Assume.assumeNotNull

/**
 * Wave11 V9 协商面：PairingClient.pair 的协商头（X-WorkTool-Recovery-Binding: 1）
 * 与响应扩展字段行为。MockWebServer loopback 夹具（EndpointPolicy loopback 例外；
 * 显式绑 127.0.0.1——环境 DNS 可改写 "localhost" 主机名），非 TLS/真服务端验收。
 * 合成 64hex 身份。
 */
class PairingClientNegotiationTest {

    private class Loopback {
        val server = MockWebServer()
        val baseUrl: String
        init {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            baseUrl = "http://127.0.0.1:${server.port}"
        }
        fun close() = server.shutdown()
    }

    private fun loopback(block: (Loopback) -> Unit) {
        val l = Loopback()
        try {
            block(l)
        } finally {
            l.close()
        }
    }


    private val realm = "3c".repeat(32)
    private val incarnation = "4d".repeat(32)
    private val device = "synthetic-device"

    private fun request() = PairRequest(
        pairingCode = "123456",
        deviceId = device,
        deviceName = "synthetic",
        ed25519PublicKeyHex = "5e".repeat(32),
        x25519EphemeralPublicKeyHex = "6f".repeat(32),
    )

    private fun responseBody(withBinding: Boolean, tokenVersion: Int = 1): String {
        val binding = if (withBinding) {
            ""","recoveryBinding":{"version":1,"realm":"$realm","deviceId":"$device",""" +
                """"pairingIncarnation":"$incarnation","previousTokenVersion":${tokenVersion - 1},"tokenVersion":$tokenVersion}"""
        } else ""
        return """{"deviceId":"$device","sessionId":"11111111-1111-4111-8111-111111111111",""" +
            """"deviceToken":"${"c".repeat(64)}","tokenVersion":$tokenVersion,""" +
            """"serverX25519PublicKey":"${"d".repeat(64)}","heartbeatIntervalSeconds":15,""" +
            """"sessionTimeoutSeconds":45,"rotationIntervalDays":30,"issuedAt":1700000000000,""" +
            """"wsPath":"/api/v2/device-sessions/11111111-1111-4111-8111-111111111111"$binding}"""
    }

    @Test
    fun goHTTPPairResponseIsAcceptedWithoutReencoding() {
        val directory = System.getenv("WT_RECOVERY_HTTP_FIXTURES")
        assumeNotNull(directory)
        val body = File(requireNotNull(directory), "pair.json").readBytes()
        loopback { l ->
            l.server.enqueue(MockResponse().setResponseCode(201).setBody(Buffer().write(body)))
            val result = PairingClient(l.baseUrl).pair(
                request().copy(deviceId = "synthetic-http-device"),
                negotiateRecoveryBinding = true,
            )
            assertEquals("1", l.server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
            val grant = requireNotNull(result.recoveryBinding)
            assertEquals(result.deviceId, grant.deviceId)
            assertEquals(result.tokenVersion, grant.tokenVersion)
            assertEquals(1, grant.tokenVersion)
        }
    }

    @Test
    fun `协商=true-请求附头-响应断言解析`() {
        loopback { l ->
            l.server.enqueue(MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(responseBody(withBinding = true)))
            val response = PairingClient(l.baseUrl).pair(request(), negotiateRecoveryBinding = true)
            val recorded = l.server.takeRequest()
            assertEquals("1", recorded.getHeader(RECOVERY_BINDING_HEADER))
            assertEquals("/api/v2/pair", recorded.path)
            val grant = response.recoveryBinding
            assertNotNull(grant)
            assertEquals(realm, grant!!.realm)
            assertEquals(device, grant.deviceId)
            assertEquals(incarnation, grant.pairingIncarnation)
            assertEquals(1, grant.tokenVersion)
        }
    }

    @Test
    fun `协商=true-服务端未回扩展字段-recoveryBinding 为 null`() {
        loopback { l ->
            l.server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody(withBinding = false)))
            val response = PairingClient(l.baseUrl).pair(request(), negotiateRecoveryBinding = true)
            assertEquals("1", l.server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
            assertNull(response.recoveryBinding)
        }
    }

    @Test
    fun `协商=false-无请求头-普通配对零变化（既有行为）`() {
        loopback { l ->
            l.server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody(withBinding = false)))
            val response = PairingClient(l.baseUrl).pair(request())
            assertNull(l.server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
            assertNull(response.recoveryBinding)
            assertEquals(device, response.deviceId)
        }
    }

    @Test
    fun `协商=false-响应意外携带字段-按未知字段拒收（严格性不变）`() {
        loopback { l ->
            l.server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody(withBinding = true)))
            assertThrows(PairingException::class.java) {
                PairingClient(l.baseUrl).pair(request())
            }
            assertNull(l.server.takeRequest().getHeader(RECOVERY_BINDING_HEADER))
        }
    }

    @Test
    fun `协商=true-断言字段集被篡改-整体拒收`() {
        loopback { l ->
            val tampered = responseBody(withBinding = true)
                .replace("\"tokenVersion\":1}", "\"tokenVersion\":1,\"extra\":true}")
            l.server.enqueue(MockResponse().setResponseCode(200).setBody(tampered))
            assertThrows(cn.worktool.open.core.protocol.EnvelopeDecodeException::class.java) {
                PairingClient(l.baseUrl).pair(request(), negotiateRecoveryBinding = true)
            }
        }
    }
}
