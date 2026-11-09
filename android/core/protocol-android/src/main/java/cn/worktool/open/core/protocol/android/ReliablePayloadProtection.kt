package cn.worktool.open.core.protocol.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface ReliablePayloadProtection {
    fun seal(identity: String, plain: ByteArray): ByteArray
    fun open(identity: String, sealed: ByteArray): ByteArray
}

/** No construction/key creation on disabled path. Missing key for existing DB is an error, never reset. */
class AndroidReliablePayloadProtection private constructor(private val key: SecretKey) : ReliablePayloadProtection {
    override fun seal(identity: String, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }
    override fun open(identity: String, sealed: ByteArray): ByteArray {
        require(sealed.size > 29 && sealed[0] == 1.toByte()) { "Unknown/corrupt protected payload" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(1,13)))
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(sealed.copyOfRange(13,sealed.size))
    }
    companion object {
        /** Candidate installation path: never generates or repairs a missing key. */
        internal fun forExistingCredentialKey(): AndroidReliablePayloadProtection {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey("wt_protocol_credential_key", null) as? SecretKey
                ?: error("Existing credential key unavailable; recovery installation held")
            return AndroidReliablePayloadProtection(key)
        }

        internal fun forRecoveryReference(reference: String): AndroidReliablePayloadProtection {
            if (reference == "credential-key-v1") return forExistingCredentialKey()
            require(reference.matches(Regex("worktool[.]recovery[.]v2[.][0-9a-f]{32}")))
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return AndroidReliablePayloadProtection(store.getKey(reference, null) as? SecretKey
                ?: error("Independent recovery key missing"))
        }

        /** Only called after the independent domain's durable exclusive reservation. */
        internal fun createRecoveryReference(reference: String): AndroidReliablePayloadProtection {
            require(reference.matches(Regex("worktool[.]recovery[.]v2[.][0-9a-f]{32}")))
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            check(!store.containsAlias(reference)) { "Recovery alias occupied" }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(reference, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            return AndroidReliablePayloadProtection(generator.generateKey())
        }

        fun forSyntheticStore(alias: String, existingDatabase: Boolean): AndroidReliablePayloadProtection {
            require(alias.startsWith("worktool.synthetic.reliable.v1."))
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            if (existing != null) return AndroidReliablePayloadProtection(existing)
            check(!existingDatabase) { "Existing journal key unavailable; hold and retain database" }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            return AndroidReliablePayloadProtection(generator.generateKey())
        }
    }
}
