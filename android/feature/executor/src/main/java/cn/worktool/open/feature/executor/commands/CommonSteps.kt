/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.feature.executor.exec.ExecutorErrorCodes
import cn.worktool.open.feature.executor.exec.PlanStep
import cn.worktool.open.feature.executor.exec.StepOutcome
import cn.worktool.open.feature.executor.runtime.StepTimeouts
import cn.worktool.open.feature.executor.runtime.UiDriver
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds

/**
 * 跨执行器复用步骤（T3.1）：会话定位/聊天页等待/群设置入口等公共界面动作。
 * 保持与单指令专属步骤同一 [PlanStep] 形态，干跑报告统一渲染。
 */
internal object CommonSteps {

    /**
     * 会话列表定位目标会话（203/207/225/501 入口）：
     * 首屏未命中 → **滚动搜索兜底**（对齐原版 intoRoom 列表扫描；W-M6 会话 10b
     * 实证：列表滚动位置致目标行不可见时 201001——findByText 只扫活动根可见节点）。
     * rc1 遗留硬化收口（2026-11-05）：①方向双向——正向下滚 [maxScrolls] 页耗尽后
     * 反向上滚再搜 [maxScrolls] 页（残留屏态：目标行在视口上方，真机会话 10 首发
     * 201002 即此类环境性失败）；②容器定向——优先取「可滚动**且含会话项**」的容器，
     * 防先序更前的横幅/页签等可滚动容器劫持。
     * 滚动兜底耗尽 → **搜索框兜底** [openConversationViaSearch]（原版 intoRoom 搜索
     * 语义：回消息主页 → 搜索入口 → 输入会话名 → 结果命中进入）。挂载于本步动作内
     * （计划「首错即停」，独立列表步在滚动失败后不可达）；**禁高频：单发不重试**，
     * 单指令至多一次搜索兜底。兜底每环节失败如实透出错误码（入口缺失=NODE_NOT_FOUND、
     * 输入/点击被拒=ACTION_REJECTED、结果未命中=STEP_TIMEOUT）。
     */
    fun openConversation(
        rules: WeworkScreenRules,
        conversationName: String,
        stepId: String = "open-conversation",
        maxScrolls: Int = 8,
        timeouts: StepTimeouts = StepTimeouts(),
        requireUniqueVisibleMatch: Boolean = false,
    ): PlanStep = PlanStep(
        id = stepId,
        description = "在会话列表定位会话「$conversationName」并点击进入聊天页（含正反向滚动搜索与搜索框兜底）",
    ) { driver ->
        // 2026-11-29 真机实证（B 批回归）：上一条指令可能停在群设置页（512/515/214 读完成员不回列表）
        // 或企业抽屉（506 读完不收）——本步若直接在当前页面找会话，必然落到搜索兜底并报「消息 Tab 缺失」。
        // 先确认在消息首页：抽屉打开→收抽屉；既无底栏 Tab 又无会话列表容器→逐层返回；回不到首页如实失败。
        ensureMessageHome(driver, rules).let { home -> if (home is StepOutcome.Failure) return@PlanStep home }
        // 回到首页后列表可能还在过渡态（抽屉收起/页面切换：行对用户尚不可见，或尚未渲染）——2026-11-29 真机：
        // 506 收抽屉后紧接着的 512 找不到任何可见会话项，直接掉进滚动与搜索兜底。先等「可见会话项」出现
        // （有界 awaitNodeMs），等不到再按既有口径往下走（滚动/搜索兜底各自如实失败）。
        fun visibleConversationItem(r: UiNode): UiNode? =
            rules.findAll(r, WeworkSelectorIds.CONVERSATION_ITEM_NAME).firstOrNull { it.isVisibleToUser != false }
        fun onHome(r: UiNode): Boolean = rules.bottomBarTab(r, WeworkSelectorIds.CONTACTS_TAB) != null
        // 注：聊天页在上面的首页确认里已被 goHome 退回列表（聊天页没有 Tab 栏也没有会话项），走到这里时一定不在聊天页。
        if (driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "会话列表就绪（可见会话项）") { r -> visibleConversationItem(r) } == null) {
            // 等不到会话项、没有底栏 Tab、也没有输入框：多半是上一条指令的抽屉没收（506 的收抽屉在守卫驱动上偶发被吞）
            // → 补一次返回再等一轮；仍没有就按既有口径往下走（滚动/搜索兜底各自如实失败）。
            val current = driver.currentRoot()
            if (current != null && !onHome(current) && rules.find(current, WeworkSelectorIds.CHAT_INPUT) == null) {
                runCatching { driver.goBack() }
                runCatching { driver.sleep(600) }
                driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "会话列表就绪（补一次返回后）") { r -> visibleConversationItem(r) }
            }
        }
        val root = driver.currentRoot()
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "界面根节点不可得（无障碍服务未连接或前台无窗）",
            )

        var ambiguous = false
        fun ambiguityFailure() = StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "当前可见会话名称不唯一；停止且不选择首项",
        )
        // 2026-11-25 审计回退（5916049 的省略号前缀匹配已撤销）：其前提「a11y 文本为截断串」
        // 被存档树证伪（会话标题 ibi 为全名，视觉省略不影响 text），而该匹配无开关地作用于
        // 共享步 openConversation 的全部调用方（发送族 204/205/208/209/218/221/224/227~230/235/238
        // 与群操作 207/219/220/225/226/240/244/501/504/214），且进页校验对含输入框的聊天页不比标题
        // ——「兄弟会话同前缀」可致发错群。精确匹配恢复为唯一口径；512/515/214 的真实根因
        // （CONVERSATION_ITEM_NAME 选择器 id 记反）已由 3290926 修正，无需放宽。
        fun findTarget(r: UiNode?): UiNode? = r?.let {
            if (requireUniqueVisibleMatch) {
                val matches = rules.findAll(it, WeworkSelectorIds.CONVERSATION_ITEM_NAME)
                    .filter { n -> n.isVisibleToUser != false && n.text == conversationName }
                if (matches.size > 1) ambiguous = true
                matches.singleOrNull()
            } else rules.findByText(it, conversationName)
                ?: rules.findAll(it, WeworkSelectorIds.CONVERSATION_ITEM_NAME)
                    .filter { n -> n.text == conversationName }
                    .let { found -> if (found.size > 1) { ambiguous = true; null } else found.singleOrNull() }
        }

        var node = findTarget(root)
        if (ambiguous) return@PlanStep ambiguityFailure()
        if (node == null) {
            val container = findConversationListContainer(root, rules)
            if (container != null) {
                fun scrollSearch(direction: cn.worktool.open.core.accessibility.tree.ScrollDirection) {
                    var scrolls = 0
                    while (node == null && !ambiguous && scrolls < maxScrolls) {
                        if (!driver.scroll(container, direction)) break
                        scrolls += 1
                        node = findTarget(driver.currentRoot())
                    }
                }
                // 先下滚（对齐原版 intoRoom 列表扫描），耗尽后上滚兜底（视口上方目标行）
                scrollSearch(cn.worktool.open.core.accessibility.tree.ScrollDirection.FORWARD)
                if (ambiguous) return@PlanStep ambiguityFailure()
                if (node == null) {
                    scrollSearch(cn.worktool.open.core.accessibility.tree.ScrollDirection.BACKWARD)
                    if (ambiguous) return@PlanStep ambiguityFailure()
                }
            }
            if (node == null) {
                // 滚动兜底耗尽 → 搜索框兜底（单发禁高频）；失败如实透出兜底环节错误码
                val viaSearch = openConversationViaSearch(
                    rules, conversationName, timeouts, stepId = "$stepId-search-fallback",
                    requireUniqueVisibleMatch = requireUniqueVisibleMatch,
                ).action(driver)
                return@PlanStep when (viaSearch) {
                    is StepOutcome.Paused -> viaSearch
                    is StepOutcome.Success -> viaSearch
                    is StepOutcome.Failure -> StepOutcome.Failure(
                        viaSearch.errorCode,
                        "滚动定位未命中（正反向各 ${maxScrolls} 页）→ 搜索兜底：${viaSearch.reason}",
                    )
                }
            }
        }
        // 2026-11-16 W9 live 实证修正（cmd 0c209c8b 三段诊断）：行文本节点 ACTION_CLICK
        // 受理但无导航（G5「可点在父容器」同类）→ 后续 locateBubble 在主页误配行预览
        // 文本→长按落在会话行（标为未读/置顶菜单实证）。两堵：
        // A. 点击目标=最近可点祖先（文本节点本身不可点时逐层上溯，≤6 层）；
        // B. 进页校验=点击后 awaitNode 聊天页标记（CHAT_INPUT），未达即 VERIFY_FAILED
        //    如实失败，绝不带着主页态进入定位步。
        val textNode = requireNotNull(node)
        var target: UiNode = textNode
        var hops = 0
        while (!target.isClickable && hops < 6) {
            target = target.parent ?: break
            hops += 1
        }
        if (!driver.click(target)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "点击会话项「$conversationName」被界面拒绝",
            )
        }
        fun enteredChat(r: UiNode): UiNode? =
            rules.find(r, WeworkSelectorIds.CHAT_INPUT)
                ?: rules.find(r, WeworkSelectorIds.CHAT_TITLE)?.takeIf { it.text == conversationName }
        var reachedChat = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "聊天页（输入框或标题=会话名）") { r -> enteredChat(r) }
        if (reachedChat == null) {
            // 受理≠生效（W9 实证）或进页慢：仍在列表且目标行可见 → 再点一次（仅一次）；已经离开列表则不补点。
            // 两次都没进聊天页 → 下方如实 VERIFY_FAILED，绝不带着主页态进入定位步。
            ambiguous = false
            val again = driver.currentRoot()?.let { findTarget(it) }
            if (again != null && !ambiguous) {
                var retry: UiNode = again
                var retryHops = 0
                while (!retry.isClickable && retryHops < 6) {
                    retry = retry.parent ?: break
                    retryHops += 1
                }
                if (driver.click(retry)) {
                    reachedChat = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "聊天页（二次进页校验）") { r -> enteredChat(r) }
                }
            }
        }
        if (reachedChat == null) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.VERIFY_FAILED,
                "点击会话项后聊天页未出现（导航未被界面执行——受理≠生效）；停止且不进入定位",
            )
        }
        StepOutcome.Success
    }

    /**
     * 搜索框兜底（原版 intoRoom 搜索语义，2026-11-05；G5 校准 2026-11-12 接入）：
     * 会话列表滚尽未中时的第二段兜底——回消息主页（[openMessageTab]，对齐原版
     * goHome，底栏容器限定）→ 点搜索入口（HOME_SEARCH_ENTRY desc=「搜索，按钮」锚
     * 优先；本版 5.0.13(84802) desc 未入白名单时按结构兜底
     * [WeworkScreenRules.topBarSearchEntry]：o6j 标题与 o70「+」之间的顶栏节点，
     * 本版实证可点开搜索页）→ 搜索页输入框（SEARCH_INPUT=`m0f`，跨版本稳定）→
     * 等待搜索结果**精确命中**会话名（按文本=会话名定位——findByText 精确匹配；
     * 结果行 ID 本轮无证据 NOT_CALIBRATED；「全部」页签默认态）→ 点击进入聊天页。
     * 已知边界（如实登记）：过滤页签（全部/群聊等）同为可点文本，会话名恰与页签
     * 同文时可能误定位——既有 name 精确匹配口径内不可避免，不放宽。
     *
     * 每环节失败如实错误码：消息 Tab 缺失/搜索入口缺失=NODE_NOT_FOUND；
     * 搜索页未打开（输入框未现）/结果未命中=STEP_TIMEOUT；点击/输入被拒=ACTION_REJECTED。
     * **单发语义**：无重试循环，单次调用至多一次搜索动线（禁高频护栏由调用方
     * [openConversation] 的单步动作结构保证——单指令至多一次搜索兜底）。
     * 选择器族真机证据：local-private/evidence/session21/uitree-search-page.xml、
     * uitree-msg-home.xml（o7a）；g4-evidence/CALIB-STRUCTURES.json（5.0.13(84802)）。
     */
    fun openConversationViaSearch(
        rules: WeworkScreenRules,
        conversationName: String,
        timeouts: StepTimeouts = StepTimeouts(),
        stepId: String = "open-conversation-via-search",
        requireUniqueVisibleMatch: Boolean = false,
    ): PlanStep = PlanStep(
        id = stepId,
        description = "搜索兜底：回消息主页搜索「$conversationName」并点击结果进入聊天页",
    ) { driver ->
        val home = openMessageTab(rules).action(driver)
        if (home is StepOutcome.Failure) return@PlanStep home
        val entry = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "消息页搜索入口") {
            rules.find(it, WeworkSelectorIds.HOME_SEARCH_ENTRY)
                ?: rules.topBarSearchEntry(it)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.NODE_NOT_FOUND,
            "消息页搜索入口未出现（desc=「搜索，按钮」锚与 o6j/o70 顶栏结构兜底均未命中）",
        )
        if (!driver.click(entry)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "点击搜索入口被界面拒绝",
            )
        }
        val input = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "搜索页输入框") {
            rules.find(it, WeworkSelectorIds.SEARCH_INPUT)
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "搜索页输入框未在 ${timeouts.awaitNodeMs}ms 内出现（搜索页未打开？）",
        )
        if (!driver.click(input)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "聚焦搜索输入框被界面拒绝",
            )
        }
        if (!driver.inputText(input, conversationName)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "输入会话名被界面拒绝",
            )
        }
        var ambiguous = false
        val hit = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "搜索结果「$conversationName」") { root ->
            // G5 校准：结果行 ID 本轮无证据——按文本=会话名定位（精确匹配 TextView）。
            val matches = rules.findAllByText(root, conversationName)
                .filter { it.isVisibleToUser != false }
            if (requireUniqueVisibleMatch && matches.size > 1) {
                ambiguous = true
                root // Finish the wait immediately; this sentinel is never clicked.
            } else if (requireUniqueVisibleMatch) matches.singleOrNull() else matches.firstOrNull()
        } ?: return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "搜索结果未在 ${timeouts.awaitNodeMs}ms 内出现「$conversationName」（无结果或结果形态漂移）",
        )
        if (ambiguous) return@PlanStep StepOutcome.Failure(
            ExecutorErrorCodes.VERIFY_FAILED, "当前可见搜索结果不唯一；停止且不选择首项",
        )
        if (!driver.click(hit)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "点击搜索结果被界面拒绝",
            )
        }
        StepOutcome.Success
    }

    /**
     * 会话列表容器选择（rc1 遗留硬化收口）：先序找首个「可滚动**且含会话项**」的
     * 容器（rules.find 按 CONVERSATION_ITEM_NAME 探测子树）；无会话项命中时退回
     * 首个可滚动节点（旧口径兜底）。防先序更前的横幅/页签等无关可滚动容器劫持。
     */
    /**
     * 进会话前的首页确认（2026-11-29）：
     * - 已在首页（底栏「通讯录」Tab 可见）或当前页面本身就是带会话项的列表 → 不动（既有口径，零多余动作）；
     * - 主界面但不是消息页（通讯录/工作台…：Tab 栏在、会话项不在）→ 点底栏「消息」Tab 切回；
     * - 其它页面（企业抽屉、群设置页、聊天页、搜索页…）→ [ChatFlowSteps.goHome] 逐层返回；回不到首页 → 如实失败。
     * 真机树实证（2026-11-29）：抽屉打开时会话行与底栏 Tab 都不在树里（节点 99 vs 关闭时 207），所以「Tab 可见」
     * 本身就能把抽屉态判成「不在首页」；抽屉的容器节点关闭后仍常驻树中，**不能**用它的存在性判断抽屉是否打开。
     * 返回 null = 可以继续在本步定位会话。
     */
    internal fun ensureMessageHome(driver: UiDriver, rules: WeworkScreenRules): StepOutcome? {
        val root = driver.currentRoot() ?: return null
        val onConversationList = findConversationListContainer(root, rules)?.let {
            rules.find(it, WeworkSelectorIds.CONVERSATION_ITEM_NAME) != null
        } == true
        if (onConversationList) return null
        // 2026-11-29 真机：底栏 Tab 栏在所有主界面 Tab（消息/通讯录/工作台…）上都在——上一条指令停在通讯录页时，
        // 只看 Tab 栏会把它当成首页，直接找会话行必然失败（207 从通讯录页出发报「搜索结果未出现」）。
        // 主界面但不是消息页 → 点底栏「消息」Tab 切回来（不按返回：主界面上连按两次返回会退出企微）。
        rules.bottomBarTab(root, WeworkSelectorIds.CONTACTS_TAB)?.let {
            val messageTab = rules.bottomBarTab(root, WeworkSelectorIds.MESSAGE_TAB) ?: return null
            return clickOrReject(driver, messageTab, "「消息」Tab（主界面非消息页）").takeIf { it is StepOutcome.Failure }
        }
        return ChatFlowSteps.goHome(driver, rules).takeIf { it is StepOutcome.Failure }
    }

    /**
     * 读完归位（尽力而为）：查询类执行器读完页面后、**推送结果之前**调用——收抽屉/从群设置页回到消息列表。
     * 放在读取步内而不是计划末尾：查询指令的结果一推送，后续步在守卫驱动上容易被黏性拒绝静默吞掉
     * （2026-11-29 真机：506 末尾的归位步从未收起抽屉）。任何异常都不上抛，不影响已读到的结果。
     */
    fun returnHomeQuietly(driver: UiDriver, rules: WeworkScreenRules) {
        // 守卫驱动上单次返回可能被观测拒绝吞掉（2026-11-29 真机：同一包 506 的收抽屉时灵时不灵）——
        // 有界重试：最多两次返回，每次之后等页面稳定再看到没到家。中断（用户接管/会话失效）即停，不再导航。
        repeat(2) {
            if (Thread.currentThread().isInterrupted) return
            try {
                val outcome = ChatFlowSteps.goHome(driver, rules)
                if (outcome !is StepOutcome.Failure) return
                if (!driver.goBack()) return
                driver.sleep(600)
            } catch (_: Throwable) {
                // 归位是清理动作：异常不上抛、不影响结果
                try { driver.sleep(600) } catch (_: Throwable) {}
            }
        }
    }

    private fun findConversationListContainer(node: UiNode, rules: WeworkScreenRules): UiNode? {
        var firstScrollable: UiNode? = null
        fun visit(current: UiNode): UiNode? {
            if (current.isScrollable) {
                if (firstScrollable == null) firstScrollable = current
                if (rules.find(current, WeworkSelectorIds.CONVERSATION_ITEM_NAME) != null) return current
            }
            for (i in 0 until current.childCount) {
                current.childAt(i)?.let { child -> visit(child)?.let { return it } }
            }
            return null
        }
        return visit(node) ?: firstScrollable
    }

    /** 等待聊天页就绪（输入框出现）；超时 → STEP_TIMEOUT。 */
    fun awaitChatReady(
        rules: WeworkScreenRules,
        timeouts: StepTimeouts,
        what: String = "聊天页输入框",
    ): PlanStep = PlanStep(
        id = "await-chat-ready",
        description = "等待聊天页就绪（$what 出现，超时 ${timeouts.awaitNodeMs}ms）",
    ) { driver ->
        awaitSelector(driver, rules, timeouts, WeworkSelectorIds.CHAT_INPUT, what)
    }

    /**
     * 进入群设置页（207/225）。真机校准（2026-11-04）：企微当前版本点聊天页
     * 标题**不进**设置页，唯一入口是右上「更多」按钮（desc=「更多，按钮」）；
     * 「更多」未命中再回退点标题（旧版本语义兜底）。
     */
    fun openGroupSettings(
        rules: WeworkScreenRules,
        timeouts: StepTimeouts,
    ): PlanStep = PlanStep(
        id = "open-group-settings",
        description = "点击聊天页「更多」（回退：群名标题）进入群设置页",
    ) { driver ->
        val entry = driver.awaitNode(
            timeouts.awaitNodeMs, timeouts.pollMs, "聊天页群设置入口（更多/群名标题）",
        ) { root ->
            rules.find(root, WeworkSelectorIds.CHAT_MORE_ENTRY)
                ?: rules.find(root, WeworkSelectorIds.CHAT_TITLE)
        }
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "聊天页群设置入口未出现（更多按钮与群名标题均缺失）",
            )
        if (!driver.click(entry)) {
            return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.ACTION_REJECTED,
                "点击群设置入口被界面拒绝",
            )
        }
        // 审计（2026-12-01）：此前点完就返回，下一步在过渡态找行/容器——219 的滚动兜底因此一次也没滚过。
        // 等「群设置页」锚点出现（任一已知行/标题；夹具至少有「群公告」行）。真机 12-01 实证：紧接建群后
        // 「更多」受理却不导航（约一半）→ 补点一次再等。
        var settings = driver.awaitNode(timeouts.awaitNodeMs / 2, timeouts.pollMs, "群设置页") { root -> onGroupSettingsPage(root, rules) }
        if (settings == null && driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_MORE_ENTRY) } != null) {
            driver.currentRoot()?.let { rules.find(it, WeworkSelectorIds.CHAT_MORE_ENTRY) }?.let { again -> driver.click(again) }
            settings = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, "补点后的群设置页") { root -> onGroupSettingsPage(root, rules) }
        }
        settings ?: return@PlanStep StepOutcome.Failure(ExecutorErrorCodes.VERIFY_FAILED, "点「更多」（含补点一次）后未见群设置页")
        StepOutcome.Success
    }

    /** 群设置页锚点：任一已知行（群聊名称/群公告/群二维码/群管理）或「聊天信息」标题。 */
    fun onGroupSettingsPage(root: UiNode, rules: WeworkScreenRules): UiNode? =
        rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_NAME_TITLE)
            ?: rules.find(root, WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_ENTRY)
            ?: rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_QRCODE_ENTRY)
            ?: rules.find(root, WeworkSelectorIds.SETTINGS_GROUP_MANAGE_ENTRY)
            ?: rules.findTextContains(root, "聊天信息")

    /** 返回上一级界面（driver.goBack 真机=系统返回）。 */
    fun goBack(stepId: String = "go-back", what: String = "返回上一级"): PlanStep = PlanStep(
        id = stepId,
        description = what,
    ) { driver ->
        if (driver.goBack()) StepOutcome.Success
        else StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "系统返回被拒绝（$what）")
    }

    /**
     * 切换到底部「消息」Tab（501 会话定位入口，会话 10 对齐原版 goHome）；Tab 缺失 →
     * NODE_NOT_FOUND。G5 校准 2026-11-12：Tab 定位经 [WeworkScreenRules.bottomBarTab]
     * 以底栏容器限定（顶栏 o6j「消息」标题与 Tab 同文且可点，纯文本先序会误中标题）。
     */
    fun openMessageTab(rules: WeworkScreenRules): PlanStep = PlanStep(
        id = "open-message-tab",
        description = "切换到底部「消息」Tab",
    ) { driver ->
        val root = driver.currentRoot()
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "界面根节点不可得（无障碍服务未连接或前台无窗）",
            )
        val tab = rules.bottomBarTab(root, WeworkSelectorIds.MESSAGE_TAB)
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "「消息」Tab 缺失（底栏容器或标签未命中；当前不在主界面？）" +
                    (driver.mainRootSelectionDiagnostic?.let { " [$it]" } ?: ""),
            )
        clickOrReject(driver, tab, "「消息」Tab")
    }

    /** 切换到底部「通讯录」Tab（212/501/502 入口）；Tab 缺失 → NODE_NOT_FOUND（底栏容器限定同上）。 */
    fun openContactsTab(
        rules: WeworkScreenRules,
    ): PlanStep = PlanStep(
        id = "open-contacts-tab",
        description = "切换到底部「通讯录」Tab",
    ) { driver ->
        // 不在这里加「先回首页」：502 有一套精细的返回配速协议（FriendListEntryNavigationTest），
        // 从子页面出发的归位由 502 自己的 return-home 步负责（2026-11-29 试过在此回首页，打乱了该协议，已回退）。
        val tab = driver.currentRoot()
            ?.let { rules.bottomBarTab(it, WeworkSelectorIds.CONTACTS_TAB) }
            ?: return@PlanStep StepOutcome.Failure(
                ExecutorErrorCodes.NODE_NOT_FOUND,
                "「通讯录」Tab 缺失（底栏容器或标签未命中；当前不在主界面？）" +
                    (driver.mainRootSelectionDiagnostic?.let { " [$it]" } ?: ""),
            )
        clickOrReject(driver, tab, "「通讯录」Tab")
    }

    /** 通用：等待某选择器命中（null 返回即超时）。 */
    fun awaitSelector(
        driver: UiDriver,
        rules: WeworkScreenRules,
        timeouts: StepTimeouts,
        selectorId: String,
        what: String,
        onHit: (UiNode) -> StepOutcome = { StepOutcome.Success },
    ): StepOutcome {
        val node = driver.awaitNode(timeouts.awaitNodeMs, timeouts.pollMs, what) {
            rules.find(it, selectorId)
        } ?: return StepOutcome.Failure(
            ExecutorErrorCodes.STEP_TIMEOUT,
            "等待「$what」超时（${timeouts.awaitNodeMs}ms）",
        )
        return onHit(node)
    }

    /** 点击或报 ACTION_REJECTED（多执行器共用的小工具）。 */
    fun clickOrReject(driver: UiDriver, node: UiNode, what: String): StepOutcome =
        if (driver.click(node)) {
            StepOutcome.Success
        } else {
            StepOutcome.Failure(ExecutorErrorCodes.ACTION_REJECTED, "点击$what 被界面拒绝")
        }

    /**
     * 点最近可点祖先（2026-11-30 真机实证：企微的菜单项/成员行/设置行多为不可点文字，可点的是外层容器；
     * 对文字节点 ACTION_CLICK 可能返回 true 却不导航，或在网格重排瞬间落到相邻格子）。最多上溯 6 层；本身就可点则直接点。
     */
    fun clickViaAncestor(driver: UiDriver, node: UiNode, what: String, maxHops: Int = 6): StepOutcome {
        var target = node
        var hops = 0
        while (!target.isClickable && hops < maxHops) {
            target = target.parent ?: break
            hops += 1
        }
        return clickOrReject(driver, target, what)
    }
}
