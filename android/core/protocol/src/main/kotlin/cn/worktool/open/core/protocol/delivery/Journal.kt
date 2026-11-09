/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.core.protocol.delivery

/**
 * 持久 journal 接口（先落盘后副作用语义的唯一持久层抽象，docs/02 §5.1/§5.2）。
 *
 * 生产实现 = SQLite（core:protocol-android 的 SqliteJournalStore，单库单写）；
 * JVM 单测 = [InMemoryJournalStore]（同接口等价语义，崩溃模拟用 [InMemoryJournalStore.snapshot]）。
 *
 * 端侧语义（protocol/state-transitions.csv E09 guard / spec §5.4.5）：
 * - 出向：AtLeastOnce 队列条目先 append（PENDING）再发送；崩溃恢复重放未完成条目；
 * - 入向：执行门禁与去重记录先于副作用；`appliedEpoch` 拒旧（docs/02 §5.1）。
 */
interface JournalStore {

    /** 追加出向条目（同 eventId 重复 append = 幂等覆盖保留原状态）。 */
    fun append(entry: JournalEntry)

    /** 更新出向条目状态/尝试计数（不存在则忽略）。 */
    fun update(eventId: String, state: JournalState, attempts: Int)

    /** 全量出向条目（崩溃恢复重放输入）。 */
    fun entries(): List<JournalEntry>

    /** 记录入向命令启动（执行门禁）：返回 false = 该 commandId 已记录（去重，不得重复副作用）。 */
    fun recordInboundStart(commandId: String, type: Int, epoch: Long): Boolean

    /** 端侧已应用的最小命令 epoch（hello.lastEpoch 来源，服务端不得下发更小 epoch）。 */
    /** Persisted command type, used only to classify legacy replay safely. */
    fun inboundType(commandId: String): Int? = null

    fun appliedEpoch(): Long

    fun setAppliedEpoch(epoch: Long)

    /**
     * 清理出向已完成（DONE）条目，仅保留最近 [keep] 条（docs/16 性能审计 H1）：
     * journal 此前永不清理 → flushPending 全量重放历史帧（最旧优先）、新帧永远排队尾，
     * 跨重连滞留 5.5 分钟。DONE 化后由队列在 enqueue/flushPending 后调用本方法做
     * 防回退窗口裁剪（重放幂等由服务端 eventId 去重兜底，spec §5.4.3）。
     * 缺省 no-op：未覆写的实现不清理（接口向后兼容，行为同历史版本）。
     */
    fun pruneDone(keep: Int) {}

    // ---- 503 专用持久确认（durable receipt，2026-11-09 503 闭环修复车道）----
    // 缺省 no-op/空（接口向后兼容）：未覆写的实现 = 无 503 持久确认能力，
    // 上层（DeviceSessionLoop）对新协议 503 指令按明确失败处理，不静默退回旧路径。

    /**
     * 落盘一条 503 持久确认记录（先落盘后上网——记录的 eventId/payloadDigest
     * 取自**实际构造/签名帧**）。同 commandId+phase 已存在且身份一致（同 eventId
     * +digest）= 幂等 true；身份不一致 = false（冲突，不得发送）。
     */
    fun recordQuery503Receipt(entry: Query503ReceiptEntry): Boolean = false

    /** 上网尝试后标记 SENT（发送接纳 ≠ 服务端持久接纳，仅状态观测面）。 */
    fun markQuery503Sent(eventId: String, now: Long): Boolean = false

    /**
     * 服务端持久确认落地：**commandId/phase/eventId/payloadDigest 全字段匹配**的
     * 未确认记录才置 CONFIRMED。任一不匹配/无记录 → false（伪造、旧会话、跨指令
     * 确认一律拒绝）。幂等：已 CONFIRMED 同身份 → false（无新状态可推进）。
     */
    fun confirmQuery503Receipt(
        commandId: String,
        phase: Query503Phase,
        eventId: String,
        payloadDigest: String,
        expectedDeviceId: String,
        expectedEndpoint: String,
        now: Long,
    ): Boolean = false

    /** 未确认且未过期的记录（重连 probe 输入；已确认/过期/跨配对由调用方过滤）。 */
    fun query503Receipts(now: Long): List<Query503ReceiptEntry> = emptyList()

    /** Includes expired confirmations solely to hold legacy queued payloads, never to probe/ACK them. */
    fun isQuery503ReceiptEvent(eventId: String): Boolean = false

    /** 单条查询（诊断/测试面）。 */
    fun query503Receipt(commandId: String, phase: Query503Phase): Query503ReceiptEntry? = null

    /** probe 尝试计数 +1；未确认且 attempts < [maxAttempts] 才 true（上限后停止探测）。 */
    fun bumpQuery503Probe(eventId: String, maxAttempts: Int): Boolean = false

    /** 清理已过期记录（start 时机会性调用，防表无限增长）。 */
    fun pruneQuery503Receipts(now: Long) {}
}

/** 503 持久确认相位（服务端 query503_receipt_v1 契约：body=查询正文，result=真实执行回执）。 */
enum class Query503Phase(val wireName: String) {
    BODY("body"),
    RESULT("result"),
}

/**
 * 503 持久确认记录。**只存确认身份，不保存可重放正文**——正文仅允许首次发送；
 * 本记录承载「本地已持久 → 已尝试发送 → 服务端持久接纳」状态机及 probe 所需的
 * 原事件身份（eventId/payloadDigest）。作用域绑定原 deviceId+endpoint：跨配对/
 * 换端点即失效（[query503Receipts] 消费方必须比对作用域）。
 */
data class Query503ReceiptEntry(
    val commandId: String,
    val phase: Query503Phase,
    /** 原实际发送帧的 eventId（probe 查询键）。 */
    val eventId: String,
    /** 原实际发送帧的协议 payloadDigest（encryptType=2 时为密文 digest）。 */
    val payloadDigest: String,
    /** 原配对设备（跨配对失效）。 */
    val deviceId: String,
    /** 原端点 baseUrl（跨端点失效）。 */
    val endpoint: String,
    val createdAt: Long,
    /** 有效期（probe/确认窗口，超期保持 UNKNOWN 不再探测）。 */
    val expiresAt: Long,
    val sentAt: Long = 0,
    val confirmedAt: Long = 0,
    val probeAttempts: Int = 0,
) {
    fun confirmed(): Boolean = confirmedAt > 0
    fun sent(): Boolean = sentAt > 0
    fun expired(now: Long): Boolean = now >= expiresAt
}

/** 出向条目状态机：PENDING → INFLIGHT →（服务端确认）DONE。 */
enum class JournalState { PENDING, INFLIGHT, DONE }

/** 出向 journal 条目（eventId 承载服务端幂等去重，spec §5.4.3）。 */
data class JournalEntry(
    val eventId: String,
    val frameText: String,
    val createdAt: Long,
    val state: JournalState = JournalState.PENDING,
    val attempts: Int = 0,
)

/** JVM 单测用内存实现（线程安全；snapshot 支持崩溃→恢复模拟）。 */
class InMemoryJournalStore : JournalStore {

    private val lock = Any()
    private val outbound = LinkedHashMap<String, JournalEntry>()
    private val inbound = HashMap<String, Long>()
    private val inboundTypes = HashMap<String, Int>()
    private var epoch = 0L

    override fun append(entry: JournalEntry) {
        synchronized(lock) {
            outbound.putIfAbsent(entry.eventId, entry)
        }
    }

    override fun update(eventId: String, state: JournalState, attempts: Int) {
        synchronized(lock) {
            outbound[eventId]?.let { outbound[eventId] = it.copy(state = state, attempts = attempts) }
        }
    }

    override fun entries(): List<JournalEntry> = synchronized(lock) { outbound.values.toList() }

    override fun recordInboundStart(commandId: String, type: Int, epoch: Long): Boolean = synchronized(lock) {
        if (inbound.containsKey(commandId)) {
            false
        } else {
            inbound[commandId] = epoch
            inboundTypes[commandId] = type
            true
        }
    }

    override fun inboundType(commandId: String): Int? = synchronized(lock) { inboundTypes[commandId] }

    override fun appliedEpoch(): Long = synchronized(lock) { epoch }

    override fun setAppliedEpoch(epoch: Long) {
        synchronized(lock) { this.epoch = epoch }
    }

    override fun pruneDone(keep: Int) = synchronized(lock) {
        // 插入序 = created_at 序（LinkedHashMap）→ 保留最近 keep 条 DONE，其余删除。
        if (keep > 0) {
            outbound.values.filter { it.state == JournalState.DONE }
                .dropLast(keep)
                .forEach { outbound.remove(it.eventId) }
        }
    }

    // ---- 503 持久确认（与 SQLite 实现同语义；snapshot 一并拷贝模拟跨重启）----

    private val query503 = LinkedHashMap<String, Query503ReceiptEntry>() // key = commandId|phase

    override fun recordQuery503Receipt(entry: Query503ReceiptEntry): Boolean = synchronized(lock) {
        val key = "${entry.commandId}|${entry.phase.name}"
        val existing = query503[key]
        when {
            existing == null -> { query503[key] = entry; true }
            existing.eventId == entry.eventId && existing.payloadDigest == entry.payloadDigest -> true // 幂等
            else -> false // 身份冲突
        }
    }

    override fun markQuery503Sent(eventId: String, now: Long): Boolean = synchronized(lock) {
        val entry = query503.values.firstOrNull { it.eventId == eventId } ?: return@synchronized false
        if (entry.sentAt == 0L) {
            query503[keyOf(entry)] = entry.copy(sentAt = now)
            true
        } else false
    }

    override fun confirmQuery503Receipt(
        commandId: String,
        phase: Query503Phase,
        eventId: String,
        payloadDigest: String,
        expectedDeviceId: String,
        expectedEndpoint: String,
        now: Long,
    ): Boolean = synchronized(lock) {
        val entry = query503["${commandId}|${phase.name}"] ?: return@synchronized false
        if (entry.eventId != eventId || entry.payloadDigest != payloadDigest ||
            expectedDeviceId.isBlank() || expectedEndpoint.isBlank() || entry.deviceId != expectedDeviceId ||
            entry.endpoint != expectedEndpoint || entry.expired(now)) return@synchronized false
        if (entry.confirmedAt > 0) return@synchronized false // 已确认：无新状态（幂等）
        query503[keyOf(entry)] = entry.copy(confirmedAt = now)
        true
    }

    override fun query503Receipts(now: Long): List<Query503ReceiptEntry> = synchronized(lock) {
        query503.values.filter { it.confirmedAt == 0L && !it.expired(now) }
    }

    override fun isQuery503ReceiptEvent(eventId: String): Boolean = synchronized(lock) {
        query503.values.any { it.eventId == eventId }
    }

    override fun query503Receipt(commandId: String, phase: Query503Phase): Query503ReceiptEntry? =
        synchronized(lock) { query503["${commandId}|${phase.name}"] }

    override fun bumpQuery503Probe(eventId: String, maxAttempts: Int): Boolean = synchronized(lock) {
        val entry = query503.values.firstOrNull { it.eventId == eventId } ?: return@synchronized false
        if (entry.confirmedAt > 0 || entry.probeAttempts >= maxAttempts) return@synchronized false
        query503[keyOf(entry)] = entry.copy(probeAttempts = entry.probeAttempts + 1)
        true
    }

    override fun pruneQuery503Receipts(now: Long) {
        synchronized(lock) { query503.entries.removeIf { record -> record.value.expired(now) && !outbound.containsKey(record.value.eventId) } }
    }

    private fun keyOf(entry: Query503ReceiptEntry) = "${entry.commandId}|${entry.phase.name}"

    /** 深拷贝快照（模拟崩溃后重启重读 SQLite）。 */
    fun snapshot(): InMemoryJournalStore {
        val copy = InMemoryJournalStore()
        synchronized(lock) {
            copy.outbound.putAll(outbound.mapValues { it.value.copy() })
            copy.inbound.putAll(inbound)
            copy.inboundTypes.putAll(inboundTypes)
            copy.epoch = epoch
            copy.query503.putAll(query503.mapValues { it.value.copy() })
        }
        return copy
    }
}
