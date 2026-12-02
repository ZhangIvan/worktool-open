/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.feature.executor.exec.CommandExecutor
import cn.worktool.open.feature.executor.exec.ExecutionPlan
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.risk.RiskLevel

/** 终态：成功 / 失败 / 暂停拦截（FR-52 非错误语义，单独状态）。 */
enum class ExecutionStatus { SUCCEEDED, FAILED, PAUSED }

/** 已执行步骤留痕（每步一条，审计/回执映射消费）。 */
data class StepRecord(
    val id: String,
    val description: String,
    val index: Int,
    val succeeded: Boolean,
    val errorCode: Int?,
    val errorReason: String?,
)

/**
 * 真实执行报告（socketType=3 回执的端侧数据源，映射以 T3.2 冻结为准）。
 *
 * - PAUSED（执行前拦截）：executedSteps 为空、skippedStepIds=全量（在线指令只入队
 *   不执行的入队动作归上层调度）；
 * - PAUSED（步间断点）：executedSteps=已安全完成部分（FR-52「进行中动作序列执行至
 *   安全断点停止」，断点 = 步边界）；
 * - FAILED：首错即停，errorStep 定位失败步骤。
 */
data class ExecutionReport(
    val commandType: Int,
    val riskLevel: RiskLevel,
    val status: ExecutionStatus,
    val errorCode: Int,
    val errorReason: String?,
    val errorStepId: String?,
    val executedSteps: List<StepRecord>,
    val skippedStepIds: List<String>,
    val plannedStepIds: List<String>,
    val startedAtMillis: Long,
    val finishedAtMillis: Long,
    /** PAUSED 时的暂停来源（FR-52 三处一致性核对用）。 */
    val pausedBySource: String?,
    /** Local diagnostic only. Not a wire/query payload or completeness assertion. */
    val queryStopDiagnostics: QueryStopDiagnostics? = null,
    val stopHomeProgress: cn.worktool.open.feature.executor.exec.StopHomeProgress? = null,
    /** Local observation only, including paused diagnostics; never a terminal receipt. */
    internal val batchCellSnapshot: cn.worktool.open.feature.executor.diagnostic.BatchCellSnapshot? = null,
)

/**
 * 干跑报告（FR-54）：指令「将要做什么」，不产生任何真实副作用。
 *
 * 与真实执行同引擎同路径：同一 [ExecutionPlan] 产物，仅策略开关
 * （[dryRun] 不触碰 [UiDriver]，也不受暂停门拦截——干跑无副作用，属安全操作）。
 */
data class DryRunReport(
    val commandType: Int,
    val riskLevel: RiskLevel,
    val target: String,
    val paramsSummary: String,
    /** 计划步骤（id: description 逐条），即「将要做什么」。 */
    val plannedSteps: List<String>,
)

/**
 * 执行引擎（T3.1）：意图 → 执行器路由 → 暂停门（FR-52）→ 计划逐步执行 / 干跑（FR-54）。
 *
 * 纯状态机：不持有界面状态，一切界面交互经 [UiDriver]；时钟取自驱动
 * （[UiDriver.nowMillis]），JVM 单测可用假时钟确定性复现超时。
 */
class CommandRunner(
    private val driver: UiDriver,
    private val pauseManager: PauseManager,
    private val executionValid: () -> Boolean = { true },
) {

    /** 干跑（FR-54）：只构建计划并产出报告，不执行任何步骤动作。 */
    fun dryRun(
        intent: CommandIntent,
        registry: ExecutorRegistry,
    ): DryRunReport {
        val executor = registry.executorFor(intent.commandType)
            ?: return unsupportedDryRun(intent)
        return planToDryRunReport(executor, intent)
    }

    /**
     * 真实执行。
     *
     * 门序（固定，便于测试）：执行前暂停门 → 逐步执行（每步前再查暂停门 = 安全断点）
     * → 首错即停。
     */
    fun execute(
        intent: CommandIntent,
        registry: ExecutorRegistry,
    ): ExecutionReport {
        val startedAt = driver.nowMillis()
        var cellLease: cn.worktool.open.feature.executor.diagnostic.BatchCellCollector.Lease? = null

        fun report(
            status: ExecutionStatus,
            errorCode: Int,
            reason: String?,
            errorStepId: String?,
            plan: ExecutionPlan?,
            executed: List<StepRecord>,
            pausedSource: String? = null,
        ) = ExecutionReport(
            commandType = intent.commandType,
            riskLevel = plan?.riskLevel
                ?: registry.executorFor(intent.commandType)?.riskLevel(intent)
                ?: RiskLevel.L0,
            status = status,
            errorCode = errorCode,
            errorReason = reason,
            errorStepId = errorStepId,
            executedSteps = executed,
            skippedStepIds = plan?.steps?.map { it.id }?.drop(executed.size) ?: emptyList(),
            plannedStepIds = plan?.steps?.map { it.id } ?: emptyList(),
            startedAtMillis = startedAt,
            finishedAtMillis = driver.nowMillis(),
            pausedBySource = pausedSource,
            stopHomeProgress = plan?.stopHomeProgress?.invoke(),
            // Observation must not replace the execution outcome if a provider is faulty.
            queryStopDiagnostics = try {
                // Validate a possible bound only; never derive observations from StepRecord.
                plan?.queryStopDiagnostics?.invoke()?.takeIf { it.observedPages in 0..plan.steps.size }?.copy()
            } catch (_: Throwable) { null },
            batchCellSnapshot = plan?.batchCellCollector?.let { it.safely { it.seal(cellLease) } },
        )

        val executor: CommandExecutor = registry.executorFor(intent.commandType)
            ?: return report(
                ExecutionStatus.FAILED,
                ExecutorErrorCodes.COMMAND_UNSUPPORTED,
                "指令 ${intent.commandType} 未注册执行器（P0 子集=${registry.supportedTypes.sorted()})",
                null,
                null,
                emptyList(),
            )

        val plan = executor.buildPlan(intent)
        cellLease = plan.batchCellCollector?.let { it.safely { it.claim() } }
        try {

        // FR-52 暂停门（执行前）：接管期间在线指令只入队不执行 → 端侧零副作用返回。
        if (pauseManager.isPaused()) {
            return report(
                ExecutionStatus.PAUSED,
                ExecutorErrorCodes.PAUSED_BY_USER_TAKEOVER,
                "用户接管暂停中，指令未执行（只入队语义归上层调度）",
                null,
                plan,
                emptyList(),
                pauseManager.pauseSource(),
            )
        }

        // 目标前置门（2026-11-03 会话 9 补位；2026-11-04 44a16bb 改 detect-only）：
        // 只检测企微是否在前台，**不自动拉起**（所有者安全指令，消除企微风控面）；
        // 前台不可得（服务未连/企微未装/用户未手动切前台）以 201010 如实失败——
        // 不再让计划首步盲跑出 NODE_NOT_FOUND。dryRun 不经过本门（零副作用）。
        // Bind a new query-only scope to this execution, never a mutable mode on the shared driver.
        val queryDriver = if (intent.commandType in setOf(502, 503, 505, 506, 507, 508, 511))
            (driver as? QueryWindowDriverFactory)?.openQueryWindowDriver() else null
        // 2026-11-24：506（左上抽屉导航）同样 opt-in 导航沉降——抽屉展开动画期间窗口清单在
        // 变，守卫的双读观测会抛 WINDOW_CONTEXT_CHANGED 且黏性毒化整发（真机 2/5 发实证）。
        // 2026-11-29/30 真机：502/507（底部「通讯录」Tab 切换）同样在切换动画期被守卫拒（201099：502 三发两败、507 两连拒，
        // 证据 local-private/evidence/2026-11-29/device-acceptance/probe-rest*）——与 503/506 一并 opt-in。
        // 独立审计更正：此前「502 不开、真机可过」的说法不成立——阻塞点只是测试把睡眠计数写死，不是协议不变量。
        // 2026-12-02 真机（产品变体并装、回环 TLS）：511 点工作台「日程」进入 CalendarActivity 是整页 Activity 切换，
        // 守卫在切换动画期双读观测抛 WINDOW_CONTEXT_CHANGED 黏性毒化整发（201099，证据
        // local-private/evidence/2026-12-02/511-calendar/product-e2e/run5）——同样 opt-in 导航沉降。
        if (plan.commandType == cn.worktool.open.core.protocol.MessageTypes.GET_MY_INFO ||
            plan.commandType == cn.worktool.open.core.protocol.MessageTypes.GET_CORP_LIST ||
            plan.commandType == cn.worktool.open.core.protocol.MessageTypes.GET_FRIEND_INFO ||
            plan.commandType == cn.worktool.open.core.protocol.MessageTypes.GET_ALL_FRIEND_INFO ||
            plan.commandType == cn.worktool.open.feature.executor.intent.ExtendedCommandTypes.GET_MEETING_INFO) {
            queryDriver?.prepareProfileNavigation()
        }
        if (plan.commandType == cn.worktool.open.feature.executor.intent.ExtendedCommandTypes.GET_MEETING_INFO) {
            // 2026-12-02 真机：日期格点击后头部/当日列表刷新超过默认 750ms，守卫双读夹在刷新中间即黏性拒整发——按执行放宽落定。
            queryDriver?.prepareNavigationSettle(QueryWindowGuard.CALENDAR_NAVIGATION_SETTLE_MS)
        }
        if (intent.commandType == cn.worktool.open.core.protocol.MessageTypes.GET_ALL_GROUP_INFO) {
            queryDriver?.prepareMinimumActionSpacing()
        }
        queryDriver?.bindExecutionValidity(executionValid)
        val executionDriver = queryDriver ?: driver
        val validBeforeForeground = executionValid()
        if (!validBeforeForeground || !executionDriver.ensureTargetForeground()) {
            queryDriver?.close()
            return report(
                ExecutionStatus.FAILED,
                ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED,
                if (!validBeforeForeground && queryDriver != null) "Query active window or node is no longer trusted [query_window_v1:EXECUTION_INVALID]" else executionDriver.lastTargetForegroundFailure ?: "企微前台不可得（自动拉起已禁用，请手动将企微切到前台；无障碍未连接或企微未安装亦报此门）",
                "ensure-target-foreground",
                plan,
                emptyList(),
            )
        }

        val executed = ArrayList<StepRecord>(plan.steps.size)
        val outcomeReport: ExecutionReport = try {
            runSteps(plan, executed, executionDriver, cellLease, ::report)
        } finally {
            // 计划级清理钩子（W-M6 B3-237 收口）：成功/失败/暂停/步骤异常**全部**
            // 终态路径后执行——对齐上游「异常即释放互斥」语义；幂等性归执行器
            // （AtomicSingleFlightGuard.release 幂等）。
            queryDriver?.close()
            plan.cleanup?.invoke()
        }
        // 跑完后归位（2026-11-29）：只在计划**成功**后执行——失败/被打断/暂停时设备状态不确定（或用户已接管），
        // 不再导航，交给下一条指令的首页确认兜底。查询守卫作用域已关闭，这里用原生驱动；异常不上抛。
        if (outcomeReport.status == ExecutionStatus.SUCCEEDED) {
            plan.afterRun?.let { hook -> runCatching { hook(driver) } }
        }
        return outcomeReport
        } finally {
            // Also close ownership on foreground/pause/cleanup exceptions without changing them.
            plan.batchCellCollector?.let { it.safely { it.seal(cellLease) } }
        }
    }

    /** 步骤循环（含 FR-52 步间断点与首错即停；报告经 [report] 闭包装配）。 */
    private fun runSteps(
        plan: ExecutionPlan,
        executed: ArrayList<StepRecord>,
        executionDriver: UiDriver,
        cellLease: cn.worktool.open.feature.executor.diagnostic.BatchCellCollector.Lease?,
        report: (
            status: ExecutionStatus, errorCode: Int, reason: String?, errorStepId: String?,
            plan: ExecutionPlan?, executed: List<StepRecord>, pausedSource: String?,
        ) -> ExecutionReport,
    ): ExecutionReport {
        for ((index, step) in plan.steps.withIndex()) {
            // FR-52 安全断点：步边界重查暂停门（进行中序列执行至安全断点停止）。
            if (pauseManager.isPaused()) {
                return report(
                    ExecutionStatus.PAUSED,
                    ExecutorErrorCodes.PAUSED_BY_USER_TAKEOVER,
                    "用户接管：于安全断点（步骤 ${step.id} 前）停止",
                    null,
                    plan,
                    executed,
                    pauseManager.pauseSource(),
                )
            }
            val outcome = try {
                if (!executionValid()) {
                    if (executionDriver is QueryWindowGuard) throw QueryWindowRejected(QueryWindowRejection.EXECUTION_INVALID)
                    error("Execution scope invalidated")
                }
                // 尽力而为步不做窗口守卫复核（见 PlanStep.bestEffort）：其动作（Back/点击）本就会
                // 改变窗口，步后复核在切换动画期必抛，而命令结果并不依赖本步。
                if (!step.bestEffort) (executionDriver as? QueryWindowGuard)?.verifyWindow()
                (if (plan.batchCellCollector != null)
                    plan.batchCellCollector.inScope(cellLease) { step.action(executionDriver) }
                else step.action(executionDriver)).also {
                    if (!executionValid()) {
                        if (executionDriver is QueryWindowGuard) throw QueryWindowRejected(QueryWindowRejection.EXECUTION_INVALID)
                        error("Execution scope invalidated")
                    }
                    if (!step.bestEffort) (executionDriver as? QueryWindowGuard)?.verifyWindow()
                }
            } catch (t: Throwable) {
                StepOutcome.Failure(
                    ExecutorErrorCodes.STEP_ERROR,
                    (executionDriver as? QueryWindowGuard)?.rejectionDiagnostic?.let { "QueryWindowRejected: $it" }
                        ?: if (t is QueryWindowRejected) "QueryWindowRejected: Query active window or node is no longer trusted [query_window_v1:${t.reason.name}]"
                        else "步骤 ${step.id} 异常：${t::class.simpleName}: ${t.message}",
                )
            }
            when (outcome) {
                is StepOutcome.Paused -> return report(
                    ExecutionStatus.PAUSED, ExecutorErrorCodes.PAUSED_BY_USER_TAKEOVER,
                    outcome.reason, step.id, plan, executed, outcome.source ?: pauseManager.pauseSource(),
                )
                is StepOutcome.Success ->
                    executed += StepRecord(step.id, step.description, index, true, null, null)

                is StepOutcome.Failure -> {
                    executed += StepRecord(
                        step.id, step.description, index,
                        succeeded = false,
                        errorCode = outcome.errorCode,
                        errorReason = outcome.reason,
                    )
                    return report(
                        ExecutionStatus.FAILED,
                        outcome.errorCode,
                        outcome.reason,
                        step.id,
                        plan,
                        executed,
                        null,
                    )
                }
            }
        }
        return report(ExecutionStatus.SUCCEEDED, 0, null, null, plan, executed, null)
    }

    private fun unsupportedDryRun(intent: CommandIntent): DryRunReport = DryRunReport(
        commandType = intent.commandType,
        // 未登记指令按 L2 fail-closed 展示（docs/01 FR-53 裁决②；CR 收口 C4）
        riskLevel = RiskLevel.L2,
        target = "",
        paramsSummary = "",
        plannedSteps = listOf(
            "<不可执行：指令 ${intent.commandType} 未注册执行器>",
        ),
    )

    private fun planToDryRunReport(
        executor: CommandExecutor,
        intent: CommandIntent,
    ): DryRunReport {
        val plan = executor.buildPlan(intent)
        return DryRunReport(
            commandType = plan.commandType,
            riskLevel = plan.riskLevel,
            target = plan.target,
            paramsSummary = plan.paramsSummary,
            plannedSteps = plan.steps.map { "${it.id}: ${it.description}" },
        )
    }
}
