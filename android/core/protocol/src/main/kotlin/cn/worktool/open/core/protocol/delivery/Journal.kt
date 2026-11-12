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

    // ---- capture_receipt_v1 持久接纳记账（C1 车道，2026-11-11 冻结合同 §1/§3/§5-W2）----
    // 缺省 no-op/空/false（接口向后兼容）：未覆写的实现 = 无 capture 持久接纳记账能力，
    // 上层（DeviceSessionLoop）只在 capture 活动路径调用，未捕获/未授权零行为变化。

    /**
     * 落盘一条 capture 持久接纳记录（**先落盘 PENDING 后 ws.send**——调用序由
     * ProtocolClient.sendCapturedObservation 的 beforeWire 回调保证）。同 eventId
     * 已存在且身份一致（payloadDigest/target/endpoint 相同）= 幂等 true；身份
     * 不一致 = false（冲突，不得发送）。记录时执行 24h 过期清扫与 ≤512 行 FIFO
     * 裁剪（合同 §1 上限）。**绝不记录正文/密文**——只存身份与摘要。
     */
    fun recordCaptureReceipt(entry: CaptureReceiptEntry): Boolean = false

    /** ws.send 返回 true 后标记 SENT（wire_accepted=1；本地发送返回 ≠ 服务端持久接纳）。 */
    fun markCaptureSent(eventId: String, now: Long): Boolean = false

    /**
     * 服务端持久接纳确认：**eventId + payloadDigest 全字段匹配**且未过期、
     * 非 EXPIRED/CONFIRMED 的记录才置 CONFIRMED（合同 §2）。任一不匹配/无记录
     * → false（伪造、旧会话、digest 分歧一律拒绝）。幂等：已 CONFIRMED → false。
     */
    fun confirmCaptureReceipt(eventId: String, payloadDigest: String, now: Long): Boolean = false

    /**
     * 冲突 marker 消费（合同 §2 dataState=conflict）：显式置 EXPIRED（服务端有
     * 分歧记录，端侧不重发）。仅 PENDING/SENT 可迁移。
     */
    fun expireCaptureReceipt(eventId: String, now: Long): Boolean = false

    /**
     * 24h 过期清扫（合同 §1）：PENDING/SENT 且 expires_at<=now 的行置 EXPIRED。
     * journal 打开时与每次记录时调用。返回本次迁移行数（诊断/测试面）。
     */
    fun expireSweepCaptureReceipts(now: Long): Int = 0

    /** Unexpired PENDING/SENT metadata candidates. Selection alone never authorizes a probe. */
    fun captureReceipts(now: Long): List<CaptureReceiptEntry> = emptyList()

    /** 单条查询（诊断/测试面）。 */
    fun captureReceipt(eventId: String): CaptureReceiptEntry? = null

    /** Atomically reserve a metadata-only probe before sending. Persist time and count;
     * scope, TTL, terminal state, interval and fixed attempt budget must all still match. */
    fun reserveCaptureProbe(eventId: String, target: String, endpoint: String, now: Long): Boolean = false
}

/** capture_receipt_v1 冻结契约常量（C1 合同 §1/§2/§3；双端 golden 向量单一来源）。 */
object CaptureReceiptV1 {
    /** 服务端 AdmitCapture 摘要前缀（message_capture.go:393 冻结，不得新造公式）。 */
    const val DIGEST_PREFIX = "incoming-text-snapshot-v1:"

    /** 904 探针 request 字符串（与 query503_receipt_v1 同信封、不同 request）。 */
    const val PROBE_REQUEST = "capture_receipt_v1"

    /** §2 marker 身份字段与值。 */
    const val MARKER_FIELD = "captureReceipt"
    const val MARKER_ADMITTED = "admitted"
    const val DATA_STATE_OBSERVED = "observed"
    const val DATA_STATE_CONFLICT = "conflict"

    /** v1.2 §9-F03 词表：revoked/expired = 服务端持久接纳发生过、body 已按撤销/过期清理。 */
    const val DATA_STATE_REVOKED = "revoked"
    const val DATA_STATE_EXPIRED = "expired"

    /**
     * v1.2 §9-F03 冻结词表：dataState 属于本集合且（摘要匹配或缺省/空）→ CONFIRMED；
     * conflict → EXPIRED；其余未知值 → 忽略不变态。
     */
    val CONFIRMING_DATA_STATES = setOf(DATA_STATE_OBSERVED, DATA_STATE_REVOKED, DATA_STATE_EXPIRED)

    /** 单设备保留行数上限（FIFO 先淘汰最旧，含 CONFIRMED）。 */
    const val MAX_ROWS = 512

    /** 单条记录探针次数上限（每 hello_ack 一轮）。 */
    const val PROBE_MAX_ATTEMPTS = 3

    /** 同一记录两次探针的最小间隔。 */
    const val PROBE_MIN_INTERVAL_MILLIS = 30_000L

    /** 记录有效期（超期 EXPIRED 不再探针）。 */
    const val RECORD_TTL_MILLIS = 24L * 3_600_000L

    /** 冻结摘要公式：SHA256([DIGEST_PREFIX] + 明文单 capture item JSON 字节（无外层数组）) 的 hex。 */
    fun payloadDigestOf(plaintextListJson: String): String =
        cn.worktool.open.core.protocol.crypto.Digests.sha256Hex(DIGEST_PREFIX + plaintextListJson)
}

/** capture receipt 状态机：PENDING →（ws.send true）SENT →（匹配 marker）CONFIRMED；任一路径可 → EXPIRED。 */
enum class CaptureReceiptState { PENDING, SENT, CONFIRMED, EXPIRED }

/**
 * capture_receipt_v1 记录（C1 合同 §1）。**只存确认身份与摘要，不保存正文/密文/
 * title/messageList 任何内容**（合同 §0 非目标）。[target]/[endpoint] 承载作用域
 * （跨配对/换端点失效，消费方必须比对）；[grantId] 端侧无服务端 grant 标识，恒空串
 * （合同 §1 列名占位，服务端 grant id 在 AdmitCapture 内部生成，端侧发送时不可知）。
 */
data class CaptureReceiptEntry(
    /** 原实际发送帧的 eventId（探针查询键 + marker 匹配键）。 */
    val eventId: String,
    /** 原配对设备（跨配对失效）。 */
    val target: String,
    /** SHA256("incoming-text-snapshot-v1:"+明文单 capture item JSON（无外层数组）) hex（[CaptureReceiptV1.payloadDigestOf]）。 */
    val payloadDigest: String,
    val profileId: String,
    /** 端侧恒空串（服务端 grant id 端侧不可知；列保留对齐合同 §1）。 */
    val grantId: String = "",
    val scopeKind: String,
    /** 原端点 baseUrl（跨端点失效）。 */
    val endpoint: String,
    /** 有效期（= 落盘时刻 + [CaptureReceiptV1.RECORD_TTL_MILLIS]；FIFO 淘汰序基准）。 */
    val expiresAt: Long,
    val sentAt: Long = 0,
    /** ws.send 返回 true（本地出向接纳观测面，≠ 服务端持久接纳）。 */
    val wireAccepted: Boolean = false,
    val confirmedAt: Long = 0,
    val state: CaptureReceiptState = CaptureReceiptState.PENDING,
    val probeAttempts: Int = 0,
    val lastProbeAt: Long? = null,
) {
    fun confirmed(): Boolean = confirmedAt > 0
    fun sent(): Boolean = sentAt > 0
    fun expired(now: Long): Boolean = now >= expiresAt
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

    // ---- capture_receipt_v1（与 SQLite 实现同语义；snapshot 一并拷贝模拟跨重启）----

    /** 插入序 = expires_at 序（单调时钟；同刻并列按插入序，SQLite 侧 rowid 兜底）。 */
    private val captureReceiptRows = LinkedHashMap<String, CaptureReceiptEntry>()

    override fun recordCaptureReceipt(entry: CaptureReceiptEntry): Boolean = synchronized(lock) {
        // 每次记录时清扫（合同 §1）：now 按冻结 TTL 自标准 expiresAt 反推。
        expireSweepCaptureReceiptsLocked(entry.expiresAt - CaptureReceiptV1.RECORD_TTL_MILLIS)
        val existing = captureReceiptRows[entry.eventId]
        val recorded = when {
            existing == null -> { captureReceiptRows[entry.eventId] = entry; true }
            existing.payloadDigest == entry.payloadDigest && existing.target == entry.target &&
                existing.endpoint == entry.endpoint -> true // 幂等（保留原状态，不回退）
            else -> false // 身份冲突：不得发送
        }
        // FIFO ≤512：先淘汰最旧（含 CONFIRMED；合同 §1）
        while (captureReceiptRows.size > CaptureReceiptV1.MAX_ROWS) {
            captureReceiptRows.remove(captureReceiptRows.entries.first().key)
        }
        recorded
    }

    override fun markCaptureSent(eventId: String, now: Long): Boolean = synchronized(lock) {
        val entry = captureReceiptRows[eventId] ?: return@synchronized false
        if (entry.state != CaptureReceiptState.PENDING || entry.sentAt != 0L) return@synchronized false
        captureReceiptRows[eventId] = entry.copy(state = CaptureReceiptState.SENT, sentAt = now, wireAccepted = true)
        true
    }

    override fun confirmCaptureReceipt(eventId: String, payloadDigest: String, now: Long): Boolean =
        synchronized(lock) {
            val entry = captureReceiptRows[eventId] ?: return@synchronized false
            if (entry.payloadDigest != payloadDigest ||
                entry.state !in setOf(CaptureReceiptState.PENDING, CaptureReceiptState.SENT) ||
                entry.expired(now) || entry.confirmedAt > 0
            ) return@synchronized false
            captureReceiptRows[eventId] = entry.copy(state = CaptureReceiptState.CONFIRMED, confirmedAt = now)
            true
        }

    override fun expireCaptureReceipt(eventId: String, now: Long): Boolean = synchronized(lock) {
        val entry = captureReceiptRows[eventId] ?: return@synchronized false
        if (entry.state !in setOf(CaptureReceiptState.PENDING, CaptureReceiptState.SENT)) return@synchronized false
        captureReceiptRows[eventId] = entry.copy(state = CaptureReceiptState.EXPIRED)
        true
    }

    override fun expireSweepCaptureReceipts(now: Long): Int = synchronized(lock) {
        expireSweepCaptureReceiptsLocked(now)
    }

    private fun expireSweepCaptureReceiptsLocked(now: Long): Int {
        var migrated = 0
        for ((id, entry) in captureReceiptRows) {
            if (entry.state in setOf(CaptureReceiptState.PENDING, CaptureReceiptState.SENT) && entry.expired(now)) {
                captureReceiptRows[id] = entry.copy(state = CaptureReceiptState.EXPIRED)
                migrated++
            }
        }
        return migrated
    }

    override fun captureReceipts(now: Long): List<CaptureReceiptEntry> = synchronized(lock) {
        captureReceiptRows.values.filter {
            it.state in setOf(CaptureReceiptState.PENDING, CaptureReceiptState.SENT) && !it.expired(now)
        }
    }

    override fun captureReceipt(eventId: String): CaptureReceiptEntry? = synchronized(lock) {
        captureReceiptRows[eventId]
    }

    override fun reserveCaptureProbe(eventId: String, target: String, endpoint: String, now: Long): Boolean = synchronized(lock) {
        val entry = captureReceiptRows[eventId] ?: return@synchronized false
        if (now < 0 || entry.target != target || entry.endpoint != endpoint || entry.expired(now) ||
            entry.state !in setOf(CaptureReceiptState.PENDING, CaptureReceiptState.SENT) ||
            entry.probeAttempts < 0 || entry.probeAttempts >= CaptureReceiptV1.PROBE_MAX_ATTEMPTS) return@synchronized false
        val last = entry.lastProbeAt
        if (last != null && (last < 0 || now < last || now - last < CaptureReceiptV1.PROBE_MIN_INTERVAL_MILLIS))
            return@synchronized false
        captureReceiptRows[eventId] = entry.copy(probeAttempts = entry.probeAttempts + 1, lastProbeAt = now)
        true
    }

    /** 深拷贝快照（模拟崩溃后重启重读 SQLite）。 */
    fun snapshot(): InMemoryJournalStore {
        val copy = InMemoryJournalStore()
        synchronized(lock) {
            copy.outbound.putAll(outbound.mapValues { it.value.copy() })
            copy.inbound.putAll(inbound)
            copy.inboundTypes.putAll(inboundTypes)
            copy.epoch = epoch
            copy.query503.putAll(query503.mapValues { it.value.copy() })
            copy.captureReceiptRows.putAll(captureReceiptRows.mapValues { it.value.copy() })
        }
        return copy
    }
}
