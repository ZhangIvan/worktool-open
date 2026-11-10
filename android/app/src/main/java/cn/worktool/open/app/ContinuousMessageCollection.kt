package cn.worktool.open.app

import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.core.accessibility.event.AccessibilityEventSink
import cn.worktool.open.core.protocol.WeworkMessageBean

/** Extractors require independently reviewed version/asset/event evidence. No production profile exists yet. */
internal fun interface VerifiedMessageExtractor {
    fun extract(event: AccessibilityEventSnapshot): List<WeworkMessageBean>
}

/** Same production event consumer used by tests. No parser fallback, private queue, replay or hash dedup. */
internal class ContinuousMessageCollection(
    private val extractor: VerifiedMessageExtractor?,
    private val generation: () -> Long?,
    private val admit: (Long, WeworkMessageBean) -> Boolean,
    private val execute: (() -> Unit) -> Unit = { it() },
) : AccessibilityEventSink {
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
        val beans = try { profile.extract(event) } catch (_: Exception) {
            diagnostic="未就绪：已校准提取器拒绝当前事件"; return
        }
        if (closed || generation() != observed) return
        for (bean in beans) {
            if (bean.type != 101 || closed || generation() != observed || !admit(observed, bean)) {
                diagnostic="未接纳：会话已变化或本地发送通道拒绝；不缓存、不补投"; return
            }
        }
        if (beans.isNotEmpty()) diagnostic="本地发送通道已接纳；服务端持久接收未确认"
    }
    fun close() { closed=true; diagnostic="已停止：消息事件订阅已撤销" }
}
