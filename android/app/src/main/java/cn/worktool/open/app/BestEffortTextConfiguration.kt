package cn.worktool.open.app

import cn.worktool.open.feature.executor.commands.BestEffortObservation
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules

/** Isolated synthetic composition only. NOT installed by SessionRuntime or any production UI. */
data class BestEffortTextConfiguration(
    val rules: WeworkScreenRules = WeworkScreenRules(),
    /** Ephemeral observation: only UNKNOWN survives journal recovery, not these fields. */
    val observed: (BestEffortObservation) -> Unit = {},
)
