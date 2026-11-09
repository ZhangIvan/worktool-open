/* Copyright 2026 WorkTool-Open contributors. Apache-2.0; see repository LICENSE. */
package cn.worktool.open.app

import android.content.Context
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** Seed ciphertext only; reads never create a wrapping key or replace an identity. */
class SigningSeedStore(context: Context) {
    private val storage = EncryptedSigningSeedStore(context, "product_ed25519_seed", "product_ed25519_seed_wrap")
    fun loadSeedHex(): String? = storage.loadSeedHex()
    fun saveSeedHex(seedHex: String) = storage.saveSeedHex(seedHex)
}

/** Shared strict implementation; wrappers retain their existing namespaces and aliases. */
internal class EncryptedSigningSeedStore(context: Context, prefsName: String, private val alias: String) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val storage = SigningSeedPersistence(
        read = { prefs.getString("seed_hex_enc", null) },
        write = { prefs.edit().putString("seed_hex_enc", it).commit() },
        encrypt = { plain ->
            val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key(true)) }
            cipher.iv + cipher.doFinal(plain)
        },
        decrypt = { blob ->
            check(blob.size == IV_LEN + 32 + 16)
            Cipher.getInstance(TRANSFORM).run {
                init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, blob, 0, IV_LEN))
                doFinal(blob, IV_LEN, blob.size - IV_LEN)
            }
        },
    )
    fun loadSeedHex(): String? = synchronized(guard) { storage.load() }
    fun saveSeedHex(seedHex: String) = synchronized(guard) { storage.save(seedHex) }

    private fun key(create: Boolean): javax.crypto.SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? javax.crypto.SecretKey)?.let { return it }
        check(create && !prefs.contains("seed_hex_enc")) { "Signing identity wrapping key unavailable" }
        val generator = javax.crypto.KeyGenerator.getInstance("AES", PROVIDER)
        generator.init(android.security.keystore.KeyGenParameterSpec.Builder(alias,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }
    private companion object {
        val guard = Any()
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12
    }
}
