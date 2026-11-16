package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean

/** Runtime-owned lifecycle. Service destruction closes its consumer; a new service sees future events only. */
internal class MessageCollectionSubscription(
    /** W2G-6：会话在跑时失绑（绑定真值 非空→空 迁移）的用户提示回调（构造注入，不触 service API）。 */
    private val onServiceLost: () -> Unit = {},
    private val onServiceRetired: () -> Unit = {},
    private val currentService: () -> WorkToolAccessibilityService? = { WorkToolAccessibilityService.instance },
    private val subscribe: ((WorkToolAccessibilityService?) -> Unit) -> Unit =
        { WorkToolAccessibilityService.addConnectionListener(it) },
    private val unsubscribe: ((WorkToolAccessibilityService?) -> Unit) -> Unit =
        { WorkToolAccessibilityService.removeConnectionListener(it) },
    private val create: (WorkToolAccessibilityService, () -> Boolean) -> ContinuousMessageCollection,
) {
    private val lock = Any()
    private var active = false
    private var revision = 0L
    private var service: WorkToolAccessibilityService? = null
    private var consumer: ContinuousMessageCollection? = null
    private var serviceLease: AtomicBoolean? = null
    private val unbindNotice = A11yUnbindNotice()

    private val listener: (WorkToolAccessibilityService?) -> Unit = listener@{ current ->
        val (binding, retired, lost) = synchronized(lock) {
            if (!active || service === current || currentService() !== current) return@listener
            val retired = service != null
            serviceLease?.set(false)
            serviceLease = null
            consumer?.let { service?.removeEventSink(it); it.close() }
            consumer = null
            service = current
            Triple(++revision, retired, unbindNotice.onConnection(current != null))
        }
        // A replacement must retire consent before its consumer can read. The
        // callbacks run outside the subscription lock to preserve lock order.
        if (retired) onServiceRetired()
        synchronized(lock) {
            if (active && revision == binding && current != null && currentService() === current) {
                val lease = AtomicBoolean(true)
                serviceLease = lease
                consumer = create(current) { lease.get() && currentService() === current }
                    .also { current.addEventSink(it) }
            }
        }
        if (lost) onServiceLost()
    }

    fun start() {
        synchronized(lock) {
            if (active) return
            active = true
            subscribe(listener)
        }
    }

    fun stop() {
        synchronized(lock) {
            active = false
            revision++
            serviceLease?.set(false)
            serviceLease = null
            consumer?.let { service?.removeEventSink(it); it.close() }
            consumer = null
            service = null
            unsubscribe(listener)
        }
    }

    fun diagnostic(): String = synchronized(lock) {
        if(!active) "已停止：持续消息采集未启动"
        else consumer?.diagnostic ?: "未就绪：无障碍服务未连接"
    }
}

/**
 * W2G-6（纯 JVM）：会话运行期间的无障碍失绑提示迁移判定。
 * 绑定真值 非空→空 迁移 = 一次用户提示；初始即空（会话启动时服务本就未连接）
 * 不提示——否则每次启动都会误报；再次连接后再次失绑 = 新的一次提示。
 */
internal class A11yUnbindNotice {
    private var connected = false

    /** 记录绑定真值迁移；@return 本次是否构成失绑（非空→空，供调用方在锁外提示）。 */
    fun onConnection(connectedNow: Boolean): Boolean {
        val lost = connected && !connectedNow
        connected = connectedNow
        return lost
    }

    companion object {
        /** 用户提示事件行（会话在跑时失绑：指令将失败的原因显形，审计 §3.1 缺口）。 */
        const val MESSAGE = "无障碍服务连接已断开，指令将失败；请在系统无障碍设置中重新开启（主界面状态卡有入口）"
    }
}
