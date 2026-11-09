/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.crypto

import java.security.PrivateKey

/**
 * Stable seed-backed Ed25519 identities. JCA is preferred for signing, not for
 * replacing key material. Public derivation uses the existing pinned provider.
 * Every newly generated private identity exposes a seed for encrypted persistence.
 * A caller must persist it before pairing and bind its public key after pairing.
 * This API alone cannot recover or prove ownership of a historical pairing.
 */
object Ed25519Keys {

    /** 密钥来源（决定可签名性与审计标注）。 */
    enum class Origin {
        /** JCA signing from the persisted seed; availability is provider-dependent. */
        DEVICE_JCA,

        /** 外部注入公钥（lab 裁决 B；**无私钥，不可签名**→重协商 NOT_RUN）。 */
        EXTERNAL_PUBLIC_ONLY,

        /** 纯 JVM 回退生成/恢复（API 24~32；可签名，种子由调用方加密持久化）。 */
        DEVICE_FALLBACK,
    }

    /** 解析产物：raw 公钥 + 来源 +（可签名路径的）私钥材料。 */
    class SigningKey internal constructor(
        /** raw 32 字节签名公钥（pair-request `ed25519PublicKey` 的字节源）。 */
        val publicRaw: ByteArray,
        /** 公钥小写 hex（直接填 [cn.worktool.open.core.protocol.pair.PairRequest]）。 */
        val publicHex: String,
        val origin: Origin,
        internal val jcaPrivate: PrivateKey?,
        internal val fallbackSeed: ByteArray?,
    ) {
        /** EXTERNAL_PUBLIC_ONLY = false（无私钥；重协商 NOT_RUN，见 [sign]）。 */
        val signCapable: Boolean get() = origin != Origin.EXTERNAL_PUBLIC_ONLY

        /** Signing seed hex (both private-key origins); encrypted persistence permits
         *  [resolve] 的 persistedFallbackSeedHex 复用，保证重复配对公钥稳定）。 */
        val fallbackSeedHex: String? get() = fallbackSeed?.let(Hex::encode)
    }

    @Volatile
    private var jcaProbe: Boolean? = null

    /** JCA Ed25519 能力探针（进程内缓存；true=设备/宿主具备平台路径）。 */
    fun jcaAvailable(): Boolean = jcaProbe ?: probe().also { jcaProbe = it }

    /**
     * Resolve a stable identity, then choose the signing provider.
     *
     * @param externalPublicKeyHex 外部注入公钥（lab 资产；null=无）。形状非法
     *   （非 64 位小写 hex）**fail-closed 抛 [IllegalArgumentException]**，绝不
     *   静默降级（对齐 lab 资产装载语义）。
     * @param persistedFallbackSeedHex 加密存档恢复的回退种子（产品路径；null=无，
     *   回退路径将新生成）。形状非法同样 fail-closed。
     * @throws IllegalStateException 三级全部不可用（回退库自身初始化失败——
     *   理论不可达，防御性响亮失败，不静默返回不可用密钥）。
     */
    fun resolve(
        externalPublicKeyHex: String? = null,
        persistedFallbackSeedHex: String? = null,
    ): SigningKey = resolveInternal(jcaAvailable(), externalPublicKeyHex, persistedFallbackSeedHex)

    // internal：供 JVM 单测直打 JCA 缺席分支（宿主机 SunEC 恒在，无法自然走到）。
    internal fun resolveInternal(
        jcaPreferred: Boolean,
        externalPublicKeyHex: String?,
        persistedFallbackSeedHex: String?,
    ): SigningKey {
        // Identity precedes provider selection. Never replace a saved identity on upgrade.
        if (persistedFallbackSeedHex != null) {
            require(persistedFallbackSeedHex.matches(HEX_32B)) { "Invalid saved signing identity" }
            return signingKeyFromSeed(Hex.decode(persistedFallbackSeedHex), jcaPreferred)
        }
        // Preserve the public-only lab path when no JCA provider is selected.
        if (!jcaPreferred && externalPublicKeyHex != null) {
            require(externalPublicKeyHex.matches(HEX_32B)) { "Invalid external signing public key" }
            return SigningKey(Hex.decode(externalPublicKeyHex), externalPublicKeyHex,
                Origin.EXTERNAL_PUBLIC_ONLY, null, null)
        }
        val seed = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        return signingKeyFromSeed(seed, jcaPreferred)
    }

    private fun signingKeyFromSeed(seed: ByteArray, preferJca: Boolean): SigningKey {
        val publicRaw = Ed25519Fallback.publicFromSeed(seed)
        if (preferJca) {
            try {
                val privateKey = Ed25519.decodePrivatePkcs8(Ed25519.pkcs8FromSeed(seed))
                return SigningKey(publicRaw, Hex.encode(publicRaw), Origin.DEVICE_JCA, privateKey, seed.copyOf())
            } catch (_: java.security.GeneralSecurityException) {
                // Provider lacks import support. Keep the identity, switch implementation only.
            }
        }
        return signingKeyFromFallback(seed)
    }

    /**
     * 签名（spec §5.5.1 重协商：`Ed25519 签名(deviceId|ts|nonce)`）。
     * 按密钥来源路由实现（JCA / 回退），两路径 RFC 8032 官方向量全过且行为
     * 等价（交叉验证互认，见 `Ed25519T26DualPathTest`）。
     *
     * @throws UnsupportedOperationException origin=EXTERNAL_PUBLIC_ONLY（无私钥，
     *   lab 裁决 B 设备重协商 NOT_RUN 的显式契约，调用方须前置检查 signCapable）。
     */
    fun sign(key: SigningKey, message: ByteArray): ByteArray = when (key.origin) {
        Origin.DEVICE_JCA ->
            Ed25519.sign(key.jcaPrivate ?: error("DEVICE_JCA 密钥缺少私钥材料"), message)
        Origin.DEVICE_FALLBACK ->
            Ed25519Fallback.sign(key.fallbackSeed ?: error("DEVICE_FALLBACK 密钥缺少种子"), message)
        Origin.EXTERNAL_PUBLIC_ONLY ->
            throw UnsupportedOperationException(
                "外部注入公钥无私钥（lab 裁决 B）：Ed25519 签名不可用（重协商 NOT_RUN）",
            )
    }

    /**
     * 验签（公钥 raw 字节输入，路径无关）。JCA 可用走 JCA，否则回退——
     * 输入形状非法一律 false（fail-closed，两路径行为等价）。
     */
    fun verify(publicRawKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        verifyInternal(jcaAvailable(), publicRawKey, message, signature)

    // internal：供 JVM 单测直打 JCA 缺席分支（宿主 SunEC 恒在）。
    internal fun verifyInternal(
        jcaAvailable: Boolean,
        publicRawKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean = if (jcaAvailable) {
        Ed25519.verify(publicRawKey, message, signature)
    } else {
        Ed25519Fallback.verify(publicRawKey, message, signature)
    }

    private fun probe(): Boolean = try {
        Ed25519.keyPairGenerator()
        true
    } catch (_: java.security.NoSuchAlgorithmException) {
        false
    }

    private fun signingKeyFromFallback(seed: ByteArray): SigningKey {
        val publicRaw = Ed25519Fallback.publicFromSeed(seed)
        return SigningKey(
            publicRaw = publicRaw,
            publicHex = Hex.encode(publicRaw),
            origin = Origin.DEVICE_FALLBACK,
            jcaPrivate = null,
            fallbackSeed = seed,
        )
    }

    private val HEX_32B = Regex("^[0-9a-f]{64}$")
}
