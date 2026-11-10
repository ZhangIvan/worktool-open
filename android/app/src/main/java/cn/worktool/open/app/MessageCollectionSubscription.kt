package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService

/** Runtime-owned lifecycle. Service destruction closes its consumer; a new service sees future events only. */
internal class MessageCollectionSubscription(private val create: () -> ContinuousMessageCollection) {
    private val lock=Any()
    private var active=false
    private var service: WorkToolAccessibilityService?=null
    private var consumer: ContinuousMessageCollection?=null
    private val listener: (WorkToolAccessibilityService?) -> Unit = { current ->
        synchronized(lock) {
            if (active) {
                consumer?.let { service?.removeEventSink(it); it.close() }
                service=current
                consumer=if(current != null) create().also { current.addEventSink(it) } else null
            }
        }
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
