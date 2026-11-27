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
    private fun renderNoOutput() {
        diagnostic = listOfNotNull(lastSkip?.let { "跳过（$it）" }, lastReject?.let { "异常（$it）" })
            .joinToString("；", prefix = "未产出：").ifEmpty { diagnostic }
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
        val observation = try { profile.extract(event, observed) } catch (e: Exception) {
            lastReject = "${e.javaClass.simpleName}: ${e.message}" + (e as? cn.worktool.open.feature.executor.runtime.QueryWindowRejected)
                ?.let { " [query_window_v1:${it.reason.name}]" + (it.inventory?.let { inv -> " [${inv.diagnostic()}]" } ?: "") }.orEmpty()
            renderNoOutput()
            return
        } ?: run {
            // 非会话窗口事件的跳过是高频噪声（内容变化事件携带控件类名），不得覆盖有意义的原因。
            skipReason?.last?.let { if (!it.startsWith("event-shape")) lastSkip = it }
            renderNoOutput()
            return
        }
        if (closed || generation() != observed) return
        if (observation.bean.type != 101 || !observation.attempt.submit(observation.bean)) {
            diagnostic = "未接纳：会话已变化或本地发送通道拒绝；不缓存、不补投"
            return
        }
        diagnostic = "本地发送通道已接纳；服务端持久接收未确认"
    }
    fun close() { closed=true; diagnostic="已停止：消息事件订阅已撤销" }
}

/** 提取器与事件消费者之间传递「跳过原因」的只写读位（单线程消费；volatile 仅为可见性）。 */
internal class CaptureSkipReason { @Volatile var last: String? = null }
