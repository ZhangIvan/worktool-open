package cn.worktool.open.core.protocol

/** Ephemeral authorization for one session origin. Deliberately not a data class:
 * generated toString/copy methods must not expose or accidentally rebind the token.
 */
class LogUploadAuthorization(
    val baseUrl: String,
    val deviceId: String,
    val tokenHex: String,
    private val current: () -> Boolean,
) {
    fun isCurrent(): Boolean = current()
    override fun toString(): String = "LogUploadAuthorization(redacted)"
}
