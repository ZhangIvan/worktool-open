package cn.worktool.open.app

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.session.SessionCrypto
import java.security.PrivateKey

/** In-memory material of this successful pairing response. No key is persisted or regenerated. */
class PairedSessionCrypto private constructor(
    private val credentials: DeviceCredentials,
    private val endpoint: String,
    private val crypto: SessionCrypto,
) {
    internal fun forSession(current: DeviceCredentials, baseUrl: String): SessionCrypto {
        check(sameCredentialIdentity(credentials, current) && endpoint == baseUrl) {
            "Paired session crypto ownership mismatch"
        }
        return crypto
    }
    companion object {
        internal fun renewed(credentials: DeviceCredentials, endpoint: String, crypto: SessionCrypto) =
            PairedSessionCrypto(credentials, endpoint, crypto)

        internal fun derive(credentials: DeviceCredentials, endpoint: String, privateKey: PrivateKey): PairedSessionCrypto {
            val sessionId = credentials.sessionId?.takeIf { it.isNotBlank() } ?: error("Missing paired session")
            val serverKey = credentials.serverX25519PublicKeyHex ?: error("Missing paired server key")
            return PairedSessionCrypto(credentials, endpoint, SessionCrypto.derive(privateKey, Hex.decode(serverKey), sessionId))
        }
    }
}
