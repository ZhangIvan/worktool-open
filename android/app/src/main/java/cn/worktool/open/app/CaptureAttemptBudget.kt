package cn.worktool.open.app

import cn.worktool.open.core.protocol.WeworkMessageBean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Loaded only after a reviewed profile is ready; SQLite remains the sole claim authority. */
internal class CaptureAttemptBudget(
    spentIds: Set<String>,
    private val persist: (grantId: String, subjectDigest: String, expiresAt: Long) -> Boolean,
) {
    enum class Status { AVAILABLE, SPENT, UNKNOWN }
    private val occupied = ConcurrentHashMap<String, Status>().apply {
        spentIds.forEach { put(it, Status.SPENT) }
    }

    fun status(grantId: String): Status = occupied[grantId] ?: Status.AVAILABLE

    fun claim(grantId: String, subjectDigest: String, expiresAt: Long): Boolean {
        if (occupied.putIfAbsent(grantId, Status.UNKNOWN) != null) return false
        if (!runCatching { persist(grantId, subjectDigest, expiresAt) }.getOrDefault(false)) return false
        occupied[grantId] = Status.SPENT
        return true
    }
}

internal class CaptureObservationAttempt(
    val current: () -> Boolean,
    private val publish: (WeworkMessageBean) -> Boolean,
) {
    private val submitted = AtomicBoolean()
    fun submit(bean: WeworkMessageBean): Boolean =
        submitted.compareAndSet(false, true) && current() && publish(bean)
}

internal data class VerifiedMessageObservation(
    val bean: WeworkMessageBean,
    val attempt: CaptureObservationAttempt,
)
