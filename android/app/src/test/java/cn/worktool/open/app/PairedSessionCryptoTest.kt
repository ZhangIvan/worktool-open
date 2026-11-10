package cn.worktool.open.app
import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.crypto.X25519
import cn.worktool.open.core.protocol.session.SessionCrypto
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PairedSessionCryptoTest {
    @Test fun existingPairingMaterialEncryptsAgainstExactServerSession() {
        val device = X25519.generateKeyPair()
        val server = X25519.generateKeyPair()
        val creds = DeviceCredentials("synthetic", "01".repeat(32), 1, sessionId = "paired-session",
            serverX25519PublicKeyHex = Hex.encode(X25519.publicRaw(server.public)))
        val material = PairedSessionCrypto.derive(creds, "https://example.invalid", device.private)
        val clientCrypto = material.forSession(creds, "https://example.invalid")
        val serverCrypto = SessionCrypto.derive(server.private, X25519.publicRaw(device.public), "paired-session")
        val payload = Json.parseToJsonElement("[{\"type\":301}]")
        val encrypted = clientCrypto.encryptList(payload, 2, "synthetic-event", 123)
        assertEquals(payload, serverCrypto.decryptList(encrypted, 2, "synthetic-event", 123))
        for ((changed, endpoint) in listOf(creds.copy(deviceTokenHex = "02".repeat(32)) to "https://example.invalid",
            creds to "https://other.invalid", creds.copy(sessionId = "other") to "https://example.invalid")) {
            try { material.forSession(changed, endpoint); fail("cross-owner crypto accepted") }
            catch (_: IllegalStateException) { }
        }
    }
}
