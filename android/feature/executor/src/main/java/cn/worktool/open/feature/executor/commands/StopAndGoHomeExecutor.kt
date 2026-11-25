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
                    // 2026-11-25 真机实证:BACK 后页面切换动画期间,窗口守卫的单次双读观测会抛
                    // QueryWindowRejected(WINDOW_CONTEXT_CHANGED 等)——是瞬态观测失败,不是导航中断;
                    // 此前落入 Throwable 分支 → Paused 无终态回执(「navigation could not be verified」)。
                    // 现有界重试(≤3 次,间隔 pollMs),超限才按导航中断处理。
                    var rejects = 0
                    while (true) {
                    checkpoint()
                    val factory = driver as? QueryWindowDriverFactory ?: throw InterruptedNavigation()
                    val window = factory.openQueryWindowDriver()
                    try {
                        checkpoint()
                        // 2026-11-25 审计修正:到家证据=顶栏标题 o6j「消息」唯一 + 会话列表容器 db5 存在
                        //（真机 uitree-true-closed-home-1125.xml:关闭态 o6j=1/db5=1;抽屉打开态 o6j=0——
                        // 抽屉盖在首页上时底栏「消息/通讯录」标签文本仍在树中,纯文本标记会把抽屉打开态
                        // 误判到家,与 503 归位步/505 前置不一致)。夹具首页无 id 时回退文本标记。
                        val home = if (homeEvidence) {
                            val r = window.currentRoot()
                            val titles = rules.findAll(r, WeworkSelectorIds.CHAT_TITLE)
                            if (titles.isNotEmpty() || rules.find(r, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER) != null) {
                                titles.size == 1 && titles.single().text == "消息" &&
                                    rules.find(r, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER) != null
                            } else {
                                rules.findByText(r, "消息") != null && rules.findByText(r, "通讯录") != null
                            }
                        } else false
                        window.verifyWindow()
                        checkpoint()
                        return home
                    } catch (e: QueryWindowRejected) {
                        if (++rejects > 3) throw InterruptedNavigation()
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
