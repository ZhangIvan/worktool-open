package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.diagnostic.TerminalDetailsCandidate as C
import cn.worktool.open.feature.executor.exec.StepOutcome
import kotlinx.serialization.json.JsonObject
import java.util.Collections

/** Local-only immutable observation snapshot. No payload, names or attempt identifiers. */
class BatchCellSnapshot internal constructor(
    plan: C.Plan,
    observations: List<C.Observation>,
) {
    private val plan = C.Plan(plan.commandType, plan.targetCount, plan.unitCount, plan.ownerIntent)
    val observations: List<C.Observation> = Collections.unmodifiableList(ArrayList(observations))
    /** Positional projection only. The report adapter separately binds the current normalized intent. */
    fun toCandidateDetails(): JsonObject? = C.map(plan, observations)
    internal fun matches(expected: C.Plan): Boolean {
        val owner = plan.ownerIntent?.get() ?: return false
        return plan.commandType == expected.commandType && plan.targetCount == expected.targetCount &&
            plan.unitCount == expected.unitCount && owner === expected.ownerIntent?.get()
    }
}

/** One-shot plan-owned recorder. Observation ownership is an opaque local reference, not a business ID. */
open class BatchCellCollector internal constructor(
    private val plan: C.Plan,
    private val scope: ScopeAccess = ThreadScope,
) {
    /** Internal fault-injection seam; production uses only the synchronous ThreadLocal below. */
    internal interface ScopeAccess {
        fun get(): Lease?
        fun set(lease: Lease?)
        fun remove()
    }
    private object ThreadScope : ScopeAccess {
        private val active = ThreadLocal<Lease?>()
        override fun get(): Lease? = active.get()
        override fun set(lease: Lease?) { active.set(lease) }
        override fun remove() { active.remove() }
    }
    internal class Lease internal constructor()
    private var owner: Lease? = null
    private var sealed = false
    @Volatile private var disabled = false
    private var snapshot: BatchCellSnapshot? = null
    private val entered = HashSet<C.Position>()
    private val observations = LinkedHashMap<C.Position, C.Observation>()

    @Synchronized internal open fun claim(): Lease? {
        if (owner != null || sealed || disabled) return null
        return Lease().also { owner = it }
    }
    private fun allowed(position: C.Position): Boolean =
        !disabled && !sealed && owner != null && scope.get() === owner && position in plan.positions

    @Synchronized internal open fun enter(target: Int, unit: Int) {
        val position = C.Position(target, unit)
        if (!allowed(position) || position in observations || position in entered) return
        entered.add(position)
    }
    @Synchronized internal open fun returned(target: Int, unit: Int, outcome: StepOutcome) {
        val position = C.Position(target, unit)
        if (!allowed(position) || position !in entered || position in observations) return
        val observation = when (outcome) {
            is StepOutcome.Paused -> C.Observation(position, C.State.UNKNOWN, 0)
            StepOutcome.Success -> C.Observation(position, C.State.LOCAL_COMPLETED, 0)
            is StepOutcome.Failure -> if (outcome.errorCode > 0)
                C.Observation(position, C.State.LOCAL_FAILED, outcome.errorCode)
                else C.Observation(position, C.State.UNKNOWN, 0)
        }
        observations[position] = observation
    }
    @Synchronized internal open fun skipped(target: Int, unit: Int, errorCode: Int) {
        val position = C.Position(target, unit)
        if (!allowed(position) || position in entered || position in observations) return
        observations[position] = C.Observation(position, C.State.NOT_ATTEMPTED, errorCode.coerceAtLeast(0))
    }
    @Synchronized internal open fun seal(lease: Lease?): BatchCellSnapshot? {
        if (disabled || lease == null || lease !== owner) return null
        if (!sealed) {
            sealed = true
            snapshot = BatchCellSnapshot(plan, plan.positions.map { position ->
                observations[position] ?: C.Observation(position, C.State.UNKNOWN, 0)
            })
        }
        return snapshot
    }
    /** Diagnostic failure cannot skip an original action or replace its return/exception. */
    internal fun <T> safely(observe: () -> T): T? {
        if (disabled) return null
        return try { observe() } catch (_: Throwable) { disabled = true; null }
    }
    internal fun <T> inScope(lease: Lease?, action: () -> T): T {
        var previous: Lease? = null
        var previousKnown = false
        safely {
            previous = scope.get()
            previousKnown = true
            scope.set(lease)
        }
        try { return action() } finally {
            if (previousKnown) try {
                if (previous == null) scope.remove() else scope.set(previous)
            } catch (_: Throwable) { disabled = true }
        }
    }
}
