package cn.worktool.open.core.protocol.pair

import cn.worktool.open.core.protocol.DeviceCredentials
import cn.worktool.open.core.protocol.crypto.Ed25519Keys
import cn.worktool.open.core.protocol.crypto.Hex
import cn.worktool.open.core.protocol.transport.EndpointPolicy
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** Public identifiers, not authentication or authority to read a journal. */
class RecoveryIdentityAssertion internal constructor(
    val realm: String,
    val deviceId: String,
    val pairingIncarnation: String,
    val tokenVersion: Int,
    val previousTokenVersion: Int,
)

/**
 * A short-lived transport result, NOT an installed history binding. No public
 * constructor/copy/from-JSON API is exposed to the app. Only a later atomic
 * credential/binding store may install it; legacy save/apply must not be used.
 */
class AuthenticatedRecoveryGrant internal constructor(
    val origin: String,
    val credentials: DeviceCredentials,
    val assertion: RecoveryIdentityAssertion?,
)

/** Persisted request fence, not an authenticated grant or read capability. */
interface RecoveryRenewalPredecessor {
    val origin: String
    val credentials: DeviceCredentials
    val realm: String
    val pairingIncarnation: String
}

/**
 * Opt-in candidate, deliberately not wired to PairingActivity/SessionRuntime.
 * Uses the platform HTTPS trust manager and hostname verifier, with no injectable
 * trust-all client, redirects, aliases, loopback HTTP exception or URL userinfo.
 * Ordinary PairingClient remains unchanged for old clients/servers.
 */
class RecoveryPairingClient(baseUrl: String) {
    private val base = recoveryOrigin(baseUrl)
    val canonicalOrigin: String get() = base.toString().removeSuffix("/")
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    fun pair(request: PairRequest): AuthenticatedRecoveryGrant {
        require(PairSchemas.validateRequest(request).isEmpty()) { "Invalid pairing request" }
        val body = execute("/api/v2/pair", request.toJsonElement())
        return RecoveryGrantDecoder.pair(base.toString().removeSuffix("/"), request.deviceId, body,
            pairedSigningPublicKeyHex = request.ed25519PublicKeyHex)
    }

    /**
     * An in-memory predecessor is only a request fence, not durable continuity.
     * Restart/atomic installation and WS rotation are intentionally not supported
     * by this candidate. Do not reconstruct a predecessor from editable settings.
     */
    fun renew(previous: AuthenticatedRecoveryGrant, signingKey: Ed25519Keys.SigningKey): AuthenticatedRecoveryGrant {
        val origin = base.toString().removeSuffix("/")
        require(previous.credentials.pairedSigningPublicKeyHex == signingKey.publicHex) { "Signing identity binding unavailable" }
        require(previous.origin == origin && signingKey.signCapable) { "Recovery origin or signing key mismatch" }
        val nonce = Hex.encode(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val ts = System.currentTimeMillis()
        val deviceId = previous.credentials.deviceId
        val signature = Hex.encode(Ed25519Keys.sign(signingKey, "$deviceId|$ts|$nonce".toByteArray(Charsets.UTF_8)))
        val body = execute("/api/v2/device-sessions", buildJsonObject {
            put("deviceId", deviceId)
            put("renegotiate", buildJsonObject { put("ts", ts); put("nonce", nonce); put("signature", signature) })
        })
        return RecoveryGrantDecoder.renew(origin, previous, body)
    }

    /** The installer must independently CAS this claimed predecessor on return. */
    fun renew(previous: RecoveryRenewalPredecessor, signingKey: Ed25519Keys.SigningKey): AuthenticatedRecoveryGrant {
        val c = previous.credentials
        require(c.tokenVersion > 0 && previous.realm.matches(Regex("[0-9a-f]{64}")) &&
            previous.pairingIncarnation.matches(Regex("[0-9a-f]{64}")))
        val fence = AuthenticatedRecoveryGrant(previous.origin, c, RecoveryIdentityAssertion(previous.realm,
            c.deviceId, previous.pairingIncarnation, c.tokenVersion, c.tokenVersion - 1))
        return renew(fence, signingKey)
    }

    private fun execute(path: String, body: JsonObject): JsonObject {
        val url = base.newBuilder().encodedPath(path).build()
        val request = Request.Builder().url(url).header("X-WorkTool-Recovery-Binding", "1")
            .post(recoveryRequestBody(body)).build()
        client.newCall(request).execute().use { response ->
            // Do not log response bodies: they contain the newly issued token.
            check(response.request.url == url && response.priorResponse == null) { "Unexpected response origin or redirect" }
            check(response.handshake?.peerCertificates?.isNotEmpty() == true) { "Authenticated HTTPS response required" }
            if (response.code != 201) throw PairingException("Recovery credential request failed", response.code)
            val input = response.body ?: throw PairingException("Empty recovery credential response")
            // Bound actual decoded bytes, not only an untrusted Content-Length.
            val source = input.source()
            val exceeded = source.request(65537)
            check(!exceeded && source.buffer.size <= 65536) { "Recovery credential response too large" }
            return try {
                Json.parseToJsonElement(source.readUtf8()) as? JsonObject
                    ?: throw PairingException("Recovery credential response must be an object")
            } catch (_: Exception) {
                // Serialization errors can include source snippets containing a
                // newly issued token. Never expose the parser's message/cause.
                throw PairingException("Invalid recovery credential response")
            }
        }
    }
}

/** Disables response-based follow-up replay (e.g. 503 Retry-After: 0) too. */
internal fun recoveryRequestBody(body: JsonObject): RequestBody {
    val bytes = body.toString().toByteArray(Charsets.UTF_8)
    return object : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }
}

internal fun recoveryOrigin(raw: String): HttpUrl {
    require(EndpointPolicy.check(raw, allowInsecureLoopback = false) is EndpointPolicy.Check.Ok) { "Service endpoint policy rejected origin" }
    val url = raw.toHttpUrl()
    require(url.scheme == "https" && url.username.isEmpty() && url.password.isEmpty() &&
        url.encodedPath == "/" && url.query == null && url.fragment == null) { "Exact HTTPS service origin required" }
    return url
}

/** Structural/continuity decoder. Its tests do not substitute for HTTPS tests. */
internal object RecoveryGrantDecoder {
    private val hex = Regex("[0-9a-f]{64}")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: error("Invalid credential field: $key")
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: error("Invalid credential field: $key")

    private fun assertion(body: JsonObject, deviceId: String, tokenVersion: Int): RecoveryIdentityAssertion? {
        val raw = body["recoveryBinding"] ?: return null
        val obj = raw as? JsonObject ?: error("Invalid recovery assertion")
        require(obj.keys == setOf("version", "realm", "deviceId", "pairingIncarnation", "tokenVersion", "previousTokenVersion"))
        require(obj.number("version") == 1)
        val realm = obj.text("realm")
        val incarnation = obj.text("pairingIncarnation")
        val predecessor = obj.number("previousTokenVersion")
        require(hex.matches(realm) && hex.matches(incarnation) && obj.text("deviceId") == deviceId &&
            obj.number("tokenVersion") == tokenVersion && tokenVersion >= 1 && predecessor >= 0)
        require(if (tokenVersion == 1) predecessor == 0 else predecessor == tokenVersion - 1)
        return RecoveryIdentityAssertion(realm, deviceId, incarnation, tokenVersion, predecessor)
    }

    private fun credentials(body: JsonObject, deviceId: String): DeviceCredentials {
        val token = body.text("deviceToken")
        val serverKey = body.text("serverX25519PublicKey")
        val sessionId = body.text("sessionId")
        val version = body.number("tokenVersion")
        val path = body.text("wsPath")
        require(hex.matches(token) && hex.matches(serverKey) && uuid.matches(sessionId) && version >= 1)
        require(path == "/api/v2/device-sessions/$sessionId" && body.number("heartbeatIntervalSeconds") == 15 && body.number("sessionTimeoutSeconds") == 45)
        return DeviceCredentials(deviceId, token, version, sessionId, serverKey, wsPath = path)
    }

    fun pair(origin: String, deviceId: String, body: JsonObject,
        pairedSigningPublicKeyHex: String? = null): AuthenticatedRecoveryGrant {
        require(pairedSigningPublicKeyHex == null || hex.matches(pairedSigningPublicKeyHex))
        require(recoveryOrigin(origin).toString().removeSuffix("/") == origin)
        require(PairSchemas.validateResponse(JsonObject(body.filterKeys { it != "recoveryBinding" })).isEmpty())
        // Fail closed on server-side ID remapping in this opt-in path. Legacy
        // PairingClient remains available; no historical identity is inferred.
        require(body.text("deviceId") == deviceId)
        val credentials = credentials(body, deviceId).copy(pairedSigningPublicKeyHex = pairedSigningPublicKeyHex)
        require(credentials.tokenVersion == 1)
        return AuthenticatedRecoveryGrant(origin, credentials, assertion(body, deviceId, 1))
    }

    fun renew(origin: String, previous: AuthenticatedRecoveryGrant, body: JsonObject): AuthenticatedRecoveryGrant {
        require(origin == previous.origin && recoveryOrigin(origin).toString().removeSuffix("/") == origin)
        require(body.keys == setOf("sessionId", "wsPath", "serverX25519PublicKey", "heartbeatIntervalSeconds",
            "sessionTimeoutSeconds", "credentialRotated", "deviceToken", "tokenVersion") ||
            body.keys == setOf("sessionId", "wsPath", "serverX25519PublicKey", "heartbeatIntervalSeconds",
                "sessionTimeoutSeconds", "credentialRotated", "deviceToken", "tokenVersion", "recoveryBinding"))
        val rotated = body["credentialRotated"] as? JsonPrimitive
        require(rotated != null && !rotated.isString && rotated.booleanOrNull == true)
        val credentials = credentials(body, previous.credentials.deviceId).copy(
            pairedSigningPublicKeyHex = previous.credentials.pairedSigningPublicKeyHex)
        require(previous.credentials.tokenVersion < Int.MAX_VALUE && credentials.tokenVersion == previous.credentials.tokenVersion + 1)
        val identity = assertion(body, credentials.deviceId, credentials.tokenVersion)
        if (identity != null) {
            val old = previous.assertion ?: error("No authenticated predecessor binding")
            require(identity.realm == old.realm && identity.pairingIncarnation == old.pairingIncarnation &&
                identity.deviceId == old.deviceId && identity.previousTokenVersion == old.tokenVersion)
        }
        // Missing extension keeps the new credential response usable, but drops
        // history eligibility. Never copy the old assertion onto this grant.
        return AuthenticatedRecoveryGrant(origin, credentials, identity)
    }
}
