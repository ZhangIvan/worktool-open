package cn.worktool.open.app

/** Injectable storage seam; no missing/corrupt ciphertext may silently become a fresh identity. */
internal class SigningSeedPersistence(
    private val read: () -> String?,
    private val write: (String) -> Boolean,
    private val encrypt: (ByteArray) -> ByteArray,
    private val decrypt: (ByteArray) -> ByteArray,
) {
    fun load(): String? {
        val blob = try { read() } catch (_: Exception) { unavailable() } ?: return null
        return try {
            val plain = decrypt(decode(blob))
            check(plain.size == 32)
            encode(plain)
        } catch (_: Exception) { unavailable() }
    }

    fun save(seed: String) {
        try {
            val plain = decode(seed)
            check(plain.size == 32)
            val previous = load()
            check(previous == null || previous == seed)
            check(write(encode(encrypt(plain))))
            check(load() == seed)
        } catch (_: Exception) { unavailable() }
    }

    private fun unavailable(): Nothing = throw IllegalStateException("Signing identity storage unavailable")
    private fun decode(value: String): ByteArray {
        require(value.isNotEmpty() && value.length % 2 == 0 && value.all { it in ("01234567" + "89abcdef") })
        return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    private fun encode(value: ByteArray) = value.joinToString("") { "%02x".format(it) }
}
