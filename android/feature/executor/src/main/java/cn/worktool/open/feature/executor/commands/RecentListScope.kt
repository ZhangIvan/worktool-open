package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/** Visible names only, not a complete account list or conversation identities.
 * The message title and db5 list are supported by the historical session21 home structures.
 * Immediate structured delivery is not atomic with subsequent window verification.
 * Unknown versions, ambiguous/loading structures and unproven empty states refuse output.
 */
internal object RecentListScope {
    fun read(root: UiNode, rules: WeworkScreenRules): List<String>? {
        val tree = snapshot(root, null, intArrayOf(0), 0) ?: return null
        val nodes = tree.flatten().toSet()
        val titles = rules.findAll(tree, WeworkSelectorIds.CHAT_TITLE)
        if (titles.size != 1 || titles.single() !in nodes || titles.single().text != "消息") return null
        if (rules.bottomBarTab(tree, WeworkSelectorIds.MESSAGE_TAB) == null ||
            rules.bottomBarTab(tree, WeworkSelectorIds.CONTACTS_TAB) == null) return null
        val lists = rules.findAll(tree, WeworkSelectorIds.CONVERSATION_LIST_CONTAINER)
        if (lists.size != 1 || lists.single() !in nodes || lists.single() === tree) return null
        val bounded = snapshot(lists.single(), null, intArrayOf(0), 0) ?: return null
        val inner = bounded.flatten().toSet()
        if (inner.any { it.className == "android.widget.ProgressBar" }) return null
        val items = rules.findAll(bounded, WeworkSelectorIds.CONVERSATION_ITEM_NAME)
        if (items.isEmpty() || items.any { it !in inner || it === bounded || it.text.isNullOrBlank() }) return null
        return items.map { it.text!!.trim() }.distinct()
    }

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
        override val childCount get() = children.size
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        fun flatten(): List<RegionNode> = listOf(this) + children.flatMap { it.flatten() }
    }
}
