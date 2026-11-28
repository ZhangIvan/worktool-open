/*
 * Copyright 2026-11-28 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app.lab

import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import java.io.File

/** 把 lab 结构探针输出（深度|类名|资源ID|边界|子节点数|…|文本长度）还原成节点树；文本按长度合成（探针不含文本）。 */
internal class ProbeNode(
    override val className: String,
    override val viewIdResourceName: String?,
    override var text: String?,
    bounds: List<Int>,
    val children: MutableList<ProbeNode> = mutableListOf(),
) : UiNode {
    override val packageName = "com.tencent.wework"
    override val windowId: Int = 7
    override val contentDescription: String? = null
    override val isClickable = false
    override val isScrollable = false
    override val isEditable = false
    override val childCount get() = children.size
    override val bounds = NodeRect(bounds[0], bounds[1], bounds[2], bounds[3])
    override val parent: UiNode? = null
    override fun childAt(index: Int): UiNode? = children.getOrNull(index)
    override fun performAction(action: Int, textArgument: String?): Boolean =
        error("Capture reader must never act on the tree")
}

internal fun probeTree(resource: String): UiNode {
    val lines = File("src/test/resources/$resource").readLines().filter { it.contains('|') }
    var root: ProbeNode? = null
    val stack = ArrayList<ProbeNode>()
    for (line in lines) {
        val f = line.split('|')
        val depth = f[0].toInt()
        val b = Regex("""-?\d+""").findAll(f[3]).map { it.value.toInt() }.toList()
        val textLen = f.last().toInt()
        val node = ProbeNode(f[1], f[2].takeIf { it != "-" }, if (textLen > 0) "x".repeat(textLen) else null, b)
        while (stack.size > depth) stack.removeAt(stack.size - 1)
        if (depth == 0) root = node else stack[depth - 1].children += node
        stack += node
    }
    return root ?: error("empty probe")
}
