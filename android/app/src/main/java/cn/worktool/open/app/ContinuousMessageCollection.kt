package cn.worktool.open.app

import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.accessibility.event.AccessibilityEventSink

/** Extractors require independently reviewed version/asset/event evidence. No production profile exists yet. */
internal fun interface VerifiedMessageExtractor {
    fun extract(event: AccessibilityEventSnapshot, generation: Long): VerifiedMessageObservation?
}

/** Same production event consumer used by tests. No parser fallback, private queue, replay or hash dedup. */
internal class ContinuousMessageCollection(
    private val extractor: VerifiedMessageExtractor?,
    private val generation: () -> Long?,
    private val execute: (() -> Unit) -> Unit = { it() },
    /** 提取器最近一次「跳过」的原因（由提取器在每个空返回前写入）；null = 尚无跳过。只含固定原因码，不含任何内容。 */
    private val skipReason: CaptureSkipReason? = null,
) : AccessibilityEventSink {
    @Volatile private var lastSkip: String? = null
    @Volatile private var lastReject: String? = null
    private var events = 0L                 // extractor invocations (worker thread only)
    @Volatile private var lastEvent = ""
    private val eventMix = LinkedHashMap<String, Int>()   // 类名短名/事件类型 → 次数（worker thread only，有界）
    @Volatile private var eventMixText = ""
    private fun renderNoOutput() {
        // 事件计数与最近事件（类名短名/事件类型/序号）让人一眼看出「诊断是新是旧」：2026-11-27 真机上，一条陈旧的
        // 跳过原因被当成了当前结果。都不含任何消息内容。
        val parts = listOfNotNull(lastSkip?.let { "跳过（$it）" }, lastReject?.let { "异常（$it）" })
        diagnostic = (if (parts.isEmpty()) "未产出（没有有意义的原因）" else "未产出：" + parts.joinToString("；")) +
            "；事件=$events 最近=$lastEvent 画像=$eventMixText"
    }
    @Volatile private var closed = false
    @Volatile var diagnostic: String = "未就绪：消息事件与页面提取规则尚未校准"
        private set
    override fun onAccessibilityEvent(event: AccessibilityEventSnapshot) {
        if (closed) return
        val profile = extractor ?: return // Do not inspect or retain any event text while uncalibrated.
        val observed = generation() ?: run { diagnostic="未就绪：会话尚未确认或权限不可用"; return }
        if (event.packageName != "com.tencent.wework") return
        // Strip notification text; only the reviewed tree adapter may acquire content on the bounded worker.
        val metadata=event.copy(texts=emptyList())
        try { execute { consume(profile, metadata, observed) } }
        catch (_: java.util.concurrent.RejectedExecutionException) { diagnostic="繁忙：当前事件未采集，不缓存、不补投" }
    }
    private fun consume(profile:VerifiedMessageExtractor,event:AccessibilityEventSnapshot,observed:Long) {
        if(closed || generation()!=observed)return
        // 2026-11-27 真机端到端：旧文案把「抛异常」和「正常跳过」混为一谈且不指明原因，现场无法诊断。
        // 现在异常带类型与检查点说明，跳过带提取器给出的原因码；都不包含任何消息内容。
        events++
        val key = "${event.className?.substringAfterLast('.') ?: "?"}/${event.eventType}"
        val tag = "[$key #$events]"
        lastEvent = tag
        // 事件画像：让人一眼看出「会话窗口事件（/32 + 会话 Activity 类名）到底来没来」。
        if (eventMix.size >= 16) eventMix.clear()
        eventMix[key] = (eventMix[key] ?: 0) + 1
        eventMixText = eventMix.entries.sortedByDescending { it.value }.take(8).joinToString(",") { "${it.key}×${it.value}" }
        val skipSeqBefore = skipReason?.seq ?: 0
        val observation = try { profile.extract(event, observed) } catch (e: Exception) {
            lastReject = "$tag ${e.javaClass.simpleName}: ${e.message}" + (e as? cn.worktool.open.feature.executor.runtime.QueryWindowRejected)
                ?.let { " [query_window_v1:${it.reason.name}]" + (it.inventory?.let { inv -> " [${inv.diagnostic()}]" } ?: "") }.orEmpty()
            renderNoOutput()
            return
        } ?: run {
            // 只有「本次提取」写下的原因才算数（序号有变化）；非会话窗口事件的跳过是高频噪声
            //（内容变化事件携带控件类名），不进入跳过行，只在事件计数/最近事件里可见。
            val skip = skipReason
            if (skip != null && skip.seq != skipSeqBefore && skip.last?.startsWith("event-shape") != true)
                lastSkip = "${skip.last} $tag"
            renderNoOutput()
            return
        }
        if (closed || generation() != observed) return
        if (observation.bean.type != 101 || !observation.attempt.submit(observation.bean)) {
            diagnostic = "未接纳：会话已变化或本地发送通道拒绝；不缓存、不补投"
            return
        }
        lastSkip = null; lastReject = null // 成功后不再把历史原因当作当前状态
        diagnostic = "本地发送通道已接纳；服务端持久接收未确认"
    }
    fun close() { closed=true; diagnostic="已停止：消息事件订阅已撤销" }
}

/** 提取器与事件消费者之间传递「跳过原因」的只写读位（单线程消费；volatile 仅为可见性）。 */
internal class CaptureSkipReason {
    @Volatile var last: String? = null
        private set
    @Volatile var seq = 0
        private set
    fun set(reason: String) { last = reason; seq++ }
}
