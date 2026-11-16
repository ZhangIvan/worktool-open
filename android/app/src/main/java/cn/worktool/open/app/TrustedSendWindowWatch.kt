/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.WorkToolAccessibilityService
import cn.worktool.open.core.accessibility.event.AccessibilityEventSink
import cn.worktool.open.core.accessibility.event.AccessibilityEventSnapshot
import cn.worktool.open.feature.executor.commands.SendWindowWatch
import java.util.concurrent.atomic.AtomicLong

/** The counter also advances when a successful service binding is interrupted. */
internal open class AccessibilityForeignWindowWatch(
    private val targetPackage: String = WETARGET_PACKAGE,
    private val selfPackage: String? = null,
    private val readForeground: (WorkToolAccessibilityService) -> List<SendWindowWatch.ForegroundWindowFacts>? =
        ::readTrustedSendForegroundWindows,
) : SendWindowWatch {
    internal class Attachment(val service: WorkToolAccessibilityService, val isCurrent: () -> Boolean)

    private val disruptions = AtomicLong()
    @Volatile private var attachment: Attachment? = null
    internal val observedIntrusions: Long get() = disruptions.get()

    internal fun attached(binding: Attachment) { attachment = binding }

    internal fun detached(binding: Attachment) {
        if (attachment === binding) {
            attachment = null
            disruptions.incrementAndGet()
        }
    }

    open fun onEvent(event: AccessibilityEventSnapshot) {
        if (event.eventType != WINDOW_STATE_CHANGED) return
        val pkg = event.packageName
        if (pkg != null && (pkg == targetPackage || pkg == selfPackage)) return
        disruptions.incrementAndGet()
    }

    private fun currentAttachment(): Attachment? = attachment?.takeIf { it.isCurrent() }

    override fun foreignIntrusionCount(): Long? {
        val binding = currentAttachment() ?: return null
        val count = disruptions.get()
        return count.takeIf { it >= 0L && currentAttachment() === binding }
    }

    override fun foregroundWindows(): List<SendWindowWatch.ForegroundWindowFacts>? {
        val binding = currentAttachment() ?: return null
        val windows = runCatching { readForeground(binding.service) }.getOrNull()
        return windows.takeIf { currentAttachment() === binding }
    }

    private companion object {
        const val WINDOW_STATE_CHANGED = 0x00000020
    }
}

@Suppress("DEPRECATION")
private fun readTrustedSendForegroundWindows(
    service: WorkToolAccessibilityService,
): List<SendWindowWatch.ForegroundWindowFacts> {
    // Metadata selects the only candidate before acquiring a root.
    val window = service.windows.orEmpty().singleOrNull { it.isActive || it.isFocused } ?: return emptyList()
    val root = window.root
    try {
        return listOf(SendWindowWatch.ForegroundWindowFacts(
            root?.packageName?.toString(), window.id, window.isActive, window.isFocused,
        ))
    } finally {
        root?.recycle()
    }
}

/** A session owns one listener and one committed sink. Platform registration may complete
 * after cancellation or replacement, so each in-flight registration releases its own sink. */
internal class AccessibilityForeignWindowWatchBinding(
    private val watch: AccessibilityForeignWindowWatch,
    private val currentService: () -> WorkToolAccessibilityService? = { WorkToolAccessibilityService.instance },
    private val addListener: ((WorkToolAccessibilityService?) -> Unit) -> Unit =
        { WorkToolAccessibilityService.addConnectionListener(it) },
    private val removeListener: ((WorkToolAccessibilityService?) -> Unit) -> Unit =
        { WorkToolAccessibilityService.removeConnectionListener(it) },
    private val addSink: (WorkToolAccessibilityService, AccessibilityEventSink) -> Unit =
        { service, sink -> service.addEventSink(sink) },
    private val removeSink: (WorkToolAccessibilityService, AccessibilityEventSink) -> Unit =
        { service, sink -> service.removeEventSink(sink) },
) : AutoCloseable {
    private class Installed(val binding: AccessibilityForeignWindowWatch.Attachment, val sink: AccessibilityEventSink)

    private val lock = Any()
    private var started = false
    private var closed = false
    private var listenerInstalled = false
    private var epoch = 0L
    private var observedService: WorkToolAccessibilityService? = null
    private var installed: Installed? = null
    private val listener: (WorkToolAccessibilityService?) -> Unit = ::onConnection

    fun start() {
        synchronized(lock) {
            if (started || closed) return
            started = true
        }
        var added = false
        try {
            addListener(listener) // May call listener synchronously.
            added = true
        } finally {
            if (!added) close()
            val release = synchronized(lock) {
                if (added && !closed) {
                    listenerInstalled = true
                    false
                } else true
            }
            if (release) runCatching { removeListener(listener) }
        }
    }

    private fun forgetSink(): Installed? {
        val previous = installed
        installed = null
        previous?.let { watch.detached(it.binding) }
        return previous
    }

    private fun release(previous: Installed?) {
        if (previous != null) runCatching { removeSink(previous.binding.service, previous.sink) }
    }

    private fun onConnection(service: WorkToolAccessibilityService?) {
        val (ticket, previous) = synchronized(lock) {
            if (!started || closed || currentService() !== service || observedService === service) return
            observedService = service
            ++epoch to forgetSink()
        }
        release(previous)
        if (service == null) return

        fun current() = !closed && epoch == ticket && currentService() === service
        val attachment = AccessibilityForeignWindowWatch.Attachment(service) {
            synchronized(lock) { current() && installed?.binding?.service === service }
        }
        val sink = object : AccessibilityEventSink {
            override fun onAccessibilityEvent(event: AccessibilityEventSnapshot) {
                synchronized(lock) {
                    if (installed?.binding === attachment && current()) watch.onEvent(event)
                }
            }
        }
        val entry = Installed(attachment, sink)
        if (!synchronized(lock) { current() }) return
        val registered = runCatching { addSink(service, sink) }.isSuccess
        val retained = synchronized(lock) {
            if (registered && current()) {
                installed = entry
                watch.attached(attachment)
                true
            } else false
        }
        if (!retained) release(entry)
    }

    override fun close() {
        val (remove, previous) = synchronized(lock) {
            if (closed) return
            closed = true
            epoch++
            observedService = null
            val remove = listenerInstalled
            listenerInstalled = false
            remove to forgetSink()
        }
        release(previous)
        if (remove) runCatching { removeListener(listener) }
    }
}
