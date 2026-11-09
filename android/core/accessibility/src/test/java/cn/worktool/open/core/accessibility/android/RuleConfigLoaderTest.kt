package cn.worktool.open.core.accessibility.android

import cn.worktool.open.core.accessibility.rules.RuleConfigException
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

/** Real parser and streams; only the Android asset opener is replaced. */
class RuleConfigLoaderTest {
    private val defaultFile = RuleConfigLoader.DEFAULT_FILE
    private val sampleFile = RuleConfigLoader.SAMPLE_FILE
    private fun config(id: String) = """{"version":1,"selectors":[{"id":"$id","match":{"text":"synthetic"}}]}"""

    private class Assets(val files: Map<String, String> = emptyMap(), val open: ((String) -> InputStream)? = null) {
        val opened = mutableListOf<String>()
        fun openAsset(name: String): InputStream {
            opened.add(name)
            return open?.invoke(name) ?: (files[name] ?: throw FileNotFoundException(name)).byteInputStream()
        }
    }

    private fun load(assets: Assets, fallback: Boolean = true) =
        RuleConfigLoader.loadAsset(defaultFile, fallback, assets::openAsset)

    private fun rejected(assets: Assets, opens: List<String> = listOf(defaultFile), cause: Throwable? = null, fallback: Boolean = true) {
        val error = assertThrows(RuleConfigException::class.java) { load(assets, fallback) }
        assertEquals(opens, assets.opened)
        if (cause != null) assertSame(cause, error.cause)
    }

    @Test fun validDefaultDoesNotOpenSample() {
        val assets = Assets(mapOf(defaultFile to config("default"), sampleFile to "{"))
        assertNotNull(load(assets).selector("default"))
        assertEquals(listOf(defaultFile), assets.opened)
    }

    @Test fun missingDefaultUsesSample() {
        val assets = Assets(mapOf(sampleFile to config("sample")))
        assertNotNull(load(assets).selector("sample"))
        assertEquals(listOf(defaultFile, sampleFile), assets.opened)
    }

    @Test fun invalidDefaultDoesNotUseSample() {
        for (invalid in listOf("", "  ", "{", config("default").replace("\"version\":1", "\"version\":2"), """{"version":1,"selectors":[{}]}""")) {
            rejected(Assets(mapOf(defaultFile to invalid, sampleFile to config("sample"))))
        }
    }

    @Test fun openIoAndPermissionFailuresDoNotUseSample() {
        for (failure in listOf(IOException("synthetic"), SecurityException("synthetic"))) {
            rejected(Assets(open = { throw failure }), cause = failure)
        }
    }

    @Test fun readFailuresDoNotUseSampleAndCloseStream() {
        for (failure in listOf(IOException("read"), FileNotFoundException("read"))) {
            var closed = false
            rejected(Assets(open = { object : InputStream() {
                override fun read(): Int = throw failure
                override fun close() { closed = true }
            } }), cause = failure)
            assertTrue(closed)
        }
    }

    @Test fun closeFailuresDoNotUseSample() {
        for (failure in listOf(IOException("close"), FileNotFoundException("close"))) {
            rejected(Assets(open = { object : ByteArrayInputStream(config("default").toByteArray()) {
                override fun close() { throw failure }
            } }), cause = failure)
        }
    }

    @Test fun readAndCloseFailuresPreserveCauseAndSuppressedError() {
        val read = IOException("read")
        val close = FileNotFoundException("close")
        rejected(Assets(open = { object : InputStream() {
            override fun read(): Int = throw read
            override fun close() { throw close }
        } }), cause = read)
        assertSame(close, read.suppressed.single())
    }

    @Test fun invalidOrMissingSampleFailsWithoutRetry() {
        rejected(Assets(mapOf(sampleFile to "{")), listOf(defaultFile, sampleFile))
        rejected(Assets(), listOf(defaultFile, sampleFile))
    }

    @Test fun sampleIoFailureIsPreserved() {
        val failure = IOException("sample")
        rejected(Assets(open = { name ->
            if (name == defaultFile) throw FileNotFoundException(name)
            throw failure
        }), listOf(defaultFile, sampleFile), failure)
    }

    @Test fun explicitAssetLoadNeverFallsBack() {
        rejected(Assets(mapOf(sampleFile to config("sample"))), fallback = false)
    }
}
