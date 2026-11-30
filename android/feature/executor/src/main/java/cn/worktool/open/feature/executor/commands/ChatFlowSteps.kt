/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.ScrollDirection
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 聊天面复用动作（对等计划 B2/B3 批消息族执行器共用）：
 * 文本输入+发送、气泡定位（按发送人+原文）、长按菜单、回首页。
 * 与 [CommonSteps] 同一 [PlanStep] 形态，保持干跑报告统一渲染。
 */
internal object ChatFlowSteps {

    /**
     * 聚焦输入框 → 输入文本 → 点发送（不含上屏校验；校验语义由调用方决定）。
     * 输入框/发送按钮缺失 → NODE_NOT_FOUND；动作被拒 → ACTION_REJECTED。
     */
    fun inputAndSend(
        driver: UiDriver,
        rules: WeworkScreenRules,
        text: String,
    ): StepOutcome {
        val root = driver.currentRoot()
            ?: return StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "界面根节点不可得")
        val input = rules.find(root, WeworkSelectorIds.CHAT_INPUT)
            ?: return StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "聊天页输入框缺失")
        if (!driver.click(input)) {
            return StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "聚焦输入框被界面拒绝")
        }
        if (!driver.inputText(input, text)) {
            return StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "输入文本被界面拒绝")
        }
        val send = driver.currentRoot()
            ?.let { rules.find(it, WeworkSelectorIds.CHAT_SEND) }
            ?: return StepOutcome.Failure(ExecutorErrorCodes.NODE_NOT_FOUND, "发送按钮缺失（输入后未出现）")
        if (!driver.click(send)) {
            return StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击发送按钮被界面拒绝")
        }
        return StepOutcome.Success
    }

    /**
     * 定位消息气泡（按原文精确匹配；发送人非空时按 5.0.13 真实骨架做**结构化**发送人校验）。
     * 匹配优先级：动态文本精确匹配 → CHAT_MESSAGE_TEXT 选择器等值匹配。
     * 2026-11-16 W9 作用域修正（cmd 0c209c8b 实证）：会话列表页上 findByText
     * 会命中**行预览文本**（最后一条消息预览=正文），导致长按落在会话行——
     * 列表页（存在会话名节点）禁用动态匹配；其余界面（聊天页/多选面板等
     * 含消息文本的合法场景）保留。CHAT_MESSAGE_TEXT 选择器路径天然聊天页
     * 限定（ith 仅存在于聊天页），不变。
     *
     * 发送人校验（2026-11-29 修正，204 真机恒 201001 的根因）：旧口径要求昵称是消息
     * 文本节点的**同父兄弟**（[siblingSenderText]），而企微 5.0.13(84802) 群聊页的昵称
     * 在发送者头部 `android.view.ViewGroup` 里、与正文容器是叔侄关系 → 校验恒 null →
     * 204 引用回复永远定位失败。现按 [bubbleSenderText]：
     * - sender 为空 → 任何精确命中文本的气泡（现状，226/227/228 口径不变）；
     * - sender 非空 → 显示发送人**精确等于** sender，或该文本节点所在气泡**没有发送者
     *   结构**（本机出向消息没有昵称，无从校验——按精确正文接受，见 [bubbleSenderText]
     *   的限制说明）。
     * 不做前缀/模糊匹配；未识别出气泡外层的同文本节点（时间头/系统提示/引用预览）在
     * sender 非空时**不算命中**；找不到即 null（调用方如实 NODE_NOT_FOUND）。
     */
    fun locateBubble(
        root: UiNode,
        rules: WeworkScreenRules,
        sender: String?,
        content: String,
    ): UiNode? {
        val onConversationList = rules.findAll(root, WeworkSelectorIds.CONVERSATION_ITEM_NAME).isNotEmpty()
        val byDynamic = if (!onConversationList) rules.findByText(root, content) else null
        val candidates = ((if (byDynamic != null) listOf(byDynamic) else emptyList()) +
            rules.findAll(root, WeworkSelectorIds.CHAT_MESSAGE_TEXT).filter { it.text == content })
            .distinct()
        return if (sender.isNullOrBlank()) {
            candidates.firstOrNull()
        } else {
            val wanted = sender.trim()
            candidates.firstOrNull { node ->
                when (val shown = bubbleSenderText(node)) {
                    // 出向行等：气泡可识别但没有发送者结构（无从校验）→ 按精确正文接受
                    null -> bubbleOuter(node) != null
                    else -> shown == wanted
                }
            }
        }
    }

    /**
     * 等待消息气泡出现再定位（226 撤回 / 204 引用回复共用）。进页校验只证明输入框已出现，消息列表常常晚半拍
     * 才渲染——2026-11-29 真机：226 在进页后立刻取一次根，树里已有逐字一致的正文却报「未找到待撤回消息」。
     * 有界等待 [timeouts.awaitNodeMs]，等不到返回 null，由调用方如实失败。
     */
    fun awaitBubble(
        driver: UiDriver,
        rules: WeworkScreenRules,
        sender: String?,
        content: String,
        timeouts: StepTimeouts,
        what: String,
    ): UiNode? = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, what) { root -> locateBubble(root, rules, sender, content) }

    /**
     * 行内预览文本（2026-11-25 真机校准）：自标题向上找 ≤4 层祖先，取祖先子树内首个
     * [WeworkSelectorIds.CONVERSATION_ITEM_PREVIEW]（n45）的非空文本；找不到返回 null，
     * 由调用方回退 [siblingSenderText]。只读、不点击。
     */
    fun rowPreviewText(node: UiNode, rules: WeworkScreenRules): String? {
        var anc = node.parent
        repeat(4) {
            val a = anc ?: return null
            rules.findAll(a, WeworkSelectorIds.CONVERSATION_ITEM_PREVIEW)
                .firstOrNull { !it.text.isNullOrBlank() }
                ?.let { return it.text?.trim() }
            anc = a.parent
        }
        return null
    }

    /**
     * 会话列表页标题的**同父兄弟**文本（行预览回退，[rowPreviewText] 未命中时用）。
     * 注意：这不是聊天页气泡的发送人位——5.0.13 群聊页昵称在发送者头部 ViewGroup 内、
     * 与正文容器是叔侄关系而非兄弟，气泡发送人一律走 [bubbleSenderText]。
     */
    fun siblingSenderText(node: UiNode): String? {
        val parent = node.parent ?: return null
        for (index in 0 until parent.childCount) {
            val child = parent.childAt(index) ?: continue
            if (child !== node && !child.text.isNullOrBlank() && child.text != node.text) {
                return child.text
            }
        }
        return null
    }

    // ---- 企微 5.0.13(84802) 群聊页真实骨架（夹具：android/app/src/test/resources/capture/wecom-5_0_13-84802/）----
    // 列表 ListView j62 > 行 RelativeLayout cyi > [可选时间头 LinearLayout izi] + 气泡外层 RelativeLayout ixq。
    //  · 真人入向行：ixq 首子节点 = 头像 ImageView j3b；内容列 RelativeLayout j3o >
    //    [发送者头部 android.view.ViewGroup j77 > TextView 昵称；正文 RelativeLayout ixb > … > TextView ith]
    //  · 机器人入向行：ixq 首子节点 = 发送者头部 android.view.ViewGroup j78 > [TextView 昵称, 空 TextView]；
    //    正文容器（RelativeLayout ixa > … > TextView ith）是其兄弟
    //  · 出向（本机）行：首子节点 = 内容容器（RelativeLayout j3n > … > TextView ith），头像 ImageView 在其后；
    //    **没有任何发送者结构/昵称**
    // 消息文本节点（ith）的兄弟里没有昵称——昵称在发送者头部里，与正文容器是「叔侄」关系。

    private const val IMAGE_VIEW = "android.widget.ImageView"
    private const val PLAIN_VIEW_GROUP = "android.view.ViewGroup"

    /** 自消息文本节点上溯找气泡外层的最大层数（真人行正文深 6 层：ith>j54>ica>ibi>ixa>ixb>j3o>ixq）。 */
    private const val MAX_BUBBLE_HOPS = 8

    /** 发送者头部相对气泡外层的最大深度（真人行 j77 在内容列 j3o 下=2 层；机器人行 j78=1 层）。 */
    private const val MAX_SENDER_HEADER_DEPTH = 2

    /**
     * 气泡外层（ixq）判定：自 [textNode] 逐层上溯（≤[MAX_BUBBLE_HOPS]），优先取
     * 「首子节点为头像 ImageView」（真人入向）或「首子节点之后有头像 ImageView」（出向：头像在内容
     * 容器之后）的祖先；没有则取「首子节点为 android.view.ViewGroup」（机器人入向：发送者头部在首位）
     * 的最近祖先。都没有 → null（时间头/系统提示等非气泡文本）。
     */
    fun bubbleOuter(textNode: UiNode): UiNode? {
        var avatarLed: UiNode? = null
        var headerLed: UiNode? = null
        var current = textNode.parent
        var hops = 0
        while (current != null && hops < MAX_BUBBLE_HOPS) {
            val first = current.childAt(0)
            if (avatarLed == null &&
                (first?.className == IMAGE_VIEW || hasTrailingAvatar(current))
            ) {
                avatarLed = current
            }
            if (headerLed == null && first?.className == PLAIN_VIEW_GROUP) headerLed = current
            if (avatarLed != null && headerLed != null) break
            current = current.parent
            hops++
        }
        return avatarLed ?: headerLed
    }

    /** 出向行签名：头像 ImageView 位于首个子节点之后（内容容器在首位、头像靠右）。 */
    private fun hasTrailingAvatar(node: UiNode): Boolean =
        (1 until node.childCount).any { index -> node.childAt(index)?.className == IMAGE_VIEW }

    /**
     * 气泡显示发送人（结构化读取，替代气泡场景下的 [siblingSenderText]）：
     * 在 [bubbleOuter] 内 ≤[MAX_SENDER_HEADER_DEPTH] 层找发送者头部 `android.view.ViewGroup`
     * （跳过正文所在子树），取其**直接子节点**中首个非空 TextView 文本（trim）。
     * 出向行（本机消息，无发送者结构）、头部无文本或未识别出气泡外层 → null。
     *
     * 限制（如实登记）：出向行没有昵称，发送人**无法校验**；入向行若隐藏昵称（同人连发）
     * 同样没有发送者结构。这两种情况 [locateBubble] 对非空 sender 按精确正文接受。
     */
    fun bubbleSenderText(textNode: UiNode): String? {
        val outer = bubbleOuter(textNode) ?: return null
        return senderHeader(outer, textNode)?.let(::firstNonBlankChildText)
    }

    /** 在气泡外层内按先序找发送者头部（深度受限、排除正文路径上的节点）。 */
    private fun senderHeader(outer: UiNode, textNode: UiNode): UiNode? {
        fun onBodyPath(node: UiNode): Boolean {
            var cursor: UiNode? = textNode
            while (cursor != null) {
                if (cursor === node) return true
                cursor = cursor.parent
            }
            return false
        }
        fun visit(node: UiNode, depth: Int): UiNode? {
            if (depth > MAX_SENDER_HEADER_DEPTH) return null
            if (node.className == PLAIN_VIEW_GROUP && !onBodyPath(node) && firstNonBlankChildText(node) != null) {
                return node
            }
            for (index in 0 until node.childCount) {
                val child = node.childAt(index) ?: continue
                visit(child, depth + 1)?.let { return it }
            }
            return null
        }
        return visit(outer, 0)
    }

    /** 发送者头部的显示发送人：直接子节点里首个非空 TextView 文本（trim）；没有 → null。 */
    private fun firstNonBlankChildText(header: UiNode): String? {
        for (index in 0 until header.childCount) {
            val child = header.childAt(index) ?: continue
            if (child.className == TEXT_VIEW && !child.text.isNullOrBlank()) return child.text?.trim()
        }
        return null
    }

    private const val TEXT_VIEW = "android.widget.TextView"

    /**
     * 长按气泡 → 点击菜单项（回复/转发/撤回/多选）。
     * 长按被拒 → ACTION_REJECTED；菜单项未出现 → STEP_TIMEOUT。
     */
    fun longPressMenu(
        driver: UiDriver,
        rules: WeworkScreenRules,
        timeouts: StepTimeouts,
        bubble: UiNode,
        menuSelector: String,
        menuLabel: String,
        fallbackSelector: String? = null,
    ): StepOutcome {
        if (!driver.longClick(bubble)) {
            return StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "长按消息气泡被界面拒绝")
        }
        val menu = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "「$menuLabel」菜单项") {
            rules.find(it, menuSelector) ?: fallbackSelector?.let { alt -> rules.find(it, alt) }
        } ?: return StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "长按菜单「$menuLabel」未在 ${timeouts.awaitNodeMs}ms 内出现（消息状态不支持该操作？）",
        )
        return if (driver.click(menu)) {
            StepOutcome.Success
        } else {
            StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击「$menuLabel」被界面拒绝")
        }
    }

    // 抽屉入口 o7p 的横向位置按屏幕宽度相对判定（真机 1080 宽：关闭态 [0,95][138,227]，打开态贴右缘 [992,95][1080,227]）。
    // 以根节点宽度为基准（真机 1080）；夹具/异常树宽度过窄时按 1080 算——宁可漏判抽屉再按返回（如实失败），不误判到家。
    private fun screenWidth(root: UiNode): Int = maxOf(root.bounds.right, 1080)
    private fun drawerEntryOnRightEdge(root: UiNode, entry: UiNode): Boolean = entry.bounds.left * 6 >= screenWidth(root) * 5
    private fun drawerEntryOnLeftEdge(root: UiNode, entry: UiNode): Boolean = entry.bounds.right * 6 <= screenWidth(root)

    /** 返回键之后等界面落定的时长（键盘收起/页面切换动画；真机实测 <400ms）。 */
    const val HOME_SETTLE_MS = 500L

    /**
     * 回企微消息首页（201/283 共用）：已在首页（底部 Tab 可见或抽屉入口贴左缘）→ 空过；
     * 否则逐层返回（上限 [maxBacks]），首页仍不可见 → NODE_NOT_FOUND。
     */
    fun goHome(
        driver: UiDriver,
        rules: WeworkScreenRules,
        maxBacks: Int = 8,
    ): StepOutcome {
        // 到家的两个独立凭证（2026-11-29 真机树实证）：底栏容器 ibe 里的「通讯录」Tab；首页左上角的抽屉入口 o7p
        // 贴在左缘（抽屉打开时它缩到右缘，所以贴左缘 = 首页且抽屉关着）。两者任一命中即到家。
        // 只看 currentRoot：它在企微活动时已优先返回活动窗口的树；活动窗是输入法时 currentActiveRoot 不含任何企微节点，
        // 多看它不会改变结论（独立审计 2026-11-30 更正：此前「同时看两根」在真机上是空操作）。
        fun root(): UiNode? = driver.currentRoot()
        fun atHome(): Boolean = root()?.let { r ->
            rules.bottomBarTab(r, WeworkSelectorIds.CONTACTS_TAB) != null ||
                rules.find(r, WeworkSelectorIds.DRAWER_ENTRY)?.let { drawerEntryOnLeftEdge(r, it) } == true
        } == true
        if (atHome()) return StepOutcome.Success
        // 企业抽屉打开态（2026-11-29 真机树实证）：抽屉入口 o7p 从左上 [0,95][138,227] 缩到右缘 [992,95][1080,227]，
        // 会话行与底栏 Tab 都不在树里。驱动的全局返回键关不掉这个 Panel 窗口（adb 真实 BACK 键才能），连续返回会
        // 落到抽屉后面的主窗口、两次就退出企微——所以抽屉打开时点右缘的入口把它收起，而不是按返回。
        root()?.let { r -> rules.find(r, WeworkSelectorIds.DRAWER_ENTRY)?.let { entry -> r to entry } }?.let { (r, entry) ->
            if (drawerEntryOnRightEdge(r, entry) && driver.click(entry) && atHome()) return StepOutcome.Success
        }
        var backs = 0
        while (backs < maxBacks && !atHome()) {
            // 用户接管/会话失效时最不该连按返回（首页连按两次 = 退出企微）：中断即停。
            if (Thread.currentThread().isInterrupted) {
                return StepOutcome.Failure(ExecutorErrorCodes.STEP_ERROR, "回首页等待被中断（已返回 $backs 次）")
            }
            if (!driver.goBack()) break
            backs++
            // 先立刻判一次（测试替身/快速切页时省一次等待）；没到家再等界面落定后重判——
            // 键盘收起/页面切换的瞬间读到的是旧窗口，过早再按一次返回会从首页退出企微。
            if (atHome()) break
            driver.sleep(HOME_SETTLE_MS)
        }
        return if (atHome()) {
            StepOutcome.Success
        } else {
            StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "返回后仍未到企微消息首页（$backs 次返回，主界面 Tab 不可见）",
            )
        }
    }

    /**
     * 多目标指令的会话定位（当前界面找不到时先回首页再定位——目标间不残留
     * 上一目标的聊天页）。单目标等价 [CommonSteps.openConversation]。
     *
     * 2026-11-29 修正（W9 真机实证「行文本节点点击受理但不导航」）：旧捷径「点击受理即判成功」
     * 不校验进页，受理≠生效时后续步骤带着主页态误配行预览。现改为：
     * ① 捷径只在**当前不在聊天页**（无 CHAT_INPUT）时尝试——已在聊天页时 CHAT_INPUT 恒在，
     *    无法区分「点了进页」与「点了没动」，直接走回首页；
     * ② 捷径点击后以 **CHAT_INPUT 出现**（短超时 [enterTimeouts]）作为进页凭证，出现才成功；
     * ③ 超时/点击被拒 → [goHome] → [CommonSteps.openConversation] 稳健路径（上溯可点祖先 +
     *    进页校验）；两条路都不进页 → 如实返回稳健路径的失败（VERIFY_FAILED 等），绝不带主页态继续。
     */
    fun openConversationViaHome(
        driver: UiDriver,
        rules: WeworkScreenRules,
        conversationName: String,
        enterTimeouts: StepTimeouts = StepTimeouts(awaitNodeMs = SHORTCUT_ENTER_TIMEOUT_MS, pollMs = SHORTCUT_POLL_MS),
    ): StepOutcome {
        val root = driver.currentRoot()
        val onChatPage = root?.let { rules.find(it, WeworkSelectorIds.CHAT_INPUT) } != null
        val direct = if (onChatPage) null else root?.let { rules.findByText(it, conversationName) }
        if (direct != null && driver.click(direct)) {
            val entered = driver.awaitNode(enterTimeouts.awaitNodeMs, enterTimeouts.pollMs, "快捷进页校验（聊天页输入框）") { r ->
                rules.find(r, WeworkSelectorIds.CHAT_INPUT)
            }
            if (entered != null) return StepOutcome.Success
        }
        val home = goHome(driver, rules)
        if (home is StepOutcome.Failure) return home
        return CommonSteps.openConversation(rules, conversationName).action(driver)
    }

    /** 捷径进页校验的短超时（真机进聊天页 a11y 树刷新通常 <1s；超时不是失败，转稳健路径）。 */
    private const val SHORTCUT_ENTER_TIMEOUT_MS = 2_000L
    private const val SHORTCUT_POLL_MS = 100L

    /**
     * 204 引用回复：被引用消息在可视区外时向「更早」翻页查找（消息列表 ListView j62 的 ACTION_SCROLL_BACKWARD）。
     * 有界：最多 [maxScrolls] 次、每次之后有界等待气泡；列表容器缺失/滚动被拒即停。返回命中的气泡，找不到返回 null。
     * 不向下（更新）翻：进页默认停在最新，被引用消息只会更早。
     */
    fun scrollBackToFindBubble(
        driver: UiDriver,
        rules: WeworkScreenRules,
        sender: String?,
        content: String,
        timeouts: StepTimeouts,
        maxScrolls: Int = 24,
    ): UiNode? {
        // 独立审计二轮（低）：每页等待用满 awaitNodeMs（5s）→ 最坏 2.5 分钟/目标。翻页用短等待（1s）+ 整体预算（30s）。
        val pageTimeouts = timeouts.copy(awaitNodeMs = PAGE_AWAIT_MS)
        val deadline = driver.nowMillis() + SCROLL_BUDGET_MS
        var scrolls = 0
        while (scrolls < maxScrolls && driver.nowMillis() < deadline) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("scrollBackToFindBubble interrupted")
            val list = driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_MESSAGE_LIST) } ?: return null
            if (!driver.scroll(list, ScrollDirection.BACKWARD)) return null // 已到顶或滚动被拒
            scrolls += 1
            awaitBubble(driver, rules, sender, content, pageTimeouts, "翻页后的被引用消息气泡")?.let { return it }
        }
        return null
    }

    private const val PAGE_AWAIT_MS = 1_000L
    private const val SCROLL_BUDGET_MS = 30_000L

    /** 分页滚动容器（逐群/逐成员读取复用；滚动被拒=末页安全收敛口径）。 */
    fun scrollOnce(
        driver: UiDriver,
        rules: WeworkScreenRules,
        containerSelector: String,
        what: String,
    ): Boolean {
        val container = driver.currentRoot()?.let { rules.find(it, containerSelector) } ?: return false
        return driver.scroll(container, ScrollDirection.FORWARD)
    }
}
