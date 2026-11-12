/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * G5 主内容根确定性选取（root 选取缺陷修复，2026-11-12）。
 *
 * 现场诊断（507 live 两连败同因）：本机 WeCom 5.0.13(84802) 的**企微 AI 助手常驻
 * 悬浮窗**（tap 实证 = AiAssistant activity，独立 application window 常驻 layer 之上）
 * 占据 rootInActiveWindow 槽位 → QueryWindowGuard 的 observe 返回浮窗树（~89 节点、
 * 无 ibe 底栏）→ 执行器导航「底栏容器或标签未命中」。
 *
 * 选取规则（纯函数、确定性、内容锚定；仅当 QueryWindowGuard 已验证窗口清单且
 * active root 缺少主界面锚 [WeworkSelectorIds.BOTTOM_TAB_BAR] 时参与）：
 * 1. active root 含主界面锚 → 原样返回（单窗世界零变化）；
 * 2. 否则在 **TARGET 属主的 application 窗口**内优先取「根含主界面锚」者；
 * 3. 否则取「节点数（有界计数）最大且根面积=最大观测根面积（≈全屏者；相对
 *    判据、无硬编码坐标——半屏 Panel/小浮层自然出局，不与 active 争抢）」者；
 * 4. 平手以 windowId 升序破平（稳定确定）；
 * 5. 无合格候选 → 保持 active root（行为与修复前一致）。
 *
 * 边界纪律（如实登记）：**这不是放宽窗口归属门**——UNKNOWN 属主窗口绝不入候选、
 * 既有的窗口清单枚举/归属校验代码路径零改动；本选取只在「多个 TARGET 属主
 * application 窗并存」时消除辅助浮层对主内容导航的饿死。摘要为纯元数据
 * （ordinal/owner/bounds 桶/节点计数），不含窗口标题、文本或包名明文。
 */
internal object MainRootSelection {

    /** 有界节点计数上限（区分小浮层与主内容足够；超限记为上限值）。 */
    const val NODE_COUNT_BUDGET = 600

    /** 摘要中逐窗条目上限（防巨窗清单撑爆失败信息）。 */
    const val SUMMARY_CANDIDATE_LIMIT = 8

    /** 候选窗口事实（适配层供给；owner 仅 TARGET/UNKNOWN 二值，与清单词汇一致）。 */
    data class Candidate(
        val ordinal: Int,
        val root: UiNode?,
        val windowId: Int,
        val application: Boolean,
        val targetOwner: Boolean,
    )

    /** 选取结果：root/windowId 为最终观察面；changedRoot=false 表示保持 active（零变化）。 */
    data class Choice(
        val root: UiNode,
        val windowId: Int,
        val changedRoot: Boolean,
        val summary: String?,
    )

    fun select(
        active: UiNode,
        activeWindowId: Int,
        candidates: List<Candidate>,
        rules: WeworkScreenRules = WeworkScreenRules(),
    ): Choice {
        val eligible = candidates.filter { it.application && it.targetOwner && it.root != null }
        if (containsMainAnchor(active, rules)) {
            // Main page already observed: zero change, no annotation.
            return Choice(active, activeWindowId, changedRoot = false, summary = null)
        }
        fun summary(pick: Candidate?, keptActive: Boolean): String {
            val maxArea = candidates.mapNotNull { rootArea(it.root) }.maxOrNull() ?: 0
            val entries = candidates.take(SUMMARY_CANDIDATE_LIMIT).joinToString("|") { c ->
                val area = rootArea(c.root)
                "ord${c.ordinal}:owner=${if (c.targetOwner) "TARGET" else "UNKNOWN"},app=${c.application}," +
                    "area=${if (area == maxArea && maxArea > 0) "full" else "part"}," +
                    "nodes=${boundedNodeCount(c.root)}"
            }
            return "main_root_selection_v1:windows=${candidates.size};" +
                "application=${candidates.count { it.application }};" +
                "targetOwner=${candidates.count { it.targetOwner }};" +
                "anchorHits=${eligible.count { containsMainAnchor(it.root!!, rules) }};" +
                "activeHasAnchor=false;kept=${if (keptActive) "active" else "selected"};" +
                "selectedWindowId=${pick?.windowId ?: activeWindowId};candidates=$entries"
        }
        val anchorHits = eligible.filter { containsMainAnchor(it.root!!, rules) }
        val pick = anchorHits.maxWithOrNull(comparator()) ?: run {
            // 面积资格 = 等于最大观测根面积（≈全屏者；半屏 Panel/小浮层自然出局，
            // 不与 active 争抢——单窗/panel 世界零变化）。
            val maxArea = eligible.maxOfOrNull { rootArea(it.root) } ?: 0
            val nearFullscreen = eligible.filter { rootArea(it.root) == maxArea && maxArea > 0 }
            nearFullscreen.maxWithOrNull(comparator())
        }
        return when {
            pick == null -> Choice(active, activeWindowId, changedRoot = false,
                summary = if (eligible.size > 1) summary(null, keptActive = true) else null)
            pick.root === active -> Choice(active, activeWindowId, changedRoot = false,
                summary = if (eligible.size > 1) summary(pick, keptActive = true) else null)
            else -> Choice(pick.root!!, pick.windowId, changedRoot = true, summary(pick, keptActive = false))
        }
    }

    /** 确定性排序（升序构造，配 maxWithOrNull 取最优）：节点数（有界）大者胜 →
     *  根面积大者胜 → windowId 小者破平（与清单顺序无关）。 */
    private fun comparator(): Comparator<Candidate> = compareBy<Candidate> { boundedNodeCount(it.root) }
        .thenBy { rootArea(it.root) }
        .thenByDescending { it.windowId }

    private fun containsMainAnchor(root: UiNode, rules: WeworkScreenRules): Boolean = try {
        rules.find(root, WeworkSelectorIds.BOTTOM_TAB_BAR) != null
    } catch (_: Throwable) {
        false
    }

    private fun rootArea(root: UiNode?): Long {
        val bounds = root?.bounds ?: return 0
        if (bounds.isEmpty) return 0
        return bounds.width.toLong() * bounds.height.toLong()
    }

    /** 有界节点计数（广度优先；超限即止，计值=上限——同树恒同值，保持确定性）。 */
    private fun boundedNodeCount(root: UiNode?): Int {
        if (root == null) return 0
        var count = 0
        val pending = ArrayDeque<UiNode>()
        pending.add(root)
        while (pending.isNotEmpty() && count < NODE_COUNT_BUDGET) {
            val node = pending.removeFirst()
            count += 1
            val children = node.childCount
            if (children in 0..256) {
                for (index in 0 until children) {
                    node.childAt(index)?.let { pending.add(it) }
                }
            }
        }
        return count
    }
}
