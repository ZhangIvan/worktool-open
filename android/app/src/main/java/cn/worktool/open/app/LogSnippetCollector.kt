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

/**
 * SR-06 打包导出共享策略（裁决 A-510，2026-11-12）：514 片段导出与 510 日包 zip
 * 使用**同一规则集与预算**——敏感行排除正则 + 原始字节预算常量在此单点维护，
 * 两条打包路径均引用本对象，不各自另造规则（规则漂移面=0）。
 */
internal object LogExportPolicy {

    /** 敏感行整行排除（514 既有规则，原文迁移——含凭据赋值/头字段/32+ 位不透明串）。 */
    val SENSITIVE_LINE: Regex =
        Regex("""(?i)token|password|passwd|pwd|secret|authorization|bearer|cookie|credential|api[\s_-]?key|private[\s_-]?key|session[\s_-]?key|密码|密钥|口令|[A-Za-z0-9+/_=-]{32,}""")

    /** 打包原始（未压缩）字节预算：514 既有值。契约 docs/10:54（510 行）未定数值，
     *  裁决 A-510 取 514 同值（128 KiB）——不发明新值。 */
    const val MAX_RAW_BYTES: Int = 128 * 1024

    /** base64 出站预算（仅 514 gzip+base64 载荷适用；510 zip 走文件上传通道不用）。 */
    const val MAX_BASE64_BYTES: Int = 80 * 1024
}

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
                    if (LogExportPolicy.SENSITIVE_LINE.containsMatchIn(checked)) { excludedSensitiveLines++; continue }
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

        /** 预算/敏感行规则已迁 [LogExportPolicy]（510/514 共享单源）；别名保留既有引用面。 */
        const val MAX_RAW_BYTES = LogExportPolicy.MAX_RAW_BYTES
        const val MAX_BASE64_BYTES = LogExportPolicy.MAX_BASE64_BYTES
    }
}
