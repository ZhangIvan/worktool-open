package cn.worktool.open.feature.executor.diagnostic

import cn.worktool.open.feature.executor.intent.CommandIntent
import kotlinx.serialization.json.*

/** Bounded positional mapper. Does not inspect legacy TargetOutcome or perform transport. */
object TerminalDetailsCandidate {
    const val MAX_CELLS = 256
    const val MAX_BYTES = 32768
    enum class State { NOT_ATTEMPTED, LOCAL_COMPLETED, LOCAL_FAILED, UNKNOWN }
    data class Position(val targetIndex: Int, val unitIndex: Int)
    data class Observation(val position: Position, val state: State, val errorCode: Int)
    // Coordinates come from the normalized intent, never a lookup by target name.
    class Plan internal constructor(val commandType: Int, val targetCount: Int, val unitCount: Int,
        internal val ownerIntent: java.lang.ref.WeakReference<CommandIntent>? = null) {
        val positions: List<Position> = (0 until targetCount).flatMap { t ->
            (0 until unitCount).map { u -> Position(t, u) }
        }
    }
    fun plan(intent: CommandIntent): Plan? {
        val sizes = when (intent) {
            is CommandIntent.SendMultiMessage -> intent.receivers.size to intent.messages.size
            is CommandIntent.SendBatchText -> intent.targets.size to intent.texts.size
            else -> return null
        }
        if (sizes.first !in 1..MAX_CELLS || sizes.second !in 1..MAX_CELLS ||
            sizes.first.toLong() * sizes.second > MAX_CELLS) return null
        return Plan(intent.commandType, sizes.first, sizes.second, java.lang.ref.WeakReference(intent))
    }
    /** Null rejects the entire optional detail, never the original terminal receipt.
     * Missing observations remain UNKNOWN, not NOT_ATTEMPTED. Caller must establish
     * same-attempt positional provenance; this helper is not an execution collector.
     */
    fun map(plan: Plan, observations: List<Observation>): JsonObject? {
        if (plan.commandType !in listOf(229,238) || plan.targetCount !in 1..MAX_CELLS || plan.unitCount !in 1..MAX_CELLS || plan.targetCount.toLong()*plan.unitCount > MAX_CELLS) return null
        if (observations.size > MAX_CELLS || observations.map { it.position }.distinct().size != observations.size) return null
        if (observations.any { it.position !in plan.positions || it.errorCode < 0 ||
                    (it.state == State.LOCAL_COMPLETED && it.errorCode != 0) ||
                    (it.state == State.LOCAL_FAILED && it.errorCode == 0) }) return null
        val byPosition = observations.associateBy { it.position }
        val result = buildJsonObject {
            put("version", 1); put("commandType", plan.commandType)
            put("targetCount", plan.targetCount); put("unitCount", plan.unitCount)
            put("coverage", "COMPLETE")
            putJsonArray("cells") {
                plan.positions.forEach { position ->
                    val observed = byPosition[position]
                    add(buildJsonObject {
                        put("targetIndex", position.targetIndex); put("unitIndex", position.unitIndex)
                        put("state", (observed?.state ?: State.UNKNOWN).name)
                        put("errorCode", observed?.errorCode ?: 0)
                    })
                }
            }
        }
        return result.takeIf { it.toString().toByteArray(Charsets.UTF_8).size <= MAX_BYTES }
    }
}
