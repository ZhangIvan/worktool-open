package cn.worktool.open.core.protocol.pair

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** No network: exercise the production decoder's local metadata propagation. */
class RecoverySigningBindingTest {
    private val origin = "https://synthetic.invalid"
    private val device = "synthetic-device"
    private val pub = "e".repeat(64)
    private fun response(version: Int = 1) = buildJsonObject {
        val session = "11111111-1111-4111-8111-111111111111"
        put("sessionId", session); put("wsPath", "/api/v2/device-sessions/$session")
        put("deviceToken", "c".repeat(64)); put("tokenVersion", version)
        put("serverX25519PublicKey", "d".repeat(64))
        put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
        if (version > 1) put("credentialRotated", true) else {
            put("deviceId", device); put("rotationIntervalDays", 30); put("issuedAt", 1700000000000L)
        }
    }
    @Test fun successfulPairAndRenewPreserveLocalKeyWithoutGrantingHistory() {
        val paired = RecoveryGrantDecoder.pair(origin, device, response(), pub)
        assertEquals(pub, paired.credentials.pairedSigningPublicKeyHex)
        assertNull(paired.assertion)
        val renewed = RecoveryGrantDecoder.renew(origin, paired, response(2))
        assertEquals(pub, renewed.credentials.pairedSigningPublicKeyHex)
        assertNull(renewed.assertion)
    }
    @Test fun oldUnboundCredentialsNeverAcquireABinding() {
        val paired = RecoveryGrantDecoder.pair(origin, device, response())
        assertNull(paired.credentials.pairedSigningPublicKeyHex)
        assertNull(RecoveryGrantDecoder.renew(origin, paired, response(2)).credentials.pairedSigningPublicKeyHex)
    }
    @Test fun invalidLocalPublicKeyIsRejected() {
        try {
            RecoveryGrantDecoder.pair(origin, device, response(), "bad")
            fail("Must reject malformed local identity")
        } catch (_: IllegalArgumentException) { }
    }
}
