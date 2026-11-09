package cn.worktool.open.app

import cn.worktool.open.core.protocol.LogUploadAuthorization
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class LogUploadAuthorizationTest {
    private val token = "ab".repeat(32)
    private fun auth(current: () -> Boolean = { true }, origin: String = "https://synthetic.invalid/") =
        LogUploadAuthorization(origin, "synthetic-device", token, current)
    private fun client(code: Int = 200, body: String = "{\"code\":0}", seen: (Request) -> Unit = {}) =
        DevicePortImpls.PortHttpClients.logUpload.newBuilder().addInterceptor { chain ->
            seen(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                .message("synthetic").body(body.toResponseBody()).build()
        }.build()

    @Test fun authenticatesRealPortAndDoesNotClaimRobotIdentity() {
        var count = 0
        val port = DevicePortImpls.LogUpload({ auth() }, client(seen = { request ->
            count++
            assertEquals("https://synthetic.invalid/robot/clientLog/upload", request.url.toString())
            assertTrue(request.body!!.isOneShot())
            assertEquals("Bearer $token", request.header("Authorization"))
            assertEquals("synthetic-device", request.header("X-Device-ID"))
            val bytes = Buffer(); request.body!!.writeTo(bytes)
            val multipart = bytes.readUtf8()
            assertFalse(multipart.contains("name=\"robotId\""))
            assertFalse(multipart.contains(token))
        }))
        assertTrue(port.uploadLogZip("synthetic.zip", byteArrayOf(80, 75)))
        assertEquals(1, count)
        assertFalse(auth().toString().contains(token))
    }

    @Test fun refusesMissingStoppedAndChangedAuthorizationBeforeSend() {
        var calls = 0
        val http = client(seen = { calls++ })
        assertFalse(DevicePortImpls.LogUpload({ null }, http).uploadLogZip("a.zip", byteArrayOf(1)))
        assertFalse(DevicePortImpls.LogUpload({ auth({ false }) }, http).uploadLogZip("a.zip", byteArrayOf(1)))
        var checks = 0
        assertFalse(DevicePortImpls.LogUpload({ auth({ ++checks == 1 }) }, http).uploadLogZip("a.zip", byteArrayOf(1)))
        assertEquals(0, calls)
    }

    @Test fun invalidationDuringInflightDoesNotReportSuccess() {
        var current = true
        val a = auth({ current })
        val port = DevicePortImpls.LogUpload({ a }, client(seen = { current = false }))
        assertFalse(port.uploadLogZip("a.zip", byteArrayOf(1)))
    }

    @Test fun requiresNumericZeroBusinessCodeAndSuccessfulHttp() {
        for (body in listOf("{}", "{\"code\":1}", "{\"code\":\"0\"}", "[]", "<html>", "x".repeat(65537))) {
            assertFalse(DevicePortImpls.LogUpload({ auth() }, client(body = body)).uploadLogZip("a.zip", byteArrayOf(1)))
        }
        for (code in listOf(302, 401, 403, 429, 500)) {
            assertFalse(DevicePortImpls.LogUpload({ auth() }, client(code = code)).uploadLogZip("a.zip", byteArrayOf(1)))
        }
    }

    @Test fun plaintextOnlyPermittedForLiteralLoopbackDiagnostics() {
        var sent = 0
        for (origin in listOf("http://synthetic.invalid/", "http://192.0.2.10/", "http://localhost/")) {
            assertFalse(DevicePortImpls.LogUpload({ auth(origin = origin) }, client(seen = { sent++ }))
                .uploadLogZip("a.zip", byteArrayOf(1)))
        }
        assertEquals(0, sent)
        for (origin in listOf("http://127.0.0.1/", "http://[::1]/", "https://synthetic.invalid/")) {
            assertTrue(DevicePortImpls.LogUpload({ auth(origin = origin) }, client(seen = { sent++ }))
                .uploadLogZip("a.zip", byteArrayOf(1)))
        }
        assertEquals(3, sent)
    }

    @Test fun transportFailureIsUnconfirmedWithoutAutomaticReplay() {
        var calls = 0
        val http = DevicePortImpls.PortHttpClients.logUpload.newBuilder().addInterceptor {
            calls++
            throw java.io.IOException("synthetic response lost")
        }.build()
        assertFalse(http.retryOnConnectionFailure)
        assertFalse(DevicePortImpls.LogUpload({ auth() }, http).uploadLogZip("a.zip", byteArrayOf(1)))
        assertEquals(1, calls)
    }

    @Test fun real503FollowupControlAndOneShotProductionUpload() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val origin = server.url("/").newBuilder().host("127.0.0.1").build()
            println("Synthetic MockWebServer URL host=${server.url("/").host}; explicit host=${origin.host}")
            // Dependency control: retryOnConnectionFailure(false) alone does not prevent 503 follow-ups.
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("{\"code\":0}"))
            val replayable = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("file", "synthetic").build()
            DevicePortImpls.PortHttpClients.logUpload.newCall(Request.Builder().url(origin.newBuilder().addPathSegment("control").build())
                .post(replayable).build()).execute().use { assertEquals(200, it.code) }
            assertEquals(2, server.requestCount)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("{\"code\":0}"))
            val port = DevicePortImpls.LogUpload({ auth(origin = origin.toString()) })
            val lease = port.beginAttempt()!!
            assertFalse(lease.uploadLogZip("synthetic.zip", byteArrayOf(80, 75)))
            assertEquals(3, server.requestCount)
            assertFalse(lease.uploadLogZip("synthetic.zip", byteArrayOf(80, 75)))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun redirectFollowingIsDisabledForCredentialTransport() {
        assertFalse(DevicePortImpls.PortHttpClients.logUpload.retryOnConnectionFailure)
        assertFalse(DevicePortImpls.PortHttpClients.logUpload.followRedirects)
        assertFalse(DevicePortImpls.PortHttpClients.logUpload.followSslRedirects)
    }

    @Test fun rejectsConfiguredAddressCredentialsQueryAndFragmentWithoutSending() {
        var sent = 0
        for (origin in listOf("https://user:pass@synthetic.invalid/", "https://synthetic.invalid/?token=x", "https://synthetic.invalid/#x")) {
            assertFalse(DevicePortImpls.LogUpload({ auth(origin = origin) }, client(seen = { sent++ }))
                .uploadLogZip("a.zip", byteArrayOf(1)))
        }
        assertEquals(0, sent)
    }
}
