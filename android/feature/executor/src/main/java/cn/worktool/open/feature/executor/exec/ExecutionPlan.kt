/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.exec

import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.UiDriver

/**
 * 执行计划单步（T3.1）：描述 + 动作。
 *
 * [description] 是干跑报告（FR-54「报告含目标/参数/风险级 + 将要做什么」）的
 * 数据来源——干跑只读 [description]，不执行 [action]，两者由同一 [ExecutionPlan]
 * 产出，保证「干跑与真实执行同引擎同路径（仅 policy 开关）」。
 */
class PlanStep(
    /** 稳定步骤 ID（报告/审计引用，如 `locate-conversation`）。 */
    val id: String,
    /** 人类可读描述（干跑报告直接展示）。 */
    val description: String,
    /**
     * 尽力而为步（2026-11-25）：命令结果不依赖本步（如 503 读取后的归位清理）。[CommandRunner]
     * 对其跳过步前/步后的窗口守卫复核——返回键之后窗口刚切换时复核会以 QueryWindowRejected
     * 结束整发命令（真机 11-25 实证：503 已读 7 字段被丢、回执 201099）。本步自身的
     * Failure/Paused 语义不变；执行作用域失效（executionValid）检查照常。
     * 位置须在 [action] 之前：保持尾随 lambda 绑定到 action（186 处调用点零改动）。
     */
    val bestEffort: Boolean = false,
    /** 真实执行动作：在驱动上执行一步，返回成功或失败。 */
    val action: (UiDriver) -> StepOutcome,
)

/**
 * 步骤化执行计划（CommandExecutor 的输出）。
 *
 * 计划是**纯数据 + 纯函数**：不含界面状态，构造后可在任意 [UiDriver] 上重放
 * （JVM Fake 与真机同构）；执行顺序语义由 [CommandRunner] 统一驱动
 * （顺序执行、步间暂停断点、首错即停）。
 */
class ExecutionPlan(
    val commandType: Int,
    val riskLevel: RiskLevel,
    /** 目标（会话/群/成员），干跑报告「目标」字段。 */
    val target: String,
    /** 参数摘要（干跑报告「参数」字段；注意不落敏感正文，报告消费方按 SR-06 脱敏）。 */
    val paramsSummary: String,
    val steps: List<PlanStep>,
    /**
     * 计划级清理钩子（W-M6 B3-237 收口）：成功/失败/暂停/异常**全部**终态路径后由
     * [CommandRunner] 执行一次——互斥锁等资源的异常安全释放（对齐上游「异常即
     * 释放」；幂等性归调用方，如 AtomicSingleFlightGuard.release）。null=无清理。
     */
    val cleanup: (() -> Unit)? = null,
    /**
     * 跑完后归位（2026-11-29）：在查询守卫作用域**关闭之后**、用原生驱动执行的尽力而为动作（如读完收抽屉、
     * 从群设置页回消息列表）。放在这里而不是步骤里，是因为守卫驱动在读取后常被黏性拒绝，连返回键都发不出去
     * （真机实证：506 末尾/读取步内的归位时灵时不灵）。只在计划成功后执行；任何异常都被 [CommandRunner] 吞掉。
     */
    val afterRun: ((UiDriver) -> Unit)? = null,
    /** Local 201 evidence, never a recovery token or wire payload. */
    val stopHomeProgress: (() -> StopHomeProgress?)? = null,
    /** Pure local snapshot only; not invoked by dryRun. Scoped to this plan's reader. */
    val queryStopDiagnostics: (() -> cn.worktool.open.feature.executor.runtime.QueryStopDiagnostics)? = null,
    /** Local-only, one-shot observation ownership; no wire or persistence contract. */
    internal val batchCellCollector: cn.worktool.open.feature.executor.diagnostic.BatchCellCollector? = null,
)

/** 单步结果。 */
sealed class StepOutcome {
    object Success : StepOutcome()

    /** A step stopped at its internal safety boundary; not failure or successful completion. */
    data class Paused(val reason: String, val source: String? = null) : StepOutcome()

    /** 失败：计划终止（首错即停），错误码见 [ExecutorErrorCodes]。 */
    data class Failure(val errorCode: Int, val reason: String) : StepOutcome()

    companion object {
        fun success(): StepOutcome = Success

        fun failure(errorCode: Int, reason: String): StepOutcome = Failure(errorCode, reason)
    }
}

/** Immutable observation of one 201 attempt. No automatic resumption is supported. */
data class StopHomeProgress(
    val pauseAcquired: Boolean,
    val backAttempts: Int,
    val backsAccepted: Int,
    val homeVerified: Boolean,
    val pauseAcquisitionUnknown: Boolean = false,
) {
    val effectUnknown: Boolean get() = pauseAcquisitionUnknown || (backAttempts > 0 && !homeVerified)
    val resumeState: String? get() = null
    val remainingStepIds: List<String> get() =
        if (homeVerified) emptyList() else listOf("go-home", "await-home-ready")
}
