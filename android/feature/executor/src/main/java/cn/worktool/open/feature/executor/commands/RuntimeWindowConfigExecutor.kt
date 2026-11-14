/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.exec.TypedCommandExecutor
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.DeviceConfigPort
import cn.worktool.open.feature.executor.risk.RiskLevel

/**
 * 指令 601 DEVICE_RUNTIME_WINDOW（M3-4 设备域试点，WAVE5-T2a；docs/17 §4.4）：
 * 服务端期望的运行时段配置 → 经 [DeviceConfigPort] 原子落盘 AppSettings 三键 +
 * 版本键。纯设备本地配置写——零企微 UI 动作、零网络副作用。
 *
 * 成功后回执由 DeviceSessionLoop 携 metaJson.configAck:{domain,version}（服务端
 * 据以推进 persisted；301 configVersions 据版本键推进 runtime——本执行器只负责
 * 落盘，回报组装归回路层）。
 *
 * 风险级（FR-53）：**L0**——设备本地配置写（与 server plannedActionNames/端侧
 * 静态兜底表 RiskLevels 同级；非 L1 白名单/限速族、非 L2 审批族）。
 */
class RuntimeWindowConfigExecutor(
    private val port: DeviceConfigPort,
) : TypedCommandExecutor<CommandIntent.DeviceRuntimeWindow>() {

    override val commandType: Int get() = MessageTypes.DEVICE_RUNTIME_WINDOW

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.DeviceRuntimeWindow): ExecutionPlan {
        val steps = buildList {
            add(applyConfigStep(intent))
        }
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            paramsSummary = "domain=${intent.domain} version=${intent.version} " +
                "enabled=${intent.enabled} window=${intent.startMinute}~${intent.endMinute}",
            steps = steps,
        )
    }

    /** 单步原子落盘：三键+版本同 commit（半套=撕裂，见 DeviceConfigPort 契约）。 */
    private fun applyConfigStep(intent: CommandIntent.DeviceRuntimeWindow): PlanStep = PlanStep(
        id = "apply-runtime-window",
        description = "按版本 v${intent.version} 落盘运行时段" +
            "（${intent.startMinute}~${intent.endMinute}${if (intent.enabled) "" else "，关"}）",
    ) { _ ->
        if (port.applyRuntimeWindow(intent.version, intent.enabled, intent.startMinute, intent.endMinute)) {
            StepOutcome.Success
        } else {
            StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "运行时段配置落盘失败（SharedPreferences commit 拒绝；版本 v${intent.version} 未确认，服务端保持 pending）",
            )
        }
    }
}
