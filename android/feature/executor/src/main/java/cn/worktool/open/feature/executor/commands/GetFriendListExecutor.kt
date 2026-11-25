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
import cn.worktool.open.feature.executor.query.QueryResult
import cn.worktool.open.feature.executor.query.QueryResultSink
import cn.worktool.open.feature.executor.risk.RiskLevel
import cn.worktool.open.feature.executor.runtime.PaginatedListReader
import cn.worktool.open.feature.executor.runtime.QueryWindowGuard
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import kotlin.random.Random

/**
 * 指令 502 GET_FRIEND_INFO（FR-29 好友列表查询；docs/05 P0 首批行 501/502）：
 * 通讯录 Tab → 联系人列表分页读取至收敛 → 结构化结果经 [QueryResultSink] 输出。
 *
 * 当前实机范围为通讯录页已校准的企业人员行；功能入口虽复用名称 ID 也不得进入结果。
 * 不表示客户、外部联系人或全部好友；其他页面/版本须另行校准。保留同名行和跨页重叠的观察。
 * 空 [QueryResult.FriendList] 表示本次未读到名称，列表完整性仍未知。
 *
 * 只读指令 → 风险级 L0（FR-53 裁决③）。
 */
class GetFriendListExecutor(
    private val sink: QueryResultSink,
    private val rules: WeworkScreenRules = WeworkScreenRules(),
) : TypedCommandExecutor<CommandIntent.GetFriendList>() {

    override val commandType: Int get() = MessageTypes.GET_FRIEND_INFO

    override fun riskLevel(intent: CommandIntent): RiskLevel = RiskLevel.L0

    override fun buildTypedPlan(intent: CommandIntent.GetFriendList): ExecutionPlan {
        var backAccepted = false
        val reader = PaginatedListReader(
            rules = rules,
            containerSelector = WeworkSelectorIds.CONTACTS_LIST_CONTAINER,
            itemSelector = WeworkSelectorIds.CONTACT_LIST_ITEM,
            what = "联系人列表",
            preserveRepeatedNames = true,
            scopedItems = ContactsMemberScope::read,
            afterAcceptedScroll = ::waitBetweenActions,
        )
        return ExecutionPlan(
            commandType = commandType,
            riskLevel = riskLevel(intent),
            target = intent.targetDescription,
            queryStopDiagnostics = reader::stopDiagnostics,
            paramsSummary = "maxPages=${intent.maxPages}",
            steps = homeNavigationSteps { backAccepted = true } + listOf(
                PlanStep("pace-after-back", "Wait at least 800 ms before the contacts-tab click if Back ran") { driver ->
                    if (backAccepted) waitBetweenActions(driver) else StepOutcome.Success
                },
                openContactsTab(),
                PlanStep("pace-after-contacts-tab", "Wait at least 800 ms before list actions", action = ::waitBetweenActions),
            ) + reader.pageSteps(intent.maxPages, PAGE_STEP_PREFIX) + listOf(
                emitResultStep(reader),
            ),
        )
    }

    /**
     * One Back at most: acceptance is not completion and never permits another submission.
     * The configured tab is only a marker, not calibrated page identity. The existing guard
     * owns all observations/actions; it is not an atomic OS lock and exceptions must escape.
     */
    private fun homeNavigationSteps(onBackAccepted: () -> Unit): List<PlanStep> = listOf(
        PlanStep("return-home-once", "Observe the configured contacts-tab marker or submit one guarded Back") { driver ->
            // Existing non-Android callers retain their direct-tab behavior and gain no Back.
            if (driver !is QueryWindowGuard) return@PlanStep StepOutcome.Success
            val tabs = rules.bottomBarTabs(driver.currentRoot(), WeworkSelectorIds.CONTACTS_TAB)
            if (tabs.size > 1) return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED, "Configured contacts-tab marker is ambiguous; no Back submitted",
            )
            if (tabs.size == 1) return@PlanStep StepOutcome.Success
            if (!driver.goBack()) return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED, "Back was rejected; no retry",
            )
            onBackAccepted()
            StepOutcome.Success
        },
        PlanStep("await-contacts-tab", "Observe the configured contacts-tab marker with a fixed read-only wait budget") { driver ->
            if (driver !is QueryWindowGuard) return@PlanStep StepOutcome.Success
            // Fixed observations bound stalled clocks too. Waiting performs no navigation.
            // Manual pause is rechecked by the runner before the next contacts click step;
            // it may be reported only after this finite observation step completes.
            // If the wait itself fails, that failure retains the runner's existing precedence.
            repeat(MAX_CONTACTS_OBSERVATIONS) { index ->
                val tabs = rules.bottomBarTabs(driver.currentRoot(), WeworkSelectorIds.CONTACTS_TAB)
                if (tabs.size == 1) return@PlanStep StepOutcome.Success
                if (tabs.size > 1) return@PlanStep StepOutcome.Failure(
                    ExecutorErrorCodes.VERIFY_FAILED, "Configured contacts-tab marker is ambiguous; no further action",
                )
                if (index + 1 < MAX_CONTACTS_OBSERVATIONS) driver.sleep(CONTACTS_POLL_MS)
            }
            StepOutcome.Failure(ExecutorErrorCodes.STEP_TIMEOUT,
                "Configured contacts-tab marker not observed within the read-only wait budget; no second Back")
        },
    )

    /** 5.78 / WeCom 5.0.13: the label's second RelativeLayout ancestor owns CLICK.
     * Resolve before acting; never click the label and then retry an ancestor.
     * Keep the bounded same-column container inside the existing guarded window.
     */
    private fun openContactsTab() = PlanStep("open-contacts-tab", "Click the observed contacts tab control") { driver ->
        val matches = driver.currentRoot()?.let { rules.bottomBarTabs(it, WeworkSelectorIds.CONTACTS_TAB) }.orEmpty()
        if (matches.size != 1) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND, "Contacts tab marker missing or ambiguous; no click submitted")
        val label = matches.single()
        if (label.isClickable) return@PlanStep CommonSteps.clickOrReject(driver, label, "「通讯录」Tab")
        val anchor = label.bounds
        var candidate = label
        repeat(2) {
            val parent = candidate.parent ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED, "Contacts tab has no calibrated clickable ancestor")
            val box = parent.bounds
            if (parent.className != "android.widget.RelativeLayout" || box.isEmpty || anchor.isEmpty ||
                box.left != anchor.left || box.right != anchor.right ||
                box.top > anchor.top || box.bottom < anchor.bottom ||
                parent.isVisibleToUser != true || parent.isEnabled != true) {
                return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED,
                    "Contacts tab ancestor outside calibrated bounds; no click submitted")
            }
            if (parent.isClickable) return@PlanStep CommonSteps.clickOrReject(driver, parent, "「通讯录」Tab")
            candidate = parent
        }
        StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED,
            "Contacts tab has no clickable control within two ancestors; no click submitted")
    }

    private fun waitBetweenActions(driver: UiDriver): StepOutcome {
        driver.sleep(MIN_ACTION_INTERVAL_MS + Random.nextLong(ACTION_JITTER_MS + 1))
        return if (Thread.currentThread().isInterrupted) {
            StepOutcome.Failure(ExecutorErrorCodes.STEP_ERROR, "Contact-list action wait was interrupted")
        } else {
            StepOutcome.Success
        }
    }

    private fun emitResultStep(reader: PaginatedListReader): PlanStep = PlanStep(
        id = "emit-result",
        description = "输出结构化好友列表结果至查询结果端口",
    ) { _ ->
        sink.onQueryResult(commandType, QueryResult.FriendList(reader.collected.toList()))
        StepOutcome.Success
    }

    private companion object {
        // Same 5-second / 200-ms observation budget as the existing default StepTimeouts.
        const val MAX_CONTACTS_OBSERVATIONS = 26
        const val CONTACTS_POLL_MS = 200L
        const val MIN_ACTION_INTERVAL_MS = 800L
        const val ACTION_JITTER_MS = 50L
        const val PAGE_STEP_PREFIX = "collect-page"
    }
}
