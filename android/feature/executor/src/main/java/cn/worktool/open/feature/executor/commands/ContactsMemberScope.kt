package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode

/** 5.78, WeCom 5.0.13, 2026-11-09: l_8 mixes shortcuts and enterprise members.
 * Both use lqg/ic0/ich/hlo; only the observed member rows have the hlp sibling.
 * This is a bounded observed row shape, not a stable identity or all-friends claim.
 * Never exclude by display name: a person may be named like a shortcut.
 */
internal object ContactsMemberScope {
    fun includes(name: UiNode): Boolean {
        if (!name.matches("hlo", "android.widget.TextView")) return false
        val label = name.parent ?: return false
        val body = label.parent ?: return false
        val row = body.parent ?: return false
        val region = row.parent ?: return false
        if (!label.matches("ich", "android.widget.LinearLayout") ||
            !body.matches("ic0", "android.view.ViewGroup") ||
            !row.matches("lqg", "android.view.ViewGroup") ||
            region.viewIdResourceName != ID + "l_8") return false
        // Reject ambiguous/malformed rows; no first-child or name-based fallback.
        return label.children().count { it.matches("hlo", "android.widget.TextView") } == 1 &&
            body.children().count { it.matches("ich", "android.widget.LinearLayout") } == 1 &&
            body.children().count { it.matches("hlp", "android.widget.ImageView") } == 1 &&
            row.children().count { it.matches("ic0", "android.view.ViewGroup") } == 1
    }

    private fun UiNode.children() = (0 until childCount).mapNotNull(::childAt)
    private fun UiNode.matches(id: String, cls: String) = viewIdResourceName == ID + id && className == cls
    private const val ID = "com.tencent.wework:id/"
}
