package cn.worktool.open.app

import cn.worktool.open.core.protocol.LogUploadAuthorization
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Current production writer -> day ZIP -> OkHttp body, with synthetic data only.
 * Random multipart boundaries and ZIP timestamps are retained, never normalized.
 * Optional export is create-only; the orchestration must allocate a fresh run folder.
 */
class LogUploadFixtureExportTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun currentProducerExportsExactBytesWithoutHandcraftedMultipart() {
        val logs = temp.newFolder("synthetic-logs")
        val now = System.currentTimeMillis()
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        LogStoreWriter.appendLineChecked(logs, { now }, "synthetic-510 unicode snowman=\u2603 complete")
        LogStoreWriter.appendLineChecked(logs, { now }, "Authorization: Bearer synthetic-never-export")
        val zip = checkNotNull(DevicePortImpls.Logs { logs }.collectDayLogZip(date))
        val content = ZipInputStream(zip.inputStream()).use { stream ->
            assertNotNull(stream.nextEntry)
            stream.readBytes().toString(Charsets.UTF_8)
        }
        assertTrue(content.contains("synthetic-510 unicode snowman=\u2603 complete"))
        assertFalse(content.contains("synthetic-never-export"))
        var raw: ByteArray? = null
        var contentType: String? = null
        val client = DevicePortImpls.PortHttpClients.logUpload.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/robot/clientLog/upload", request.url.encodedPath)
            assertEquals("synthetic-device-e2e", request.header("X-Device-ID"))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            raw = buffer.readByteArray()
            contentType = request.body!!.contentType().toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic capture, not a server receipt").body("{\"code\":0}".toResponseBody()).build()
        }.build()
        val auth = LogUploadAuthorization("https://synthetic.invalid/", "synthetic-device-e2e", "ab".repeat(32)) { true }
        val attempt = checkNotNull(DevicePortImpls.LogUpload({ auth }, client).beginAttempt())
        assertTrue(attempt.uploadLogZip("synthetic-current.zip", zip))
        assertFalse(attempt.uploadLogZip("synthetic-current.zip", zip)) // consumed, no recapture/retry
        assertNotNull(raw)
        assertTrue(contentType!!.startsWith("multipart/form-data; boundary="))
        System.getenv("WT_CLIENTLOG_EXPORT_DIR")?.let { path ->
            val dir = File(path)
            require(dir.isDirectory) { "export directory must already exist" }
            fun write(name: String, bytes: ByteArray) {
                val file = File(dir, name)
                check(file.createNewFile()) { "refuse stale fixture overwrite: $name" }
                file.writeBytes(bytes)
            }
            fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            write("request.multipart", raw!!)
            write("request.contenttype", contentType!!.toByteArray(Charsets.UTF_8))
            write("expected.zip", zip)
            write("expected-log.txt", content.toByteArray(Charsets.UTF_8))
            write("producer.sha256", (sha(raw!!) + "  request.multipart\n" + sha(zip) + "  expected.zip\n").toByteArray())
        }
    }
}
