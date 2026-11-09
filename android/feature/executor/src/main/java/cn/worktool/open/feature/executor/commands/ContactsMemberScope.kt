package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode

/** 5.78 / WeCom 5.0.13 important-only tree: member labels are direct row children.
 * The enterprise section, not hidden decorative nodes or display names, defines scope.
 * Missing section context fails closed (including an uncalibrated later page).
 */
internal object ContactsMemberScope {
    fun read(region: UiNode): List<UiNode>? {
        if (region.viewIdResourceName != ID + "l_8") return null
        val children = region.children()
        val headers = children.indices.filter { children[it].isHeader() }
        if (headers.size != 1) return null
        val names = mutableListOf<UiNode>()
        for (row in children.drop(headers.single() + 1)) {
            // Observed end of the enterprise member region; not proof of a final page.
            if (row.children().any { it.matches("mid1Txt", "android.widget.TextView") && it.text == "邀请同事" }) break
            if (!row.matches("lqg", "android.view.ViewGroup")) return null
            val labels = row.children().filter { it.matches("hlo", "android.widget.TextView") }
            if (labels.size != 1 || row.children().size != 1) return null
            names += labels.single()
        }
        return names
    }
    private fun UiNode.isHeader() = className == "android.widget.TextView" &&
        viewIdResourceName.isNullOrEmpty() && text == "企业通讯录" && !isClickable
    private fun UiNode.children() = (0 until childCount).mapNotNull(::childAt)
    private fun UiNode.matches(id: String, cls: String) = viewIdResourceName == ID + id && className == cls
    private const val ID = "com.tencent.wework:id/"
}
