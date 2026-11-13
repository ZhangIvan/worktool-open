package cn.worktool.open.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test

/**
 * X07 附件链离线面·224 卡片链 icon 预取生产端口（Wave3 R4）：把
 * PushLinkExecutor.prefetchIconStep 的既有下载面（固定 objectName=link-icon →
 * DevicePortImpls.RemoteFiles → SafeDownload.downloadTo）各分支测试化：
 * 下载校验（HTTP 失败不发布）/字节保真（SHA-256 比对，测试侧仪器——产品侧
 * 散列校验在既有面不存在，维持 X07 gap 登记）/临时文件生命周期（staging
 * 残件零遗留）/同名不覆盖（link-icon 固定名二次预取必失败且不动首件）。
 *
 * 登记不做（X07 范围声明）：过期 URL/重定向/企微选择面=设计门或实机；
 * body 大小上限与产品侧散列校验=既有面不存在（非本批实现）。
 * 全部合成：OkHttp 拦截器供给响应体，零网络零设备。
 */
class LinkIconPrefetchDownloadTest {
    private val iconUrl = "https://synthetic.invalid/icon.png"
    private val iconName = "link-icon" // 224 prefetchIconStep 固定 objectName

    private fun owned(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("link-icon-owned-").toFile().canonicalFile
        val downloads = File(root, "downloads")
        check(downloads.canonicalFile.toPath().startsWith(root.toPath()))
        try {
            block(root, downloads)
            assertFalse("No owned staging remnants", root.list()!!.any { it.startsWith(".download-") })
        } finally {
            check(root.canonicalFile == root)
            root.deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun client(respond: () -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            respond().newBuilder().request(chain.request()).build()
        }.build()

    private fun ok(body: ByteArray): Response = Response.Builder()
        .request(okhttp3.Request.Builder().url(iconUrl).build())
        .protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
        .body(body.toResponseBody("image/png".toMediaType())).build()

    /** 交付部分字节后在 EOF 处抛错：流的形态=有数据但非完整收尾（中途故障注入）。 */
    private fun partialThenFail(prefix: ByteArray): Response = Response.Builder()
        .request(okhttp3.Request.Builder().url(iconUrl).build())
        .protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
        .body(object : ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource =
                object : ForwardingSource(prefix.inputStream().source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n == -1L) throw IOException("synthetic mid-body failure")
                        return n
                    }
                }.buffer()
        }).build()

    @Test fun `icon download publishes complete file byte-identical with no staging remnants`() = owned { root, dir ->
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val port = DevicePortImpls.RemoteFiles(root, client { ok(bytes) })
        assertTrue(port.fetch(iconUrl, iconName))
        val published = File(dir, iconName)
        assertTrue(published.isFile)
        assertEquals("字节保真（SHA-256 比对，测试仪器非产品校验）", sha256(bytes), sha256(published.readBytes()))
        assertEquals(listOf(iconName), dir.list()!!.toList())
    }

    @Test fun `http failure publishes nothing and leaves no fragments`() = owned { root, dir ->
        listOf(404, 500).forEach { code ->
            val port = DevicePortImpls.RemoteFiles(root, client {
                Response.Builder()
                    .request(okhttp3.Request.Builder().url(iconUrl).build())
                    .protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
                    .body(ByteArray(0).toResponseBody(null)).build()
            })
            assertFalse("HTTP $code 必须失败", port.fetch(iconUrl, iconName))
        }
        assertFalse("零发布", File(dir, iconName).exists())
    }

    @Test fun `second prefetch of fixed icon name never overwrites the first`() = owned { root, dir ->
        val first = "first-icon-bytes".toByteArray()
        val port = DevicePortImpls.RemoteFiles(root, client { ok(first) })
        assertTrue(port.fetch(iconUrl, iconName))
        // link-icon 固定名：已存在同名目标 → 二次预取失败且不动首件（不覆盖语义）
        val second = "second-icon-bytes".toByteArray()
        assertFalse(port.fetch(iconUrl, iconName))
        assertEquals(sha256(first), sha256(File(dir, iconName).readBytes()))
    }

    @Test fun `interrupted body publishes nothing and leaves no fragments`() = owned { root, dir ->
        val port = DevicePortImpls.RemoteFiles(root, client { partialThenFail("partial-icon".toByteArray()) })
        assertFalse(port.fetch(iconUrl, iconName))
        assertFalse("中断流零发布", File(dir, iconName).exists())
        assertEquals("下载目录不存在或为空", 0, dir.list { _, _ -> true }?.size ?: 0)
    }
}
