package cn.worktool.open.app

import cn.worktool.open.core.protocol.LogUploadAuthorization
import java.io.File
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-8（2026-11-17）：510 日志上传双端真字节闭环的端侧。
 * 生产者侧（常驻）：捕获真实 OkHttp multipart 请求，锁定 part 序列/字段名/值与
 * file part 字节——Go 消费侧（server api/clientlog_crossend_test.go）吃同一生产的
 * 原字节文件过完整 handler。消费者侧（env 门控，R0 recovery 同款纪律）：
 * WT_CLIENTLOG_HTTP_FIXTURES 指向含 clientlog-response-go-actual.json 的目录时，
 * 用 Go 实际 200 响应原字节回放断言 code==0 判成功；未设 env 时跳过（assumeNotNull）。
 */
class LogUploadCrossEndContractTest {
    private val token = "ab".repeat(32)
    private fun auth() = LogUploadAuthorization("https://synthetic.invalid/", "synthetic-device-e2e", token) { true }

    private fun capturingClient(seen: (Request) -> Unit, code: Int = 200, body: String = "{\"code\":0}") =
        DevicePortImpls.PortHttpClients.logUpload.newBuilder().addInterceptor { chain ->
            seen(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                .message("synthetic").body(body.toResponseBody()).build()
        }.build()

    @Test fun realProducerMultipartCarriesTheContractedPartSequence() {
        var bodyBytes: ByteArray? = null
        var contentType: String? = null
        var url: String? = null
        var authHeader: String? = null
        var deviceHeader: String? = null
        val port = DevicePortImpls.LogUpload({ auth() }, capturingClient({ request ->
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            bodyBytes = buffer.readByteArray()
            contentType = request.body!!.contentType().toString()
            url = request.url.toString()
            authHeader = request.header("Authorization")
            deviceHeader = request.header("X-Device-ID")
        }))
        val zip = byteArrayOf(80, 75, 3, 4, 5, 6)
        assertTrue(port.uploadLogZip("synthetic.zip", zip))
        assertEquals("https://synthetic.invalid/robot/clientLog/upload", url)
        assertEquals("Bearer $token", authHeader)
        assertEquals("synthetic-device-e2e", deviceHeader)
        val ct = assertNotNull(contentType).toString()
        assertTrue(ct.startsWith("multipart/form-data; boundary="))
        // part 序列：clientVersion → deviceInfo → file（与 Go handler 的字段白名单对齐；
        // Go 侧 testdata 原字节文件与本结构同形——boundary 每次随机，结构必须稳定）。
        val boundary = ct.substringAfter("boundary=").trim()
        val text = String(bodyBytes!!)
        val names = Regex("name=\"([a-zA-Z]+)\"").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("clientVersion", "deviceInfo", "file"), names)
        assertTrue(text.contains("filename=\"synthetic.zip\""))
        assertTrue(text.contains("application/zip"))
        // file part 的正文字节（最后一个 part，去掉 闭合boundary 与 CRLF）与上传 zip 一致。
        val lastPart = text.substringAfterLast("name=\"file\"").substringAfter("\r\n\r\n")
        val cleaned = lastPart.removeSuffix("\r\n").removeSuffix("--$boundary--").removeSuffix("\r\n")
        assertEquals(String(zip), cleaned)
        // 请求头无 robotId 冒充（身份只走设备头+token）。
        assertFalse(text.contains("name=\"robotId\""))
    }

    @Test fun goActualResponseBytesAreAcceptedAndBusinessCodesFail() {
        // env 门控（R0 recovery 同款 assumeNotNull 纪律：未设 env 如实计 skip，不静默通过）
        val directory = System.getenv("WT_CLIENTLOG_HTTP_FIXTURES")
        org.junit.Assume.assumeNotNull(directory)
        val bytes = File(directory!!, "clientlog-response-go-actual.json").readBytes()
        assertTrue(
            DevicePortImpls.LogUpload({ auth() }, capturingClient({}, code = 200, body = String(bytes)))
                .uploadLogZip("synthetic.zip", byteArrayOf(80, 75)),
        )
        for (bad in listOf(400, 401, 429, 500)) {
            assertFalse(
                DevicePortImpls.LogUpload({ auth() }, capturingClient({}, code = bad, body = String(bytes)))
                    .uploadLogZip("synthetic.zip", byteArrayOf(80, 75)),
            )
        }
        // 业务错误信封（code != 0）同样失败。
        assertFalse(
            DevicePortImpls.LogUpload({ auth() }, capturingClient({}, code = 200, body = "{\"code\":101001}"))
                .uploadLogZip("synthetic.zip", byteArrayOf(80, 75)),
        )
    }

    private fun assertNotNull(value: String?): String? {
        org.junit.Assert.assertNotNull(value)
        return value
    }
}
