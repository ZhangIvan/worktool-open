package cn.worktool.open.feature.executor.ports

/**
 * A display filename, never a relative path. Preserve valid names rather than silently renaming.
 * Reject both separator styles, drive prefixes, controls and trailing dot/space aliases. The
 * 255 UTF-8 byte bound is a filesystem component limit, not a download-body size limit.
 * Chinese characters and internal spaces remain unchanged. Nested paths are not supported.
 */
object DownloadFileName {
    fun isValid(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() } &&
            !name.endsWith('.') && !name.endsWith(' ') &&
            name.toByteArray(Charsets.UTF_8).size <= 255
}
