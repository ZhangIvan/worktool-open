package cn.worktool.open.core.protocol.reliable

import cn.worktool.open.core.protocol.canonical.Jcs
import cn.worktool.open.core.protocol.crypto.Digests
import kotlinx.serialization.json.*

const val RELIABLE_PROTOCOL = "wt.reliable-ingest.v1"

data class ReliableScope(val scope: String, val deviceId: String, val pairingIncarnation: String, val tokenVersion: Int) {
    init {
        require(scope.isNotBlank() && pairingIncarnation.isNotBlank() && tokenVersion > 0)
        require(scope.toByteArray(Charsets.UTF_8).size<=128 && pairingIncarnation.toByteArray(Charsets.UTF_8).size<=128)
        require(deviceId.matches(Regex("[A-Za-z0-9._-]{8,64}")))
        ReliableJson.validate(JsonObject(fields()))
    }
    fun fields(): Map<String, JsonElement> = mapOf("protocol" to JsonPrimitive(RELIABLE_PROTOCOL), "scope" to JsonPrimitive(scope),
        "deviceId" to JsonPrimitive(deviceId), "pairingIncarnation" to JsonPrimitive(pairingIncarnation), "tokenVersion" to JsonPrimitive(tokenVersion))
    fun matches(o: JsonObject) = fields().all { (k, v) -> o[k] == v }
}

data class LogicalEvent(val body: JsonObject) {
    init { validateBody(body) }
    val id get() = body.getValue("logicalEventId").jsonPrimitive.content
    val commandId get() = body.getValue("commandId").jsonPrimitive.content
    val canonical get() = Jcs.canonicalize(body)
    val bytes get() = canonical.toByteArray(Charsets.UTF_8).size
    fun ackMatches(ack: JsonObject): Boolean = ack.keys == body.keys - "payload" - "kind" + "kind" + "disposition" &&
        ack["kind"] == JsonPrimitive("reliable_ack") && ack["disposition"] == JsonPrimitive("DURABLE_INGESTED") &&
        body.filterKeys { it != "payload" && it != "kind" }.all { (k,v) -> ack[k] == v }
    companion object {
        private val uuid=Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private fun validateBody(body: JsonObject) {
            val fields=setOf("kind","protocol","scope","pairingIncarnation","deviceId","tokenVersion","logicalEventId","commandId","purpose","socketType","apiSend","encryptType","createdAt","payloadDigest","payload")
            require(body.keys==fields) { "Unexpected reliable event fields" }
            fun text(key: String): String = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Invalid $key")
            fun number(key: String): Long = (body[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: error("Invalid $key")
            require(text("kind")=="reliable_event" && text("protocol")==RELIABLE_PROTOCOL)
            ReliableScope(text("scope"),text("deviceId"),text("pairingIncarnation"),number("tokenVersion").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt())
            require(uuid.matches(text("logicalEventId")))
            val command=text("commandId");require(command.isEmpty() || uuid.matches(command))
            val purpose=text("purpose");require(purpose in setOf("report","result"))
            require(number("socketType")==if(purpose=="result") 3L else 2L)
            require(number("apiSend") in 0L..1L && number("encryptType")==2L && number("createdAt")>0)
            val payload=body["payload"] as? JsonArray ?: error("Payload must be array")
            require(payload.size in 1..64 && payload.all { it is JsonObject })
            require(purpose!="result" || (command.isNotEmpty() && payload.size==1))
            // Receiver measures depth from the complete one-wrapper list, root depth zero.
            ReliableJson.validate(JsonArray(listOf(body)))
            require(text("payloadDigest")==Digests.sha256Hex(Jcs.canonicalize(payload).toByteArray(Charsets.UTF_8)))
            require(Jcs.canonicalize(body).toByteArray(Charsets.UTF_8).size<=262144) { "Logical event exceeds 256 KiB" }
        }
        fun create(scope: ReliableScope, id: String, command: String, purpose: String, payload: JsonArray, now: Long): LogicalEvent {
            ReliableJson.validate(payload)
            require(id.isNotBlank() && purpose in setOf("report", "result") && payload.isNotEmpty())
            return LogicalEvent(JsonObject(scope.fields() + mapOf("kind" to JsonPrimitive("reliable_event"),
                "logicalEventId" to JsonPrimitive(id), "commandId" to JsonPrimitive(command), "purpose" to JsonPrimitive(purpose),
                "socketType" to JsonPrimitive(if (purpose == "result") 3 else 2), "apiSend" to JsonPrimitive(if (purpose == "result") 1 else 0),
                "encryptType" to JsonPrimitive(2), "createdAt" to JsonPrimitive(now), "payload" to payload,
                "payloadDigest" to JsonPrimitive(Digests.sha256Hex(Jcs.canonicalize(payload).toByteArray(Charsets.UTF_8))))))
        }
    }
}

enum class OutState { PENDING, WAIT_ACK, CONFIRMED, HELD }
enum class CommandState { ADMITTED, DEFERRED, STARTED, UNKNOWN, COMPLETED }
data class OutRecord(val event: LogicalEvent, val state: OutState, val attempts: Int, val nextAt: Long)
data class DurableCommand(val body: JsonObject, val state: CommandState, val resultId: String? = null) {
    val id get() = body.getValue("commandId").jsonPrimitive.content
    val epoch get() = body.getValue("epoch").jsonPrimitive.long
    val canonical get() = Jcs.canonicalize(body)
}

/** All methods either commit fully or throw. Unknown commit outcome poisons the owner; no side effects follow. */
interface ReliableJournal : AutoCloseable {
    val scope: ReliableScope
    fun append(event: LogicalEvent): Boolean // false only capacity, duplicates must compare full immutable body
    fun resultForCommand(commandId: String): LogicalEvent?
    fun get(id: String): OutRecord?
    fun due(now: Long, limit: Int = 16): List<OutRecord>
    fun attempted(id: String, now: Long): Boolean // CAS before sending, never CONFIRMED
    fun confirm(id: String, ack: JsonObject): Boolean // exact binding + CAS + proof in one transaction
    fun command(id: String): DurableCommand?
    fun admit(command: DurableCommand): DurableCommand // existing identity before new epoch checks
    fun claim(id: String): Boolean
    fun unknown(id: String)
    fun complete(id: String, result: LogicalEvent): Boolean // command + result outbox one transaction
    fun holdResultRaw(id: String, payload: JsonArray, reason: String)
    fun commands(limit: Int = 256): List<DurableCommand>
    fun recoverStarted() // STARTED -> UNKNOWN, never resumable
}

/**
 * Explicit wiring boundary. Production construction has exactly ONE entry:
 * `ControlledReliablePlane.open` (core:protocol-android) — Lab 装配位（app 变体源集
 * ReliablePlaneAssembly）+ 协商配对断言身份（ReliableIdentityStore owner 指针 →
 * openPrepared 分区）双条件之下构造；身份/凭据任一失配 ⇒ 零构造。测试直构仍限
 * 合成路径（synthetic journal / 合成端口注入），不经生成分区。
 */
class ReliableMode(val journal: ReliableJournal) {
    private val authorityEpoch = java.util.concurrent.atomic.AtomicLong()
    val executionGeneration: Long get() = authorityEpoch.get()
    val scope get() = journal.scope
    @Volatile var heldReason: String? = "awaiting_authenticated_ready"; private set
    private var helloId: String? = null
    private var helloAccepted = false
    private var ready = false
    private var fatalHold = false
    @Synchronized
    fun beginHello(id: String) {
        if (fatalHold) return
        authorityEpoch.incrementAndGet()
        helloId = id
        helloAccepted = false
        ready = false
        heldReason = "awaiting_authenticated_ready"
    }

    @Synchronized
    fun helloAccepted() { if (!fatalHold) helloAccepted = true }

    @Synchronized
    fun disconnect() {
        authorityEpoch.incrementAndGet()
        ready = false
        helloAccepted = false
        if (!fatalHold) heldReason = "disconnected"
    }

    @Synchronized
    fun hold(reason: String) {
        authorityEpoch.incrementAndGet()
        fatalHold = true
        ready = false
        heldReason = reason
    }

    @Synchronized
    fun canSend() = ready

    @Synchronized
    fun acceptReady(body: JsonObject): Boolean {
        if (fatalHold || !helloAccepted || !scope.matches(body) || body["kind"] != JsonPrimitive("reliable_ready") ||
            body["helloEventId"] != JsonPrimitive(helloId ?: "")) return false
        ready = true
        heldReason = null
        return true
    }
}
