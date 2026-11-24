package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * Conservative 506 scope guard, not a calibrated WeCom version contract.
 * Only a direct title/list section is accepted. Never expand to ancestors or the screen root.
 * Static legacy observations motivate the title and framework classes, not resource IDs.
 * Unknown visibility remains usable for older UiNode implementations; explicit hidden subtrees
 * are excluded. UiNode observations are not an atomic screen snapshot or account identity.
 */
internal object CorpListScope {
    private const val TITLE = "我的企业"
    private val listClasses = setOf("androidx.recyclerview.widget.RecyclerView",
        "android.support.v7.widget.RecyclerView", "android.widget.ListView")

    fun read(root: UiNode, rules: WeworkScreenRules): List<String>? {
        val tree = snapshot(root, null, intArrayOf(0), 0) ?: return null
        // 5.0.13(84802) 实测抽屉（2026-11-24 真机校准，WeworkScreenRules 注释）：
        // 无「我的企业」标题——企业区 = 容器 d88 > 行 dfi > 企业名 ick（+勾选 ImageView，无文本）。
        // 仍守保守边界：容器须唯一且非根；每行恰一个企业名且行内无其它文本/desc 节点；
        // 任一不满足即拒绝（不输出空、不混入页眉当前企业名 deq）。
        // findAll 经快照拓扑遍历，返回的即 RegionNode 实例（与下方 nodes 身份比较同一前提）。
        val containers = rules.findAll(tree, WeworkSelectorIds.CORP_LIST_CONTAINER).filterIsInstance<RegionNode>()
        if (containers.size > 1) return null
        if (containers.size == 1) {
            val container = containers.single()
            if (container === tree) return null
            if (container.flatten().any { it.className == "android.widget.ProgressBar" }) return null
            val children = (0 until container.childCount).mapNotNull { container.childAt(it) as? RegionNode }
            // 行 = 含企业名的直接子节点；其余子节点（实测：勾选标记容器 mmu，仅 ImageView）必须无文本/desc。
            val rows = children.filter { rules.findAll(it, WeworkSelectorIds.CORP_LIST_ITEM).isNotEmpty() }
            if (rows.isEmpty()) return null
            if (children.filter { it !in rows }.any { c -> c.flatten().any { !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank() } }) return null
            val names = mutableListOf<String>()
            for (row in rows) {
                val items = rules.findAll(row, WeworkSelectorIds.CORP_LIST_ITEM).filterIsInstance<RegionNode>()
                if (items.size != 1 || items.single().text.isNullOrBlank()) return null
                val item = items.single()
                if (row.flatten().any { it !== item && (!it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank()) }) return null
                names += item.text!!.trim()
            }
            return names.distinct()
        }
        // 旧结构（标题「我的企业」+ RecyclerView/ListView）路径保留为兼容分支。
        val titles = tree.flatten().filter { it.text == TITLE }
        if (titles.size != 1) return null
        val title = titles.single()
        val section = title.parent as? RegionNode ?: return null
        if (section === tree) return null
        val nodes = section.flatten()
        if (nodes.any { it.className == "android.widget.ProgressBar" }) return null
        val candidates = nodes.filter { it.className in listClasses }
        if (candidates.size != 1) return null
        val container = candidates.single()
        if (container.parent !== section) return null
        val inList = container.flatten().toSet()
        // A header plus an unrelated side panel is not evidence of a corporation section.
        if (nodes.any { it !== title && it !in inList && (!it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank()) }) return null
        // Re-wrap at the selected list to cut selector CHILD/SIBLING chains at its boundary.
        val bounded = snapshot(container, null, intArrayOf(0), 0) ?: return null
        val items = rules.findAll(bounded, WeworkSelectorIds.CORP_LIST_ITEM)
        if (items.any { it.text.isNullOrBlank() }) return null
        val names = items.mapNotNull { it.text?.trim() }.filter { it.isNotEmpty() }
        // Unknown content/error rows must not be emitted as empty or silently mixed with names.
        if (bounded.flatten().any { it !in items && (!it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank()) }) return null
        return names
    }

    // Cache the observed child topology so a sibling chain cannot re-open an outside parent.
    // Missing children/depth/budget exhaustion are failed observations, never empty success.
    private fun snapshot(node: UiNode, parent: RegionNode?, budget: IntArray, depth: Int): RegionNode? {
        if (depth > 64 || ++budget[0] > 4096 || node.isVisibleToUser == false) return null
        val result = RegionNode(node, parent)
        for (i in 0 until node.childCount) {
            val child = node.childAt(i) ?: return null
            if (child.isVisibleToUser == false) continue
            result.children += snapshot(child, result, budget, depth + 1) ?: return null
        }
        return result
    }

    private class RegionNode(private val node: UiNode, override val parent: UiNode?) : UiNode by node {
        val children = mutableListOf<RegionNode>()
        override val childCount: Int get() = children.size
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        fun flatten(): List<RegionNode> = listOf(this) + children.flatMap { it.flatten() }
    }
}
