/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome

/**
 * 分页列表读取器（502/507/508/511 共用）。采集与滚动限定在同一次根观察中的唯一容器。
 *
 * 名称聚合方式只决定输出内容。重复显示名页仍可继续滚动。
 * 停止信号分别建模（均非完整性证明，真实末页需独立页面级证据）：
 * 空区域（可能仍在加载）、滚动未被接纳（边界信号）、无滚动进展（滚动被接纳但
 * 页面观察与上一页一致）、重复页（页面观察与非连续先前页一致）、页数护栏用尽。
 *
 * 每页一步（`<stepPrefix>-N`）：FR-52 暂停门在页边界重查，每步至多一次滚动。
 * 接受滚动后只做一次有界节拍等待，不重试动作、不以等待证明页面已切换。
 * 停止后的后续页空过；预算用尽仍由校验步骤失败，不外发部分结果。
 * 无进展/重复页是诚实的有限停止信号：保留已观察名单并以该停止原因标记 partial。
 */
internal class PaginatedListReader(
    private val rules: WeworkScreenRules,
    private val containerSelector: String,
    private val itemSelector: String,
    private val what: String,
    preserveRepeatedNames: Boolean = false,
    private val scopedItems: ((UiNode) -> List<UiNode>?)? = null,
    private val afterAcceptedScroll: (UiDriver) -> StepOutcome = { driver ->
        driver.sleep(200L)
        StepOutcome.Success
    },
) {

    private val names: MutableCollection<String> = if (preserveRepeatedNames) mutableListOf() else linkedSetOf()

    /** 已观察到的显示名，按读取顺序排列。 */
    val collected: Collection<String> get() = names

    /** 是否命中既有停止条件（空区域 / 滚动被拒 / 无进展 / 重复页），不是完整性证明。 */
    var converged = false
        private set

    private var stopReason = QueryStopReason.NOT_REACHED
    private var observedPages = 0

    /** 已观察页的内容签名（观察文本序列）；只用于停止信号分类，不是稳定身份。 */
    private val seenPageSignatures = mutableSetOf<String>()
    private var lastPageSignature: String? = null

    fun stopDiagnostics(): QueryStopDiagnostics = QueryStopDiagnostics(stopReason, observedPages)

    /** Read only within the declared region, including its root if configured to match. */
    private fun readContainer(container: UiNode): StepOutcome {
        // Selector chains can follow siblings through parent. Cut the region's parent edge,
        // while keeping child/sibling chains inside the region. Never expose wrappers to actions.
        val region = RegionNode(container)
        val items = if (scopedItems != null) scopedItems.invoke(region)
            ?: return StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED,
                "Contact section or row shape is uncalibrated; no result emitted")
            else rules.findAll(region, itemSelector)
        val texts = items.mapNotNull { it.text?.trim() }.filter { it.isNotEmpty() }
        names.addAll(texts)
        // Preserve the existing empty-region behavior, but never stop on display-name dedup.
        observedPages += 1
        if (texts.isEmpty()) {
            converged = true
            stopReason = QueryStopReason.EMPTY_REGION
            return StepOutcome.Success
        }
        // 停止信号分类：滚动被接纳后的同签名页=无滚动进展；非连续重复签名=重复页。
        val signature = pageSignature(texts)
        val previous = lastPageSignature
        if (previous != null && signature == previous) {
            converged = true
            stopReason = QueryStopReason.NO_SCROLL_PROGRESS
            return StepOutcome.Success
        }
        if (signature in seenPageSignatures) {
            converged = true
            stopReason = QueryStopReason.REPEATED_PAGE
            return StepOutcome.Success
        }
        seenPageSignatures.add(signature)
        lastPageSignature = signature
        return StepOutcome.Success
    }

    /** 观察文本序列的内容签名；同名行序敏感，非稳定身份，仅用于进展/重复分类。 */
    private fun pageSignature(texts: List<String>): String = buildString {
        append(texts.size)
        texts.forEach { append('\u0000').append(it) }
    }

    private class RegionNode(
        private val node: UiNode,
        override val parent: UiNode? = null,
    ) : UiNode by node {
        override fun childAt(index: Int): UiNode? =
            node.childAt(index)?.let { RegionNode(it, this) }
    }

    /** 铺 maxPages 个分页步骤 + 收敛校验步骤。 */
    fun pageSteps(maxPages: Int, stepPrefix: String): List<PlanStep> =
        (1..maxPages).map { index -> pageStep(index, stepPrefix) } + verifyStep(maxPages)

    private fun pageStep(index: Int, stepPrefix: String): PlanStep = PlanStep(
        id = "$stepPrefix-$index",
        description = "读取$what 第 $index 页（重复显示名不结束翻页，停止后续页空过）",
    ) { driver ->
        if (converged) return@PlanStep StepOutcome.Success // 已收敛：空过（幂等重读也可，但零成本直接空过）
        val root = driver.currentRoot()
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "$what 根节点不可得，不能判为空列表",
            )
        val containers = rules.findAll(root, containerSelector)
        if (containers.isEmpty()) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "$what 列表容器缺失，不能判为空列表",
        )
        // Do not merge lookalike regions by a weak value identity or choose the first match.
        if (containers.size != 1) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED,
            "$what 列表容器不唯一，拒绝混合采集",
        )
        val container = containers.single()
        val read = readContainer(container)
        if (read is StepOutcome.Failure) return@PlanStep read
        if (converged) return@PlanStep StepOutcome.Success
        if (!driver.scroll(container, ScrollDirection.FORWARD)) {
            // Preserve existing false-stop compatibility; refusal is not terminal UI evidence.
            converged = true
            stopReason = QueryStopReason.SCROLL_REJECTED
        } else {
            // One bounded pacing delay, not a settle/completeness test. The next page step
            // rechecks the pause gate before another action; no clock-dependent poll loop.
            return@PlanStep afterAcceptedScroll(driver)
        }
        StepOutcome.Success
    }

    private fun verifyStep(maxPages: Int): PlanStep = PlanStep(
        id = "verify-converged",
        description = "校验$what 已命中停止条件（护栏 maxPages=$maxPages）",
    ) { _ ->
        if (!converged) {
            stopReason = QueryStopReason.PAGE_BUDGET_EXHAUSTED
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED,
                "翻页未收敛（已达护栏上限 $maxPages 页，界面可能异常，已收集 ${collected.size} 项作废不外发）",
            )
        }
        StepOutcome.Success
    }
}
