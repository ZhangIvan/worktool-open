package cn.worktool.open.core.protocol.pair

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** Synthetic parser/continuity inputs, not TLS, Keystore, disk or UI acceptance. */
class RecoveryGrantDecoderTest {
    private val origin = "https://synthetic.invalid"
    private val device = "synthetic-device"
    private val session = "11111111-1111-4111-8111-111111111111"
    private fun binding(version: Int = 1, realm: String = "a".repeat(64), pair: String = "b".repeat(64), id: String = device) = buildJsonObject {
        put("version", 1); put("realm", realm); put("deviceId", id); put("pairingIncarnation", pair)
        put("tokenVersion", version); put("previousTokenVersion", version - 1)
    }
    private fun response(version: Int = 1, identity: JsonObject? = binding(version), renew: Boolean = false) = buildJsonObject {
        put("sessionId", session); put("wsPath", "/api/v2/device-sessions/$session")
        put("deviceToken", "c".repeat(64)); put("tokenVersion", version); put("serverX25519PublicKey", "d".repeat(64))
        put("heartbeatIntervalSeconds", 15); put("sessionTimeoutSeconds", 45)
        if (renew) put("credentialRotated", true) else {
            put("deviceId", device); put("rotationIntervalDays", 30); put("issuedAt", 1700000000000L)
        }
        identity?.let { put("recoveryBinding", it) }
    }
    private fun initial() = RecoveryGrantDecoder.pair(origin, device, response())
    private fun rejected(block: () -> Unit) {
        try { block(); fail("untrusted/inconsistent binding accepted") } catch (e: IllegalArgumentException) { } catch (e: IllegalStateException) { }
    }

    @Test fun authenticatedShapeKeepsExactOriginAndDevice() {
        val grant = initial()
        assertEquals(origin, grant.origin); assertEquals(device, grant.assertion!!.deviceId)
        assertEquals(1, grant.credentials.tokenVersion)
    }
    @Test fun oldServerWithoutExtensionGetsNoHistoryAssertion() {
        assertNull(RecoveryGrantDecoder.pair(origin, device, response(identity = null)).assertion)
    }
    @Test fun samePairSequentialRenewalRetainsIssuerIdentity() {
        val next = RecoveryGrantDecoder.renew(origin, initial(), response(2, renew = true))
        assertEquals(1, next.assertion!!.previousTokenVersion)
        assertEquals("a".repeat(64), next.assertion!!.realm)
    }
    @Test fun sameRealmAtDifferentOriginIsRejected() {
        rejected { RecoveryGrantDecoder.renew("https://other.invalid", initial(), response(2, renew = true)) }
    }
    @Test fun changedRealmAtSameOriginIsRejected() {
        rejected { RecoveryGrantDecoder.renew(origin, initial(), response(2, binding(2, realm = "e".repeat(64)), true)) }
    }
    @Test fun changedPairingIncarnationIsRejected() {
        rejected { RecoveryGrantDecoder.renew(origin, initial(), response(2, binding(2, pair = "e".repeat(64)), true)) }
    }
    @Test fun wrongDeviceResponseIsRejected() {
        rejected { RecoveryGrantDecoder.pair(origin, "wrong-device", response()) }
        rejected { RecoveryGrantDecoder.renew(origin, initial(), response(2, binding(2, id = "wrong-device"), true)) }
    }
    @Test fun discontinuousOrOldTokenVersionIsRejected() {
        rejected { RecoveryGrantDecoder.renew(origin, initial(), response(3, renew = true)) }
        rejected { RecoveryGrantDecoder.renew(origin, initial(), response(1, renew = true)) }
    }
    @Test fun missingPredecessorCannotGainHistoryOnRenewal() {
        val old = RecoveryGrantDecoder.pair(origin, device, response(identity = null))
        rejected { RecoveryGrantDecoder.renew(origin, old, response(2, renew = true)) }
    }
    @Test fun lostExtensionDropsRatherThanCopiesOldAssertion() {
        val next = RecoveryGrantDecoder.renew(origin, initial(), response(2, identity = null, renew = true))
        assertNull(next.assertion); assertEquals(2, next.credentials.tokenVersion)
    }
    @Test fun partialOrUnsupportedAssertionIsRejected() {
        rejected { RecoveryGrantDecoder.pair(origin, device, response(identity = JsonObject(binding().filterKeys { it != "realm" }))) }
        val unsupported = JsonObject(binding() + ("version" to JsonPrimitive(2)))
        rejected { RecoveryGrantDecoder.pair(origin, device, response(identity = unsupported)) }
    }
    @Test fun originRejectsInsecureAliasesAndCredentialBearingUrls() {
        for (value in listOf("http://localhost", "https://synthetic.invalid/path", "https://user:secret@synthetic.invalid", "https://synthetic.invalid?realm=a", "https://synthetic.invalid#x")) {
            rejected { recoveryOrigin(value) }
        }
    }
    @Test fun oneShotCredentialBodyDoesNotReplayOn503Followup() {
        // Real OkHttp follow-up behavior with the production body implementation.
        // Isolated loopback fixture, NOT authenticated HTTPS origin acceptance.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setResponseCode(201).setBody("{}"))
            server.start()
            val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
            val request = Request.Builder().url(server.url("/synthetic-pair"))
                .post(recoveryRequestBody(buildJsonObject { put("synthetic", true) })).build()
            client.newCall(request).execute().use { response -> assertEquals(503, response.code) }
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun replayableBodyRedControlReplays503DespiteConnectionRetryDisabled() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setResponseCode(201).setBody("{}"))
            server.start()
            val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
            val request = Request.Builder().url(server.url("/synthetic-pair"))
                .post("synthetic-replayable-body".toRequestBody()).build()
            client.newCall(request).execute().use { response -> assertEquals(201, response.code) }
            assertEquals(2, server.requestCount)
        }
    }
}
