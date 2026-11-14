package cn.worktool.open.app

import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.query.QueryResultSink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Per synchronous execution, never resolved from a mutable current command at consumption. */
internal class QueryOutputScope(
    private val commandType: Int,
    private val valid: () -> Boolean,
    private val query: (Int, QueryResult) -> Unit,
    private val publish: (Int, JsonObject) -> Unit,
) : QueryResultSink, StructuredResultSink {
    private val ownerThread = Thread.currentThread()
    @Volatile private var open = true
    private var committed = false
    private var captured = false
    private val pending = mutableListOf<JsonObject>()

    private fun checkOwner(type: Int) {
        check(ownerThread === Thread.currentThread() && open && valid() && type == (when(commandType) { 239 -> 504; 508 -> 501; else -> commandType })) {
            "Query output has no active matching execution owner"
        }
    }

    override fun onQueryResult(commandType: Int, result: QueryResult) {
        checkOwner(commandType)
        check(when (result) {
            is QueryResult.GroupList -> commandType == 501
            is QueryResult.FriendList -> commandType == 502
            is QueryResult.LocalFile -> commandType == 509
        }) { "Query result kind does not match command" }
        check(!captured) { "Duplicate raw query output" }
        captured = true
        query(commandType, result)
    }

    override fun onStructuredResult(commandType: Int, payload: JsonObject) {
        checkOwner(commandType)
        // JsonObject may wrap a mutable map. Freeze at the source, before any later publication.
        val frozen = Json.parseToJsonElement(payload.toString()).jsonObject
        if (commandType in setOf(503, 506, 507, 514)) {
            check(pending.isEmpty()) { "Duplicate query output" }
            pending.add(frozen)
        }
        else publish(commandType, frozen)
    }

    fun close() { open = false }
    fun discard() { open = false; pending.clear() }

    /** Called once, only after a successful runner result, with producers already revoked. */
    fun commit() {
        check(!open && !committed && ownerThread === Thread.currentThread()) { "Query scope already completed or still open" }
        committed = true
        if (!captured && pending.isEmpty()) return
        check(valid()) {
            "Query execution ended or was superseded before publication"
        }
        pending.forEach { publish(commandType, it) }
        pending.clear()
    }
}

/** Preserve shared stateful ports and both single-flight guards when binding an attempt. */
internal fun cn.worktool.open.feature.executor.ports.ExecutorBindings.withQueryOutputs(
    querySink: QueryResultSink, structured: StructuredResultSink,
) = cn.worktool.open.feature.executor.ports.ExecutorBindings(
    querySink = querySink, structured = structured, files = files, batch = batch,
    report = report, session = session, loop = loop, console = console, queue = queue,
    resources = resources, logs = logs, logUpload = logUpload, remoteFiles = remoteFiles,
    qrJoin = qrJoin, appConfig = appConfig, corp = corp,
    deviceConfig = deviceConfig,
    cacheCleanGuard = cacheCleanGuard, logSnippetGuard = logSnippetGuard,
)
