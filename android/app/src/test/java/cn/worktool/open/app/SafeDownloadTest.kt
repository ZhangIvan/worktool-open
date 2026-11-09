package cn.worktool.open.app

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.core.protocol.WeworkMessageBean
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.intent.IntentNormalizer
import cn.worktool.open.feature.executor.intent.NormalizedIntent
import cn.worktool.open.feature.executor.ports.DownloadFileName
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/** All filesystem effects belong to a new synthetic root. No devices, sockets or external services. */
class SafeDownloadTest {
    private fun owned(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("safe-download-owned-").toFile().canonicalFile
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

    private val rejected = listOf(
        "", " ", ".", "..", "../synthetic-marker.bin", "..\\synthetic-marker.bin",
        "a/b", "a\\b", "a//b", "a\\\\b", "/synthetic-marker.bin", "C:\\marker.bin",
        "C:marker.bin", "../downloads-prefix/marker.bin", "a\u0000b", "a\nb", "a\u007fb",
        "a.", "a ", "x".repeat(256), "中".repeat(86),
    )

    @Test fun rejectsPathsBeforeOpeningBodyAndPreservesOwnedSibling() = owned { root, dir ->
        val marker = File(root, "synthetic-marker.bin").apply { writeText("original") }
        rejected.forEach { name ->
            var opened = false
            assertFalse(name, DownloadFileName.isValid(name))
            assertFalse(name, downloadTo(dir, name) { opened = true; "bad".byteInputStream() })
            assertFalse(name, opened)
            assertEquals("original", marker.readText())
        }
        assertFalse("Rejected names create no directories", dir.exists())
    }

    @Test fun validUnicodeAndSpacesKeepExactNameAndCloseBody() = owned { _, dir ->
        val name = "中文 报告.txt"
        var closed = false
        val source = object : java.io.ByteArrayInputStream("complete".toByteArray()) {
            override fun close() { closed = true; super.close() }
        }
        assertTrue(downloadTo(dir, name) { source })
        assertTrue(closed)
        assertEquals(listOf(name), dir.list()!!.toList())
        assertEquals("complete", File(dir, name).readText())
    }

    @Test fun existingFileAndDirectoryAreNeverChanged() = owned { _, dir ->
        dir.mkdir()
        val target = File(dir, "existing.bin").apply { writeText("original") }
        var opened = false
        assertFalse(downloadTo(dir, target.name) { opened = true; null })
        assertFalse(opened)
        assertEquals("original", target.readText())
        assertFalse(downloadTo(dir, target.name) { "replacement".byteInputStream() })
        assertEquals("original", target.readText())
        val folder = File(dir, "existing-folder").apply { mkdir() }
        assertFalse(downloadTo(dir, folder.name) { "replacement".byteInputStream() })
        assertTrue(folder.isDirectory)
        assertEquals(setOf("existing.bin", "existing-folder"), dir.list()!!.toSet())
    }

    @Test fun missingBodyPartialReadAndCloseFailureLeaveNoPublishedFileOrFragments() = owned { _, dir ->
        assertFalse(downloadTo(dir, "missing.bin") { null })
        var closed = false
        val partial = object : InputStream() {
            var reads = 0
            override fun read(): Int { if (reads++ >= 4) throw IOException("synthetic partial"); return 65 }
            override fun close() { closed = true }
        }
        assertFalse(downloadTo(dir, "partial.bin") { partial })
        assertTrue(closed)
        assertFalse(downloadTo(dir, "close.bin") {
            object : java.io.ByteArrayInputStream("complete".toByteArray()) {
                override fun close() { throw IOException("synthetic close failure") }
            }
        })
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun zeroByteBodyIsACompleteClosedFile() = owned { _, dir ->
        var closed = false
        assertTrue(downloadTo(dir, "empty.bin") {
            object : java.io.ByteArrayInputStream(byteArrayOf()) {
                override fun close() { closed = true }
            }
        })
        assertTrue(closed)
        assertTrue(File(dir, "empty.bin").isFile)
        assertEquals(0L, File(dir, "empty.bin").length())
        assertEquals(listOf("empty.bin"), dir.list()!!.toList())
    }

    @Test fun simultaneousSameNamePublishesExactlyOneCompleteFile() = owned { _, dir ->
        val bothReading = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf("first-complete", "second-complete").map { content ->
                pool.submit<Boolean> {
                    downloadTo(dir, "same.bin") {
                        object : java.io.ByteArrayInputStream(content.toByteArray()) {
                            var first = true
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (first) {
                                    first = false
                                    bothReading.countDown()
                                    check(release.await(10, TimeUnit.SECONDS))
                                }
                                return super.read(b, off, len)
                            }
                        }
                    }
                }
            }
            assertTrue(bothReading.await(10, TimeUnit.SECONDS))
            assertFalse("Consumer target absent while bodies are in progress", File(dir, "same.bin").exists())
            assertEquals("No partial files in consumer directory", emptyList<String>(), dir.list()!!.toList())
            release.countDown()
            assertEquals(1, futures.count { it.get(10, TimeUnit.SECONDS) })
            assertTrue(File(dir, "same.bin").readText() in listOf("first-complete", "second-complete"))
            assertEquals(listOf("same.bin"), dir.list()!!.toList())
        } finally { release.countDown(); pool.shutdownNow(); pool.awaitTermination(10, TimeUnit.SECONDS) }
    }

    private fun normalize(name: String): NormalizedIntent = IntentNormalizer(setOf(MessageTypes.PUSH_FILE)).normalize(
        WeworkMessageBean(type = MessageTypes.PUSH_FILE, extras = mapOf(
            "titleList" to JsonArray(listOf(JsonPrimitive("synthetic target"))),
            "objectName" to JsonPrimitive(name),
            "fileUrl" to JsonPrimitive("https://synthetic.invalid/no-network"),
            "fileType" to JsonPrimitive("file"),
        )),
    )

    @Test fun actualNormalizerAndRemotePortUseTheSameFilenameRuleAndWriter() = owned { root, dir ->
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("synthetic").body("port-body".toResponseBody()).build()
        }.build()
        val port = DevicePortImpls.RemoteFiles(root, client)
        rejected.forEach { name ->
            assertTrue(name, normalize(name) is NormalizedIntent.Invalid)
            assertFalse(port.fetch("https://synthetic.invalid/no-network", name))
        }
        assertEquals(0, calls.get())
        val intent = (normalize("中文 报告.txt") as NormalizedIntent.Valid).intent as CommandIntent.PushFile
        assertTrue(port.fetch(intent.fileUrl, intent.objectName))
        assertEquals("port-body", File(dir, intent.objectName).readText())
        assertEquals(1, calls.get())
        assertFalse(port.fetch(intent.fileUrl, intent.objectName))
        assertEquals("port-body", File(dir, intent.objectName).readText())
    }
}
