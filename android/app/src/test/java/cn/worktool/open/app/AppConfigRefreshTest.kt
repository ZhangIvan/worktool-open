package cn.worktool.open.app

import cn.worktool.open.core.protocol.LogUploadAuthorization
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 307 生产 AppConfig 端口回归（2026-11-19 生产收敛 WF1）：认证拉取→严格校验→
 * 原子落盘→读回。任何一环失败=保持旧配置 false；HTTP 可达不等于成功。
 */
class AppConfigRefreshTest {
    private val token = "cd".repeat(32)
    private fun auth(current: () -> Boolean = { true }, origin: String = "https://synthetic.invalid/") =
        LogUploadAuthorization(origin, "synthetic-device", token, current)

    private fun http(code: Int = 200, body: String = "", seen: (Request) -> Unit = {}) =
        DevicePortImpls.PortHttpClients.appConfig.newBuilder().addInterceptor { chain ->
            seen(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                .message("synthetic").body(body.toResponseBody()).build()
        }.build()

    /** 内存版落盘/读回桩：镜像 AppSettings 语义（apply 成功→读回同值）。 */
    private class Store {
        var state: DevicePortImpls.AppConfig.PersistedRuntimeWindow? = null
        var failApply = false
        val apply: (Long, Boolean, Int, Int) -> Boolean = { v, e, s, t ->
            if (failApply) false else {
                state = DevicePortImpls.AppConfig.PersistedRuntimeWindow(v, e, s, t); true
            }
        }
        val read: () -> DevicePortImpls.AppConfig.PersistedRuntimeWindow? = { state }
    }

    private fun port(store: Store, authorization: () -> LogUploadAuthorization? = { auth() }, http: OkHttpClient = http()) =
        DevicePortImpls.AppConfig(store.apply, store.read, authorization, http)

    private val validSnapshot =
        """{"deviceId":"synthetic-device","domains":[{"domain":"runtime_window","version":2,"runtimeWindow":{"enabled":true,"startMinute":480,"endMinute":1320}}]}"""

    @Test fun happyPathValidatesPersistsAndReadsBack() {
        val store = Store()
        var requestUrl: String? = null
        val p = port(store, http = http(body = validSnapshot, seen = { requestUrl = it.url.toString() }))
        assertTrue(p.refreshRemoteConfig())
        assertEquals("https://synthetic.invalid/api/v2/device-config", requestUrl)
        assertEquals(2L, store.state?.version)
        assertEquals(true, store.state?.enabled)
        assertEquals(480, store.state?.startMinute)
        assertEquals(1320, store.state?.endMinute)
    }

    @Test fun requestCarriesDeviceCredentialHeaders() {
        val store = Store()
        var authHeader: String? = null
        var deviceHeader: String? = null
        val p = DevicePortImpls.AppConfig(
            store.apply, store.read, { auth() },
            http(body = validSnapshot, seen = { r ->
                authHeader = r.header("Authorization"); deviceHeader = r.header("X-Device-ID")
            }),
        )
        assertTrue(p.refreshRemoteConfig())
        assertEquals("Bearer $token", authHeader)
        assertEquals("synthetic-device", deviceHeader)
    }

    @Test fun missingStoppedOrRotatedAuthorizationNeverSends() {
        val store = Store()
        var calls = 0
        val seen: (Request) -> Unit = { calls++ }
        assertFalse(port(store, authorization = { null }, http = http(body = validSnapshot, seen = seen)).refreshRemoteConfig())
        assertFalse(port(store, authorization = { auth({ false }) }, http = http(body = validSnapshot, seen = seen)).refreshRemoteConfig())
        assertEquals(0, calls)
        // In-flight rotation must not be reported as applied.
        var current = true
        val a = auth({ current })
        assertFalse(
            DevicePortImpls.AppConfig(store.apply, store.read, { a }, http(body = validSnapshot, seen = { current = false }))
                .refreshRemoteConfig(),
        )
        assertNull(store.state)
    }

    @Test fun httpReachabilityAloneIsNeverSuccess() {
        val store = Store()
        // 非 2xx / 空体 / 超大体 / 代理 HTML：均不得落盘。
        for (case in listOf(
            401 to validSnapshot, 500 to validSnapshot, 200 to "",
            200 to "<html>proxy</html>", 200 to ("x".repeat(65 * 1024)),
        )) {
            assertFalse(port(store, http = http(code = case.first, body = case.second)).refreshRemoteConfig())
            assertNull("HTTP ${case.first} 不得落盘", store.state)
        }
    }

    @Test fun malformedOrUnknownShapeSnapshotsAreRejected() {
        val store = Store()
        val bad = listOf(
            "not json",
            """{"domains":[]}""",
            """{"deviceId":"d","domains":[]}""",
            """{"deviceId":"d","domains":[{"domain":"other_domain","version":1,"runtimeWindow":{"enabled":true,"startMinute":0,"endMinute":1}}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":0,"runtimeWindow":{"enabled":true,"startMinute":0,"endMinute":1}}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":1500,"endMinute":1}}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":"true","startMinute":0,"endMinute":1}}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":0}}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":0,"endMinute":1}}],"extra":1}""",
            """{"deviceId":"d","domains":[{},{}]}""",
            """{"deviceId":"d","domains":[{"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":0,"endMinute":1,"extra":2}}]}""",
        )
        for (body in bad) {
            assertFalse("形状须拒: $body", port(store, http = http(body = body)).refreshRemoteConfig())
            assertNull(store.state)
        }
    }

    @Test fun responseDeviceIdentityMustBeNonBlankStringAndMatchRequest() {
        for (deviceId in listOf("\"other-device\"", "\"\"", "\" \"", "null", "12", "true", "[]", "{}")) {
            val store = Store()
            val body = validSnapshot.replace("\"synthetic-device\"", deviceId)
            assertFalse("deviceId=$deviceId", port(store, http = http(body = body)).refreshRemoteConfig())
            assertNull(store.state)
        }
    }

    @Test fun authorizationRotatedDuringPersistedReadPreventsWrite() {
        val store = Store()
        var current = true
        val a = auth({ current })
        val p = DevicePortImpls.AppConfig(store.apply, { current = false; store.state }, { a }, http(body = validSnapshot))
        assertFalse(p.refreshRemoteConfig())
        assertNull(store.state)
    }

    @Test fun authorizationRotatedDuringApplyIsNeverReportedAsSuccess() {
        val store = Store()
        var current = true
        val a = auth({ current })
        val p = DevicePortImpls.AppConfig(
            { v, e, s, t -> store.apply(v, e, s, t).also { current = false } },
            store.read, { a }, http(body = validSnapshot),
        )
        assertFalse(p.refreshRemoteConfig())
        // No shared rotation/write lock: a completed write cannot be claimed rolled back.
        assertEquals(2L, store.state?.version)
    }

    @Test fun exact64KiBResponseAcceptedAndOneExtraByteRejected() {
        val exact = validSnapshot.padEnd(64 * 1024, ' ')
        val store = Store()
        assertTrue(port(store, http = http(body = exact)).refreshRemoteConfig())
        val rejected = Store()
        assertFalse(port(rejected, http = http(body = exact + " ")).refreshRemoteConfig())
        assertNull(rejected.state)
    }

    @Test fun utf8ByteLimitIncludesBomEvenWhenDecodedTextFitsCharacterLimit() {
        // OkHttp.string() strips a UTF-8 BOM, so the former character-count check accepted this.
        val body = "\uFEFF" + validSnapshot.padEnd(64 * 1024 - 1, ' ')
        assertEquals(64 * 1024, body.length)
        assertEquals(64 * 1024 + 2, body.toByteArray(Charsets.UTF_8).size)
        val store = Store()
        assertFalse(port(store, http = http(body = body)).refreshRemoteConfig())
        assertNull(store.state)
    }

    @Test fun unknownAndUnderstatedLengthsStopStreamingBeforeBodyIsConsumed() {
        for ((declaredLength, nonAscii) in listOf(-1L to false, 1L to false, -1L to true)) {
            val store = Store()
            val stream = CountingBody(declaredLength, nonAscii)
            assertFalse(port(store, http = streamingHttp(stream)).refreshRemoteConfig())
            assertNull(store.state)
            // Okio may prefetch one 8KiB segment; the whole 1MiB body must never be drained.
            assertTrue("bounded read: ${stream.bytesRead}", stream.bytesRead <= 64 * 1024 + 8192)
            assertTrue(stream.closed)
        }
    }

    @Test fun declaredOversizedBodyRejectedWithoutReading() {
        val stream = CountingBody(1024 * 1024L)
        assertFalse(port(Store(), http = streamingHttp(stream)).refreshRemoteConfig())
        assertEquals(0L, stream.bytesRead)
        assertTrue(stream.closed)
    }

    private fun streamingHttp(body: ResponseBody): OkHttpClient =
        DevicePortImpls.PortHttpClients.appConfig.newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic-stream").body(body).build()
        }.build()

    private class CountingBody(private val declaredLength: Long, private val nonAscii: Boolean = false) : ResponseBody() {
        var bytesRead = 0L
        var closed = false
        private val stream = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = minOf(byteCount, 1024 * 1024L - bytesRead)
                if (count == 0L) return -1
                val pattern = if (nonAscii) "界".toByteArray(Charsets.UTF_8) else byteArrayOf(' '.code.toByte())
                sink.write(ByteArray(count.toInt()) { pattern[((bytesRead + it) % pattern.size).toInt()] })
                bytesRead += count
                return count
            }
            override fun timeout() = Timeout.NONE
            override fun close() { closed = true }
        }.buffer()
        override fun contentType() = null
        override fun contentLength() = declaredLength
        override fun source() = stream
    }

    @Test fun staleVersionNeverRollsBackPersistedConfig() {
        val store = Store().apply { state = DevicePortImpls.AppConfig.PersistedRuntimeWindow(5, true, 60, 120) }
        val older = validSnapshot.replace("\"version\":2", "\"version\":4")
        assertFalse(port(store, http = http(body = older)).refreshRemoteConfig())
        assertEquals(5L, store.state?.version)
    }

    @Test fun sameVersionIdempotentReapplySucceeds() {
        val store = Store().apply { state = DevicePortImpls.AppConfig.PersistedRuntimeWindow(2, true, 480, 1320) }
        assertTrue(port(store, http = http(body = validSnapshot)).refreshRemoteConfig())
        assertEquals(2L, store.state?.version)
    }

    @Test fun newerVersionAdvancesPersistedConfig() {
        val store = Store().apply { state = DevicePortImpls.AppConfig.PersistedRuntimeWindow(1, false, 0, 1439) }
        assertTrue(port(store, http = http(body = validSnapshot)).refreshRemoteConfig())
        assertEquals(2L, store.state?.version)
        assertEquals(true, store.state?.enabled)
    }

    @Test fun failedPersistOrTornReadBackIsHonestFailure() {
        val store = Store()
        store.failApply = true
        assertFalse(port(store, http = http(body = validSnapshot)).refreshRemoteConfig())
        // 读回不一致（apply 报成功但读回仍为旧值——半套/撕裂形态）：不得报成功。
        val applied = Store()
        val tornRead: () -> DevicePortImpls.AppConfig.PersistedRuntimeWindow? =
            { DevicePortImpls.AppConfig.PersistedRuntimeWindow(1, false, 0, 0) }
        assertFalse(
            DevicePortImpls.AppConfig(applied.apply, tornRead, { auth() }, http(body = validSnapshot)).refreshRemoteConfig(),
        )
    }

    @Test fun nonLoopbackHttpOriginIsRefusedBeforeSend() {
        val store = Store()
        var calls = 0
        assertFalse(
            port(store, authorization = { auth(origin = "http://192.0.2.10:8080/") }, http = http(body = validSnapshot, seen = { calls++ }))
                .refreshRemoteConfig(),
        )
        assertEquals(0, calls)
    }
}
