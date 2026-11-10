package cn.worktool.open.app

import cn.worktool.open.core.task.LogRedactor
import cn.worktool.open.feature.executor.ports.LogSnippet
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.GZIPOutputStream
import java.io.ByteArrayOutputStream

/** Bounded local date partitions; exported text always crosses the existing mandatory redactor. */
internal class LogSnippetCollector(private val directory: File) {
    private val filePattern = Regex("worktool_\\((\\d{4})_(\\d{2})_(\\d{2})\\)\\.log")
    private val linePattern = Regex("^\\[?(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})(?:\\.\\d{3})?\\]?")
    private val stampFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(java.time.format.ResolverStyle.STRICT)
    fun byMessage(id: String): LogSnippet? {
        require(id.isNotBlank())
        return collect(null, null, id.takeIf { UUID.matches(it) }) { _, text -> text.contains(id) }
    }
    fun byRange(start: String, end: String): LogSnippet? {
        val from = LocalDateTime.parse(start, stampFormat)
        val to = LocalDateTime.parse(end, stampFormat)
        require(!to.isBefore(from))
        return collect(from.toLocalDate(), to.toLocalDate()) { date, text ->
            val value = linePattern.find(text)?.groupValues?.get(1)
            val stamp = value?.let { runCatching { LocalDateTime.parse("${date.year}-$it", stampFormat) }.getOrNull() }
            stamp != null && stamp.toLocalDate() == date && !stamp.isBefore(from) && !stamp.isAfter(to)
        }
    }
    private fun collect(from: LocalDate?, to: LocalDate?, approvedCorrelationId: String? = null, matches: (LocalDate, String) -> Boolean): LogSnippet? {
        val files = directory.listFiles()?.mapNotNull { f ->
            val match = filePattern.matchEntire(f.name) ?: return@mapNotNull null
            val date = runCatching { LocalDate.of(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt()) }.getOrNull() ?: return@mapNotNull null
            if (!f.isFile || f.canonicalFile.parentFile != directory.canonicalFile || (from != null && date < from) || (to != null && date > to)) null else date to f
        }?.sortedBy { it.first }.orEmpty()
        if (files.size > 32) return truncated()
        var scanned = 0L
        var excludedSensitiveLines = 0
        val correlation = approvedCorrelationId?.let {
            Regex("""(?i)(\b(?:commandId|dispatchId|messageId)["']?\s*[:=]\s*["']?)${Regex.escape(it)}(?=$|[\s"',;}\]])""")
        }
        val body = ByteArrayOutputStream()
        for ((date, file) in files) {
            // Refuse oversized input before readLine can allocate an unbounded line.
            scanned += file.length()
            if (scanned > 16L * 1024 * 1024) return truncated()
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) if (matches(date, line)) {
                    // Conservative export boundary: redact the entire matching line, never just a key/Bearer prefix.
                    val checked = correlation?.replace(line) { it.groupValues[1] + CORRELATION_MARKER } ?: line
                    if (SENSITIVE_FIELD.containsMatchIn(checked)) { excludedSensitiveLines++; continue }
                    val sanitized = LogRedactor.sanitize(checked) // authorized UUID remains replaced in exported text
                    val bytes = (sanitized + "\n").toByteArray(Charsets.UTF_8)
                    if (body.size() + bytes.size > MAX_RAW_BYTES) return truncated()
                    body.write(bytes)
                }
            }
        }
        if (body.size() == 0) return null
        val gzip = ByteArrayOutputStream().also { output -> GZIPOutputStream(output).use { it.write(body.toByteArray()) } }.toByteArray()
        val encoded = Base64.getEncoder().encodeToString(gzip)
        if (encoded.length > MAX_BASE64_BYTES) return truncated()
        return LogSnippet(encoded, false, mapOf("compression" to "gzip", "encoding" to "base64", "charset" to "utf-8",
            "originalBytes" to body.size().toString(), "compressedBytes" to gzip.size.toString(), "payloadBytes" to encoded.length.toString(), "truncated" to "false", "excludedSensitiveLines" to excludedSensitiveLines.toString()))
    }
    private fun truncated() = LogSnippet("", true, emptyMap())
    companion object {
        private const val CORRELATION_MARKER = "[ZCODE-CORRELATION-ID]"
        private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val SENSITIVE_FIELD = Regex("""(?i)token|password|passwd|pwd|secret|authorization|bearer|cookie|credential|api[\s_-]?key|private[\s_-]?key|session[\s_-]?key|密码|密钥|口令|[A-Za-z0-9+/_=-]{32,}""")
        const val MAX_RAW_BYTES = 128 * 1024; const val MAX_BASE64_BYTES = 80 * 1024 }
}
