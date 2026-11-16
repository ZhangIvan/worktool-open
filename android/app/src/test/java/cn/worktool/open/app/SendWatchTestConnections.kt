package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.event.AccessibilityEventSink

internal class SendWatchTestConnections(var service: WorkToolAccessibilityService? = null) {
    val listeners = mutableListOf<(WorkToolAccessibilityService?) -> Unit>()
    val sinks = mutableListOf<Pair<WorkToolAccessibilityService, AccessibilityEventSink>>()
    var listenerAdds = 0
    var listenerRemoves = 0
    var sinkAdds = 0
    var sinkRemoves = 0
    var onListenerAdded: () -> Unit = {}
    var onSinkAdded: (WorkToolAccessibilityService) -> Unit = {}

    fun connection(next: WorkToolAccessibilityService?) {
        service = next
        listeners.toList().forEach { it(next) }
    }

    fun createBinding(watch: AccessibilityForeignWindowWatch) = AccessibilityForeignWindowWatchBinding(
        watch = watch,
        currentService = { service },
        addListener = { callback ->
            listenerAdds++
            listeners.add(callback)
            callback(service)
            onListenerAdded()
        },
        removeListener = { callback ->
            check(listeners.remove(callback))
            listenerRemoves++
        },
        addSink = { current, sink ->
            sinkAdds++
            sinks.add(current to sink)
            onSinkAdded(current)
        },
        removeSink = { current, sink ->
            check(sinks.remove(current to sink))
            sinkRemoves++
        },
    )
}
