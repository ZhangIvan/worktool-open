package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService

/** Runtime-owned lifecycle. Service destruction closes its consumer; a new service sees future events only. */
internal class MessageCollectionSubscription(
    /** W2G-6：会话在跑时失绑（绑定真值 非空→空 迁移）的用户提示回调（构造注入，不触 service API）。 */
    private val onServiceLost: () -> Unit = {},
    private val create: () -> ContinuousMessageCollection,
) {
    private val lock=Any()
    private var active=false
    private var service: WorkToolAccessibilityService?=null
    private var consumer: ContinuousMessageCollection?=null
    private val unbindNotice = A11yUnbindNotice()
    private val listener: (WorkToolAccessibilityService?) -> Unit = { current ->
        var lost=false
        synchronized(lock) {
            if (active) {
                lost=unbindNotice.onConnection(current != null)
                consumer?.let { service?.removeEventSink(it); it.close() }
                service=current
                consumer=if(current != null) create().also { current.addEventSink(it) } else null
            }
        }
        // W2G-6：失绑提示在订阅锁外执行——appendEvent 走 SessionRuntime 锁，而 stop()
        // 按 Runtime 锁→订阅锁 的顺序取锁；锁内回调会构成逆序死锁面。
        if (lost) onServiceLost()
    }
    fun start() { synchronized(lock) { if(active)return;active=true;WorkToolAccessibilityService.addConnectionListener(listener) } }
    fun stop() {
        synchronized(lock) {
            active=false
            consumer?.let { service?.removeEventSink(it);it.close() }
            consumer=null;service=null
            WorkToolAccessibilityService.removeConnectionListener(listener)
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
