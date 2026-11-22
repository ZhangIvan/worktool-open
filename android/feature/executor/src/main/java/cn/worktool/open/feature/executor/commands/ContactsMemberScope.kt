package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode

/** 5.78 / WeCom 5.0.13 important-only tree: member labels are direct row children.
 * The enterprise section, not hidden decorative nodes or display names, defines scope.
 * Missing section context fails closed (including an uncalibrated later page).
 */
internal object ContactsMemberScope {
    fun read(region: UiNode): List<UiNode>? {
        if (region.viewIdResourceName != ID + "l_8") return null
        val children = region.children() ?: return null
        val headers = children.indices.filter { children[it].isHeader() }
        if (headers.size != 1) return null
        val names = mutableListOf<UiNode>()
        for (row in children.drop(headers.single() + 1)) {
            val rowChildren = row.children() ?: return null
            // Observed end of the enterprise member region; not proof of a final page.
            if (rowChildren.any { it.matches("mid1Txt", "android.widget.TextView") && it.text == "邀请同事" }) break
            if (!row.matches("lqg", "android.view.ViewGroup")) return null
            // 行形状两契约(均要求名字锚 hlo 恰好一个):
            // A) 紧凑行(历史):lqg 直接单孩子即 hlo TextView。
            // B) 富行(WeCom 5.0.13(84802) 通讯录首屏实证 2026-11-20,证据 session21
            //    uitree-contacts.xml:lqg[kh5 头像, ic0>ich>hlo 名字, hlp 箭头, lkv 角标])——
            //    名字锚在行子树内(深度≤3),结构件只允许 kh5/ic0/ich/hlp/lkv 族。
            val labels = rowChildren.filter { it.matches("hlo", "android.widget.TextView") }
            if (labels.size == 1 && rowChildren.size == 1) {
                names += labels.single()
                continue
            }
            // 富行:名字锚在行子树内(深度≤3)。子树内声明却不可读的孩子 = 证据不完整,
            // 整体拒收(与既有 unreadable 语义一致,不静默丢弃)。
            val subtree = row.findInSubtree("hlo", "android.widget.TextView", maxDepth = 3) ?: return null
            if (subtree.size != 1) return null
            if (rowChildren.any { !it.isKnownRowStructuralChild() }) return null
            names += subtree.single()
        }
        return names
    }

    /** 富行结构件白名单(kh5 头像 / ic0 内容容器 / hlp 箭头 / lkv 角标);hlo 经子树路径收集。 */
    private fun UiNode.isKnownRowStructuralChild(): Boolean =
        className in setOf(
            "android.widget.ImageView", // kh5 / hlp / lkv 图形件
            "android.view.ViewGroup",   // ic0 / lkv 容器件
            "android.widget.LinearLayout", // ich 文本行容器
        ) || matches("hlo", "android.widget.TextView")

    /** 深度受限的子树锚收集;声明却不可读的孩子=证据不完整返回 null;锚数≠1 由调用方拒收。 */
    private fun UiNode.findInSubtree(id: String, cls: String, maxDepth: Int): List<UiNode>? {
        val hits = mutableListOf<UiNode>()
        fun walk(node: UiNode, depth: Int): Boolean {
            if (node.matches(id, cls)) {
                hits += node
                return true
            }
            if (depth >= maxDepth) return true
            val count = node.childCount
            if (count < 0) return true
            for (index in 0 until count) {
                val child = node.childAt(index) ?: return false
                if (!walk(child, depth + 1)) return false
            }
            return true
        }
        return if (walk(this, 0)) hits else null
    }
    private fun UiNode.isHeader() = className == "android.widget.TextView" &&
        viewIdResourceName.isNullOrEmpty() && text == "企业通讯录" && !isClickable
    private fun UiNode.children(): List<UiNode>? {
        val count = childCount
        if (count < 0) return null
        val nodes = mutableListOf<UiNode>()
        for (index in 0 until count) {
            // A declared but unreadable child is incomplete evidence, never an absent member.
            nodes += childAt(index) ?: return null
        }
        return nodes
    }
    private fun UiNode.matches(id: String, cls: String) = viewIdResourceName == ID + id && className == cls
    private const val ID = "com.tencent.wework:id/"
}
