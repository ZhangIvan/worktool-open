package cn.worktool.open.app

import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.FileSystemException
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

/** Faults are injected, never represented as actual Android or cross-filesystem observations. */
class SafeDownloadFaultTest {
    private fun owned(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("download-fault-owned-").toFile().canonicalFile
        try {
            val dir = File(root, "downloads").apply { mkdir() }
            File(dir, "old.bin").writeText("old-complete")
            block(root, dir)
            assertEquals("old-complete", File(dir, "old.bin").readText())
        } finally {
            check(root.canonicalFile == root)
            root.deleteRecursively()
        }
    }

    private fun rejected(io: DownloadIo) = owned { root, dir ->
        var closed = false
        assertFalse(downloadTo(dir, "new.bin", io) {
            object : java.io.ByteArrayInputStream("new-complete".toByteArray()) {
                override fun close() { closed = true; super.close() }
            }
        })
        assertTrue(closed)
        assertFalse(File(dir, "new.bin").exists())
        assertEquals(listOf("downloads"), root.list()!!.toList())
    }

    @Test fun injectedUnsupportedHardlinkFailsClosed() {
        var publishCalls = 0
        rejected(object : DownloadIo() {
            override fun publish(target: Path, staged: Path) {
                publishCalls++
                throw UnsupportedOperationException("synthetic unsupported")
            }
        })
        assertEquals("The injected publication fault must be reached exactly once", 1, publishCalls)
    }

    @Test fun injectedCrossFilesystemFailsClosed() {
        var publishCalls = 0
        rejected(object : DownloadIo() {
            override fun publish(target: Path, staged: Path) {
                publishCalls++
                throw FileSystemException(target.toString(), staged.toString(), "synthetic EXDEV")
            }
        })
        assertEquals("The injected publication fault must be reached exactly once", 1, publishCalls)
    }

    @Test fun injectedPublishInterruptionFailsClosed() {
        var publishCalls = 0
        rejected(object : DownloadIo() {
            override fun publish(target: Path, staged: Path) {
                publishCalls++
                throw InterruptedIOException("synthetic pre-publication interruption")
            }
        })
        assertEquals("The injected publication fault must be reached exactly once", 1, publishCalls)
    }

    @Test fun injectedPartialWriteFailsClosed() = rejected(object : DownloadIo() {
        override fun output(path: Path): OutputStream = object : FilterOutputStream(super.output(path)) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, minOf(2, len))
                throw IOException("synthetic disk write failure")
            }
        }
        override fun publish(target: Path, staged: Path) { fail("Must not publish partial output") }
    })

    @Test fun injectedOutputCloseFailureFailsClosed() = rejected(object : DownloadIo() {
        override fun output(path: Path): OutputStream = object : FilterOutputStream(super.output(path)) {
            override fun close() { super.close(); throw IOException("synthetic output close failure") }
        }
        override fun publish(target: Path, staged: Path) { fail("Must not publish output with failed close") }
    })

    @Test fun injectedReadInterruptionFailsClosed() = owned { root, dir ->
        var closed = false
        assertFalse(downloadTo(dir, "new.bin") {
            object : java.io.InputStream() {
                override fun read(): Int { throw InterruptedIOException("synthetic read interruption") }
                override fun close() { closed = true }
            }
        })
        assertTrue(closed)
        assertFalse(File(dir, "new.bin").exists())
        assertEquals(listOf("downloads"), root.list()!!.toList())
    }

    @Test fun actualHostLateExistingTargetIsNeverReplaced() = owned { root, dir ->
        val io = object : DownloadIo() {
            override fun publish(target: Path, staged: Path) {
                assertEquals("new-complete", staged.toFile().readText())
                // Synthetic contender appears after the initial existence check, before actual NIO link.
                target.toFile().writeText("contender-complete")
                super.publish(target, staged)
            }
        }
        assertFalse(downloadTo(dir, "new.bin", io) { "new-complete".byteInputStream() })
        assertEquals("contender-complete", File(dir, "new.bin").readText())
        assertEquals(listOf("downloads"), root.list()!!.toList())
    }

    @Test fun injectedCleanupFailureRetainsOnlyOwnedStageAndDoesNotUndoPublication() = owned { root, dir ->
        val cleaned = mutableListOf<Path>()
        val io = object : DownloadIo() {
            override fun cleanup(path: Path) { cleaned.add(path); throw IOException("synthetic cleanup failure") }
        }
        assertTrue(downloadTo(dir, "new.bin", io) { "new-complete".byteInputStream() })
        assertEquals("new-complete", File(dir, "new.bin").readText())
        assertEquals(2, cleaned.size)
        assertTrue(cleaned.all { it.startsWith(root.toPath()) && !it.startsWith(dir.toPath()) })
        assertTrue(cleaned.all { Files.exists(it) })
        assertEquals(setOf("old.bin", "new.bin"), dir.list()!!.toSet())
    }

    @Test fun injectedExceptionAfterActualLinkReturnsFailureButKeepsCompleteTarget() = owned { root, dir ->
        val io = object : DownloadIo() {
            override fun publish(target: Path, staged: Path) {
                assertEquals(Files.getFileStore(target.parent), Files.getFileStore(staged))
                super.publish(target, staged)
                assertTrue(Files.isSameFile(target, staged))
                throw InterruptedIOException("synthetic ambiguous post-publication exception")
            }
        }
        assertFalse(downloadTo(dir, "new.bin", io) { "new-complete".byteInputStream() })
        assertEquals("new-complete", File(dir, "new.bin").readText())
        assertFalse(downloadTo(dir, "new.bin") { "retry-must-not-replace".byteInputStream() })
        assertEquals("new-complete", File(dir, "new.bin").readText())
        assertEquals(listOf("downloads"), root.list()!!.toList())
    }
}
