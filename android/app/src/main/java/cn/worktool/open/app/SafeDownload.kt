package cn.worktool.open.app

import cn.worktool.open.feature.executor.ports.DownloadFileName
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/**
 * Download into a private attempt directory; publish a fully closed file using a no-replace hard link.
 * Unlike ATOMIC_MOVE, createLink cannot replace a preexisting destination. Unsupported filesystems
 * fail closed. Callers must provide the application's fixed private downloads directory, not a path
 * derived from the request. No defense against malicious filesystem mutation by the same app UID.
 * Successful files are retained; quota/retention and consumer visibility are separate concerns.
 */
internal fun downloadTo(root: File, objectName: String, openBody: () -> InputStream?): Boolean =
    downloadTo(root, objectName, DownloadIo(), openBody)

/** Instance-local fault seam: production always uses the NIO operations below, with no fallback. */
internal open class DownloadIo {
    open fun output(path: Path): OutputStream = Files.newOutputStream(path, CREATE_NEW, WRITE)
    open fun publish(target: Path, staged: Path) { Files.createLink(target, staged) }
    open fun cleanup(path: Path) { Files.deleteIfExists(path) }
}

internal fun downloadTo(root: File, objectName: String, io: DownloadIo, openBody: () -> InputStream?): Boolean {
    if (!DownloadFileName.isValid(objectName)) return false
    var attempt: Path? = null
    var staged: Path? = null
    return try {
        val directory = root.toPath().toAbsolutePath().normalize()
        Files.createDirectories(directory)
        // Reject preexisting redirected roots. The application resolves filesDir before adding downloads.
        if (directory.toRealPath() != directory || !Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
        val target = directory.resolve(objectName)
        if (target.parent != directory || Files.exists(target, NOFOLLOW_LINKS)) return false
        val body = openBody() ?: return false
        body.use { source ->
            // Keep incomplete bodies outside the consumer's downloads directory.
            attempt = Files.createTempDirectory(directory.parent, ".download-")
            staged = attempt!!.resolve("body")
            io.output(staged!!).use { output ->
                source.copyTo(output)
            }
        }
        // Empty files are valid. A missing body or interrupted stream must not publish anything.
        io.publish(target, staged!!)
        true
    } catch (_: Exception) {
        false
    } finally {
        // Only paths allocated by this attempt; never delete or truncate the destination.
        staged?.let { runCatching { io.cleanup(it) } }
        attempt?.let { runCatching { io.cleanup(it) } }
    }
}
