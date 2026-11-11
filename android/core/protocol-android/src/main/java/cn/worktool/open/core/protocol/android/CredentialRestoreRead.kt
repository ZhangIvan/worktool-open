package cn.worktool.open.core.protocol.android

/** An unreadable existing record is never evidence that this installation is unpaired. */
internal object CredentialRestoreRead {
    fun <T : Any> read(hasRecord: () -> Boolean, decode: () -> T?): T? {
        if (!hasRecord()) return null
        return checkNotNull(decode()) { "Stored credentials unavailable; original record retained" }
    }
}
