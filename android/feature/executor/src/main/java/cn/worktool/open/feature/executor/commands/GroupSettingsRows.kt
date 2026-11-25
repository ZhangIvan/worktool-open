/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 群设置页（聊天信息页）行值读取（512/515/214 共用；2026-11-24 真机校准，RIG78 /
 * 企微 5.0.13(84802)，证据 local-private/evidence/2026-11-24/uitree-after-512-fail.xml）。
 *
 * 实测行结构（「群聊名称」行；「群二维码」「群公告」「查看全部群成员」同形）：
 * ```
 * rowParent(ViewGroup, clickable)
 * ├─ hm2(ViewGroup) ── nn5(LinearLayout) ── hn1(TextView)=标签文本
 * └─ lkv(ViewGroup) ── lm8(TextView)=行值
 * ```
 * 2026-11-04 校准的 SIBLING 链（标签与 lm8 为兄弟）在今天的三层结构下失效——
 * 从标签出发单跳到不了值；链式引擎仅支持 CHILD/SIBLING（无 PARENT），故在执行器侧
 * 显式上溯两级到行容器再取值。兼容旧兄弟布局（JVM 夹具）。
 *
 * 「未命名」语义：企微对自动命名（成员名拼接）的外部群，「群聊名称」行显示「未命名」——
 * 它表示「无显式群名」，不是身份不匹配。会话标题已由 openConversation 进页校验
 * （CHAT_TITLE==请求名），因此未命名时以请求名作为 groupName 回推（见 [UNNAMED]）。
 */
internal object GroupSettingsRows {

    /** 「群聊名称」行的占位值：无显式群名。 */
    const val UNNAMED = "未命名"

    /**
     * 群成员名（结构校准，2026-11-24 真机：成员网格全无资源 id）：
     * 横向 RecyclerView(无 id) > LinearLayout 单元 > ≤1 个文本 TextView；末尾「+」添加单元
     * 无文本不计。候选须为「查看全部群成员」行之上唯一的页眉网格（多个/缺失=歧义→空，不猜）；
     * 有校准选择器命中时调用方优先用选择器。
     */
    fun memberNames(root: UiNode, rules: WeworkScreenRules): List<String> {
        val grids = walk(root).filter {
            it.className == "androidx.recyclerview.widget.RecyclerView" && it.viewIdResourceName.isNullOrBlank()
        }
        // 页面另有「文件/图片视频/链接/群工具/小程序」同形快捷行(真机实证第二个无 id 网格);
        // 成员网格在页眉区——以「查看全部群成员」行顶边为界,只取其上方者(该行缺失=不猜)。
        val boundary = rules.findByText(root, "查看全部群成员")?.bounds?.top
            ?: return emptyList()
        val header = grids.filter { g -> g.bounds.let { !it.isEmpty && it.bottom <= boundary } }
        if (header.size != 1) return emptyList()
        val candidates = header.mapNotNull { grid ->
            val cells = (0 until grid.childCount).mapNotNull { grid.childAt(it) }
            if (cells.isEmpty()) return@mapNotNull null
            val cellTexts = cells.map { cell -> walk(cell).mapNotNull { it.text?.takeIf(String::isNotBlank) } }
            if (cellTexts.any { it.size > 1 }) null
            else cellTexts.mapNotNull { it.singleOrNull() }
        }
        return candidates.singleOrNull().orEmpty()
    }

    private fun walk(node: UiNode): List<UiNode> {
        val out = ArrayList<UiNode>(); val stack = ArrayDeque<UiNode>(); stack.add(node); var budget = 4096
        while (stack.isNotEmpty() && budget-- > 0) {
            val n = stack.removeLast(); out.add(n)
            for (i in n.childCount - 1 downTo 0) n.childAt(i)?.let(stack::add)
        }
        return out
    }

    /** 行标签是否存在（页面标记用；歧义/缺失在取值阶段判定，保持 201004 语义）。 */
    fun hasLabel(root: UiNode, rules: WeworkScreenRules, labelText: String): Boolean =
        rules.findByText(root, labelText) != null

    /**
     * 行值候选：标签文本 → 上溯两级到行容器 → 行子树内 SETTINGS_ROW_VALUE；
     * 新布局恰一个即返回；否则回退旧布局（标签与值直接为兄弟）。多条=歧义，交调用方判 201004。
     */
    fun rowValues(root: UiNode, rules: WeworkScreenRules, labelText: String): List<UiNode> {
        val label = rules.findByText(root, labelText) ?: return emptyList()
        val labelBox = label.parent ?: return emptyList()
        val innerRow = labelBox.parent ?: labelBox
        val row = innerRow.parent ?: innerRow
        val values = rules.findAll(row, WeworkSelectorIds.SETTINGS_ROW_VALUE)
        if (values.size == 1) return values
        val legacy = rules.findAll(labelBox, WeworkSelectorIds.SETTINGS_ROW_VALUE)
        return if (legacy.isNotEmpty()) legacy else values
    }

    /** 「群聊名称」行是否有显式群名（非空且非「未命名」）。 */
    fun isExplicitName(root: UiNode, rules: WeworkScreenRules): Boolean {
        val explicit = rowValues(root, rules, "群聊名称").singleOrNull()?.text?.trim().orEmpty()
        return explicit.isNotEmpty() && explicit != UNNAMED
    }

    /**
     * 成员列表是否可能不完整（2026-11-25 审计补缺）：页眉网格只显示前若干成员;页头「聊天信息(N)」
     * 可读时与已读人数交叉校验,不一致=partial(true);页头不可读=按 partial 保守标记 true。
     * 调用方在 members 为空时不要调用(空列表另有语义)。
     */
    fun memberListPartial(root: UiNode, rules: WeworkScreenRules, readCount: Int): Boolean {
        val header = walk(root).firstOrNull { it.text?.startsWith("聊天信息(") == true }?.text?.trim() ?: return true
        val n = Regex("""^聊天信息\((\d+)\)$""").find(header)?.groupValues?.get(1)?.toIntOrNull() ?: return true
        return n != readCount
    }

    /** 唯一行值节点；零或多条 → null。 */
    fun rowValue(root: UiNode, rules: WeworkScreenRules, labelText: String): UiNode? =
        rowValues(root, rules, labelText).singleOrNull()

    /** 行值文本（去首尾空白）；行不存在 → null。 */
    fun rowText(root: UiNode, rules: WeworkScreenRules, labelText: String): String? =
        rowValue(root, rules, labelText)?.text?.trim()

    /**
     * 群名解析：显式群名非空且非「未命名」→ 用显式名；否则以请求名（已由会话标题进页校验
     * 证实）回推。两者皆不成立时返回显式值原文，交由调用方的身份比对如实失败。
     */
    fun resolveGroupName(root: UiNode, rules: WeworkScreenRules, requested: String): String {
        val explicit = rowValues(root, rules, "群聊名称").singleOrNull()?.text?.trim().orEmpty()
        return if (explicit.isEmpty() || explicit == UNNAMED) requested else explicit
    }
}
