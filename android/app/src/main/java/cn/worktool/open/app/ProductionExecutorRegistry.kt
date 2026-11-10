package cn.worktool.open.app

import android.content.Context
import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.commands.GetMyInfoExecutor
import cn.worktool.open.feature.executor.commands.CalibratedMyInfoExecutor
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.ExecutorBindings
import cn.worktool.open.feature.executor.risk.RiskLevel

/** Ordinary product SessionRuntime assembly. Other commands keep their existing registrations. */
internal class ProductionExecutorRegistry(private val profileRules: ProductionProfileRules,
    private val controllerLog: ((String) -> Unit)? = null) {
    fun create(bindings: ExecutorBindings): ExecutorRegistry = ExecutorRegistry.defaultFullBatch(
        bindings,
        controllerLog = controllerLog,
        myInfoExecutor = object : TypedCommandExecutor<CommandIntent.GetMyInfo>() {
            override val commandType = MessageTypes.GET_MY_INFO
            override fun riskLevel(intent: CommandIntent) = RiskLevel.L0
            override fun buildTypedPlan(intent: CommandIntent.GetMyInfo): ExecutionPlan {
                // Re-read for every plan, including a reused base registry. No session-start cache.
                // This is not an atomic guarantee against an app upgrade during later UI actions.
                val rules = profileRules.resolve()
                if (rules != null) {
                    if (runCatching { rules.def(CalibratedMyInfoExecutor.PREFIX + "title") }.isSuccess)
                        return CalibratedMyInfoExecutor(bindings.structured, rules).buildPlan(intent)
                    return GetMyInfoExecutor(bindings.structured, rules).buildPlan(intent)
                }
                return ExecutionPlan(commandType, RiskLevel.L0, intent.targetDescription,
                    "profileRules=uncalibrated", listOf(PlanStep("profile-rules-unavailable",
                        ProductionProfileRules.UNAVAILABLE_REASON) {
                        StepOutcome.Failure(ExecutorErrorCodes.COMMAND_UNSUPPORTED,
                            ProductionProfileRules.UNAVAILABLE_REASON)
                    }))
            }
        },
    )

    companion object {
        fun fromContext(context: Context, controllerLog: ((String) -> Unit)? = null) =
            ProductionExecutorRegistry(ProductionProfileRules.fromContext(context), controllerLog)
    }
}
