/* Copyright 2026 WorkTool-Open contributors; Apache-2.0. */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.protocol.MessageTypes
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.SessionControlPort
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.*

/** 201 pauses business, then navigates only under its own revocable local capability. */
class StopAndGoHomeExecutor(
    private val session: SessionControlPort,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
    private val timeouts: StepTimeouts = StepTimeouts(),
) : TypedCommandExecutor<CommandIntent.StopAndGoHome>() {
    override val commandType: Int get() = MessageTypes.STOP_AND_GO_HOME
    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0
    private class InterruptedNavigation : RuntimeException()

    override fun buildTypedPlan(intent: CommandIntent.StopAndGoHome): ExecutionPlan {
        var progress: StopHomeProgress? = null
        return ExecutionPlan(commandType, RiskLevel.L0, intent.targetDescription,
            intent.reason?.let { "reason.length=${it.length}" } ?: "reason=absent",
            steps = listOf(PlanStep("stop-and-go-home", "Pause business, return to enterprise WeChat home, verify home") { driver ->
                progress = StopHomeProgress(false, 0, 0, false)
                val permit = try {
                    session.pauseForHomeNavigation(intent.reason ?: "cloud-201")
                } catch (_: Throwable) {
                    progress = progress!!.copy(pauseAcquisitionUnknown = true)
                    return@PlanStep StepOutcome.Paused("201 pause acquisition could not be verified")
                } ?: return@PlanStep StepOutcome.Paused("201 navigation permission refused")
                progress = progress!!.copy(pauseAcquired = true)
                fun checkpoint() {
                    if (Thread.currentThread().isInterrupted || !permit.isValid()) throw InterruptedNavigation()
                }
                // Reuse only the strict adapter's read capability, never currentRoot fallback.
                // Each observation is a new stage: a legitimate BACK can change application window ID.
                fun observeWindow(homeEvidence: Boolean): Boolean {
                    // 有界复测——只容忍「暂无前台窗口」(QueryWindowRejection.NO_FOREGROUND_WINDOW):
                    // 返回键之后的 Activity 切换动画期间, momentarily 没有任何前台窗口(真机 2026-11-25 实证:
                    // 201 单次观测即抛 → 被当未知异常 → Paused 无终态回执)。复测期间只读、零动作(不按返回、不点击)。
                    // 其余拒绝——外来应用在前台(ACTIVE_PACKAGE_MISMATCH)、观测不可得(OBSERVATION_UNAVAILABLE)、
                    // 窗口内容变化(WINDOW_CONTEXT_CHANGED)等——一律立即按导航中断处理,不复测不等待:
                    // 既有契约「lost ownership is held, not retried」(StopHome* 产品单测)原样保留。
                    // 注:11-25 上午的版本对所有拒绝都复测并等待,破坏了「失去所有权后不再睡眠」的断言,已收窄。
                    var rejects = 0
                    while (true) {
                    checkpoint()
                    val factory = driver as? QueryWindowDriverFactory ?: throw InterruptedNavigation()
                    val window = factory.openQueryWindowDriver()
                    try {
                        checkpoint()
                        // 到家证据（两级，2026-11-25 定稿）：
                        // ①树里有 5.0.13 校准 ID（标题 o6j / 列表容器 db5 任一）→ 严格判据：o6j「消息」唯一且 db5 在场。
                        //   真机样本：关闭态(207 节点) o6j=1/db5=1；抽屉打开态(99 节点) o6j=0/db5=1——o6j 才是区分开关两态的标记，
                        //   「我的名片」等抽屉节点在关闭态仍常驻树中不可用作判据。
                        // ②树里没有这些 ID（其它企微版本/合成夹具）→ 沿用原始判据「底栏通讯录 Tab 在场」。
                        //   （11-25 曾把兜底改成「消息+通讯录」双文本，产品变体单测 StopHome* 9 例回归，见 a2e2c77 后续修正。）
                        val home = if (homeEvidence) {
                            val r = window.currentRoot()
                            val titles = rules.findAll(r, WeworkSelectorIds.CHAT_TITLE)
                            if (titles.isNotEmpty() || rules.find(r, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER) != null) {
                                titles.size == 1 && titles.single().text == "消息" &&
                                    rules.find(r, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER) != null
                            } else {
                                rules.bottomBarTab(r, WeworkSelectorIds.CONTACTS_TAB) != null
                            }
                        } else false
                        window.verifyWindow()
                        checkpoint()
                        return home
                    } catch (e: QueryWindowRejected) {
                        if (e.reason != QueryWindowRejection.NO_FOREGROUND_WINDOW || ++rejects > 3) {
                            throw InterruptedNavigation()
                        }
                        checkpoint()
                    } finally {
                        window.close()
                    }
                    driver.sleep(timeouts.pollMs)
                    }
                }
                fun atHome(): Boolean = observeWindow(homeEvidence = true)
                fun ownedWindow() { observeWindow(homeEvidence = false) }
                try {
                    checkpoint()
                    var home = atHome()
                    while (!home && progress!!.backAttempts < 8) {
                        ownedWindow()
                        checkpoint()
                        // Observation is not an atomic OS binding: check-to-BACK still races.
                        // Once submitted, a BACK cannot be recalled; preserve the attempted effect.
                        progress = progress!!.copy(backAttempts = progress!!.backAttempts + 1)
                        val accepted = driver.goBack()
                        if (accepted) progress = progress!!.copy(backsAccepted = progress!!.backsAccepted + 1)
                        checkpoint()
                        ownedWindow() // Verify even rejected BACK; lost ownership is held, not retried.
                        if (!accepted) break
                        home = atHome()
                    }
                    if (!home) home = atHome()
                    if (!home) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "Home not reached after bounded navigation")
                    val deadline = driver.nowMillis() + timeouts.awaitNodeMs
                    while (!atHome()) {
                        checkpoint()
                        if (driver.nowMillis() >= deadline) return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.STEP_TIMEOUT, "Home verification timed out")
                        ownedWindow()
                        driver.sleep(timeouts.pollMs)
                        checkpoint()
                        ownedWindow()
                    }
                    checkpoint()
                    if (!atHome()) throw InterruptedNavigation()
                    checkpoint()
                    progress = progress!!.copy(homeVerified = true)
                    StepOutcome.Success
                } catch (_: InterruptedNavigation) {
                    StepOutcome.Paused("201 navigation interrupted; no automatic replay")
                } catch (_: Throwable) {
                    // An attempted BACK with no verified home has an unresolved effect, not a retryable failure.
                    StepOutcome.Paused("201 navigation could not be verified; manual reconciliation required")
                } finally {
                    try { permit.close() } catch (_: Throwable) {
                        // Preserve an existing interruption/error. Cleanup failure cannot turn it into success.
                        if (progress?.homeVerified == true) return@PlanStep StepOutcome.Paused("201 navigation permit cleanup failed")
                    }
                }
            }), stopHomeProgress = { progress })
    }
}
