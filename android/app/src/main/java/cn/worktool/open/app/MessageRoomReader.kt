package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode

/**
 * D-prep（CALIBRATION-READINESS 路径 D 离线先行骨架，SYSTEM-ACCEPTANCE-PLAN P1）：
 * readRoom 纯函数组件——输入脱敏结构描述（[RoomPageStructure]），输出会话显示标题
 * + 七类拒绝原因（[RoomReadRejection]）。
 *
 * 消费方式对齐 [MessageCollectionProfiles]：生产侧 `ApprovedMessageTextProfile.readRoom`
 * 形状为 `(UiNode)->RoomReadResult.Verified?`（null=Unverified conversation），且在消息正文遍历前
 * 被调用两次（事件窗校验后一次、发布前窗口/房间稳定性复查一次）。本骨架把 null 细化为
 * 七类拒绝（计划 D：自己/系统/媒体/加载/窗口切换/scope 不明/无可采行），CALIBRATION-C 步骤 C 的
 * 真实脱敏树到达后仅替换 [RoomPageStructure] 中的结构常数，同一测试骨架复用。
 *
 * 范围纪律：输出只能是 display_title_class（显示标题类，按类包含当前与未来同名房间，
 * 见 MessageCaptureApproval 注释），绝不把 viewIdResourceName/contentDescription 等
 * 唯一身份字段**当作身份**——不伪造唯一身份。校准描述给出 displayTitleId 时，资源 ID 只用于
 * **定位**标题节点（2026-11-26：真实页面里标题的父节点是通用容器类，按类名选不出），会话身份仍只取
 * 该节点的显示文本。
 *
 * TODO(CALIBRATION-C)：本文件全部结构常数为合成草稿（SYNTHETIC_UNCALIBRATED），
 * 待 CALIBRATION-C 步骤 C 的真实脱敏树替换；assets/message-text-original-profile.json
 * 现状 status=uncalibrated-production-disabled，仅含源方法哈希，不含结构常数。
 */
internal enum class RoomReadRejection {
    /** 自己：行首非入站标记类（外发方向行，仅收件方向在校准范围内）——该行跳过。 */
    OUTGOING_ROW,

    /** 系统：行结构非会话气泡行（无唯一气泡外层/缺发送者结构，如系统提示、时间分隔行）——该行跳过。 */
    SYSTEM_ROW,

    /** 媒体：正文区内出现媒体类节点（非纯文本正文）——该行跳过。 */
    MEDIA_ROW,

    /** 加载：页面含进度指示或标题为占位文本 → 整页拒绝；正文为占位文本 → 该行跳过。 */
    LOADING_TREE,

    /** 窗口切换：根包名/窗口号缺失或与校准常量/注入期望不符（非消息页窗口）。 */
    WINDOW_MISMATCH,

    /** scope 不明：display_title_class 无法唯一确立（标题缺失/歧义/空白/超预算、列表缺失或歧义、遍历预算超出）。 */
    SCOPE_UNCLEAR,

    /** 页面上没有可采的入向纯文本行（其余行都是出向/系统/媒体/仍在加载，已逐行跳过）——不产出。 */
    NO_INCOMING_ROW,
}

/**
 * readRoom 结果：Verified 携带 [VerifiedRoom]（仅显示标题类+roomType）与**可采的入向纯文本行**
 * （出向/系统/媒体/加载中的行已被逐行跳过，不在 rows 里）；Rejected 携带七类原因与诊断细节。
 */
internal sealed interface RoomReadResult {
    data class Verified(val room: VerifiedRoom, val rows: List<UiNode>) : RoomReadResult
    data class Rejected(val reason: RoomReadRejection, val detail: String = "") : RoomReadResult
}

/**
 * 脱敏结构描述（无任何真实私人数据；只有类名/深度/方向标记/预算常量）。
 * TODO(CALIBRATION-C)：每个字段都是校准点，待 CALIBRATION-C 步骤 C 的真实脱敏树替换。
 */
internal data class RoomPageStructure(
    /** 根包名常量（窗口切换判定的一部分）。 */
    val expectedPackageName: String,
    /** 消息列表容器类。 */
    val listClass: String,
    /** 行气泡外层容器类（每行必须恰一个）。 */
    val bubbleContainerClass: String,
    /** 入站方向标记：气泡外层首子节点类（AI/机器人行 = 发送者头部；真人行见 [inboundAvatarClass]）。 */
    val inboundMarkerClass: String,
    /** 正文容器类。 */
    val bodyContainerClass: String,
    /** 正文容器相对气泡外层的深度。 */
    val bodyDepth: Int,
    /** 正文区媒体类节点（出现即该行跳过）。 */
    val mediaClass: String,
    /** 加载指示类（任意位置出现即“加载”拒绝）。 */
    val loadingClass: String,
    /** 发送者结构类（行内必须出现，缺失归“系统”行）。 */
    val senderStructureClass: String,
    /** 标题栏容器类（标题深度-1 处必须恰一个）。 */
    val titleBarContainerClass: String,
    /** display_title_class：标题节点类（只能读其 text，不得读身份字段）。 */
    val displayTitleClass: String,
    /** 标题节点距根深度。 */
    val titleDepth: Int,
    /** 校准 roomType（1..4，与 MessageCaptureApproval.roomType 同域）。 */
    val roomType: Int,
    /** 显示标题 UTF-8 预算（与 MessageCollectionProfiles 的 title 1024 预算对齐）。 */
    val titleUtf8Budget: Int,
    /** 占位标题/正文文本集合（标题为占位 → 整页拒绝；正文为占位 → 该行跳过）。 */
    val placeholderTexts: Set<String>,
    /** 行数预算上限。 */
    val maxRows: Int,
    /** 遍历深度预算。 */
    val maxDepth: Int,
    /** 遍历节点数预算。 */
    val maxNodes: Int,
    /** 单节点子节点数预算。 */
    val maxChildren: Int,
    /**
     * 标题节点的资源 ID 后缀（校准自真实页面；null = 沿用「容器类 + 深度」的合成草稿规则）。
     * 2026-11-26 真机净化夹具（企微 5.0.13 群聊页）：标题 TextView(o6j) 在深度 11，其直接父节点是
     * LinearLayout——但同一深度同类有 3 个，「类名 + 深度」选不出它。ID **只用来定位节点**，
     * 会话身份仍然只取该节点的显示文本（display_title_class），不读任何身份字段。
     */
    val displayTitleId: String? = null,
    /**
     * 会话窗口事件的识别（2026-11-28 真机实证）：提取器预筛只认「类名 ∈ 会话 Activity」的窗口状态事件；
     * 但 MIUI/Android 12 上的企微 5.0.13 发出的 TYPE_WINDOW_STATE_CHANGED 携带的是 android.widget.FrameLayout，
     * 按类名预筛会让采集永不触发（真机事件画像：FrameLayout/32×4，无一携带 Activity 类名）。
     * true = 触发源改为「窗口状态事件（32，只看来源包）」或「校准的消息列表容器（[listClass]）的内容变化事件（2048）」；
     * 两者都先过「事件所属窗口是当前激活+获焦应用窗口」的元数据预检，再由窗口守卫与页面标题范围校验把关。
     * 2026-11-28 真机窗口清单：企微会话页有两个应用窗口（会话窗口 + 右缘侧栏把手），唯一的 FrameLayout/32
     * 来自把手窗口（非激活），会话窗口自己不发窗口状态事件；列表容器的 2048 事件才是可靠触发。
     */
    val windowStateEventIgnoresClass: Boolean = false,
    /**
     * 类名不可信时已知「不是会话页面」的窗口类名短名（排除集）。2026-11-28 真机实证:把企微拉到前台时,
     * 首页 WwMainActivity 的窗口状态事件(32、窗口激活)先到并通过预检,占掉一次性快照额度后读取时
     * 「消息列表数目=0」,随后聊天页的列表事件全部 no-open-attempt——能否采到取决于事件时序。
     * 排除集里的事件按噪声跳过,不占额度。默认空集。
     */
    val nonConversationWindowClasses: Set<String> = emptySet(),
    /**
     * 带头像的入向行（真人消息）：气泡外层首子节点是该类（头像 ImageView）时也判入向。
     * 2026-11-27 真机样本实证：企微 5.0.13 的真人行 = [头像, 内容列(发送者头部, 正文), 空尾]，
     * 与机器人行（[发送者头部, 正文]，无头像）不同；只认 [inboundMarkerClass] 会把真人行当成出向行跳过。
     * null = 不认这种骨架（合成/旧校准的默认，行为不变）。出向行的头像恒在行末，且没有发送者结构，不会被放进来。
     */
    val inboundAvatarClass: String? = null,
    /**
     * 带头像入向行的正文容器相对气泡外层的深度（真人行为 3）。[inboundAvatarClass] 非空时必须一并校准，
     * 否则这类行按「正文容器≠1」跳过。
     */
    val bodyDepthWithAvatar: Int? = null,
) {
    companion object {
        /**
         * 合成草稿常量（仅用于离线测试骨架；绝不进入生产注册表）。
         * TODO(CALIBRATION-C)：待 CALIBRATION-C 步骤 C 的真实脱敏树替换——
         * 尤其 listClass 是否含 RecyclerView、titleDepth/bodyDepth、占位文本集。
         */
        val SYNTHETIC_UNCALIBRATED: RoomPageStructure = RoomPageStructure(
            expectedPackageName = "com.tencent.wework",
            listClass = "android.widget.ListView",
            bubbleContainerClass = "android.widget.RelativeLayout",
            inboundMarkerClass = "android.widget.ImageView",
            bodyContainerClass = "android.widget.RelativeLayout",
            bodyDepth = 2,
            mediaClass = "android.widget.ImageView",
            loadingClass = "android.widget.ProgressBar",
            senderStructureClass = "android.view.ViewGroup",
            titleBarContainerClass = "android.widget.LinearLayout",
            displayTitleClass = "android.widget.TextView",
            titleDepth = 2,
            roomType = 1,
            titleUtf8Budget = 1024,
            placeholderTexts = setOf("解析中"),
            maxRows = 100,
            maxDepth = 20,
            maxNodes = 4096,
            maxChildren = 200,
        )
    }
}

/** readRoom 纯函数组件。只读树，绝不执行动作、绝不读身份字段。 */
internal object MessageRoomReader {

    /**
     * 读取会话显示标题。检查顺序固定以保证拒绝原因可复现：
     * 窗口切换 → 加载（进度指示） → 标题 scope → 逐行筛选（自己/系统/媒体/加载中的行跳过）。
     * 先确认同意范围，再读取行内容。返回 [RoomReadResult.Verified] 仅当
     * 页级结构常数匹配、标题唯一确立、且至少有一行入向纯文本。
     *
     * @param expectedWindowId 注入期望窗口号（对应生产侧 event.windowId==root.windowId 检查；null=不检查）。
     */
    fun readRoom(
        root: UiNode,
        spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED,
        expectedWindowId: Int? = null,
        expectedRoom: VerifiedRoom? = null,
    ): RoomReadResult {
        if (root.packageName != spec.expectedPackageName || root.windowId == null ||
            (expectedWindowId != null && root.windowId != expectedWindowId)
        ) return RoomReadResult.Rejected(RoomReadRejection.WINDOW_MISMATCH, "根包名/窗口号与校准常量不符")
        val nodes = walk(root, spec)
            ?: return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "遍历预算超出")
        if (nodes.any { it.first.className == spec.loadingClass })
            return RoomReadResult.Rejected(RoomReadRejection.LOADING_TREE, "页面含加载指示节点")
        val lists = nodes.filter { it.first.className == spec.listClass }
        if (lists.size != 1)
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "消息列表数目=${lists.size}")
        val list = lists.single().first
        val rowCount = list.childCount
        if (rowCount !in 1..spec.maxRows)
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "行数=$rowCount 超出 1..${spec.maxRows}")
        val rows = children(list)
        if (rows.size != rowCount)
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "消息行无法完整读取")
        // 重复行保留：候选按节点逐个收集，绝不做文本去重（去重会把“重复同名候选”伪装成唯一）。
        val candidates = nodes.filter {
            it.second == spec.titleDepth && it.first.className == spec.displayTitleClass
        }
        val titleNode: UiNode = if (spec.displayTitleId != null) {
            // 校准自真实页面：按（深度、类、资源 ID 后缀）定位，必须恰一个；ID 只用于定位，不读作身份。
            val idSuffix = "/${spec.displayTitleId}"
            val byId = candidates.filter { it.first.viewIdResourceName?.endsWith(idSuffix) == true }
            if (byId.size != 1)
                return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题候选=${byId.size}（按校准 ID 定位）")
            byId.single().first
        } else {
            val containers = nodes.filter {
                it.second == spec.titleDepth - 1 && it.first.className == spec.titleBarContainerClass
            }
            if (containers.size != 1 || candidates.isEmpty())
                return RoomReadResult.Rejected(
                    RoomReadRejection.SCOPE_UNCLEAR,
                    "标题结构缺失（容器=${containers.size} 候选=${candidates.size}）",
                )
            if (candidates.size > 1)
                return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题候选=${candidates.size}（保留重复，不去重）")
            children(containers.single().first).filter { it.className == spec.displayTitleClass }.singleOrNull()
                ?: return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题节点不属于校准标题栏")
        }
        val title = titleNode.text
        if (title.isNullOrBlank())
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题空白")
        if (title in spec.placeholderTexts)
            return RoomReadResult.Rejected(RoomReadRejection.LOADING_TREE, "标题为占位文本")
        if (!withinUtf8(title, spec.titleUtf8Budget))
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题超出 UTF-8 预算 ${spec.titleUtf8Budget}")
        val room = VerifiedRoom(title, spec.roomType)
        if (expectedRoom != null && room != expectedRoom)
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "当前会话不在同意范围")
        // 逐行处理（2026-11-27，产品所有者采纳的建议）：真实群聊页几乎总是混合的——出向消息、
        // 时间分隔/系统卡片、富内容回复与入向纯文本并存。旧规则是「任一行不是入向纯文本就整页拒绝」，
        // 真实页面上采集因此基本不会触发。现在：页面上只要存在入向纯文本行就采集，其余行跳过不采。
        // 这在批准范围（「可见入向文本快照」）之内，只会少采、不会多采；页级检查（窗口/加载指示/
        // 唯一列表/行数/标题）保持不变。一条可采行都没有 → NO_INCOMING_ROW，不产出。
        // 两个判定缺一不可：verifyRow 做读取器自己的结构检查（含行内嵌套列表）；tryParseRow 保证解析器
        // 一定能解析该行（正文非空且有文本、发送者有名字、行头唯一、子节点可读）。只用其中一个，
        // 就会出现「读取器放行、解析器抛异常」的行，异常在上层被吞 → 整页不产出（2026-11-27 独立审计发现）。
        val capturable = rows.filter {
            verifyRow(it, spec) == null && OriginalApkTextTreeProfile.tryParseRow(it, spec) != null
        }
        if (capturable.isEmpty()) {
            return RoomReadResult.Rejected(
                RoomReadRejection.NO_INCOMING_ROW,
                "页面上没有入向纯文本行（共 ${rows.size} 行，已逐行跳过）",
            )
        }
        return RoomReadResult.Verified(room, capturable)
    }

/**
 * 生产读取器：折叠为 null 的契约不变（[RoomReadResult.Rejected] → null），但记下最近一次被拒的原因
 * （拒绝枚举 + 固定说明，不含任何页面内容），供采集诊断在「Unverified conversation」处指明是哪一条校验不过。
 * 2026-11-28 补：此前提取器只能报「未校验的会话」，真机现场无从判断是标题、加载指示还是行结构。
 */
internal class ApprovedRoomReader(
    private val spec: RoomPageStructure,
    private val expectedRoom: VerifiedRoom?,
) : (UiNode) -> RoomReadResult.Verified? {
    @Volatile var lastRejection: String? = null
        private set
    override fun invoke(root: UiNode): RoomReadResult.Verified? = when (val result = MessageRoomReader.readRoom(root, spec, expectedRoom = expectedRoom)) {
        is RoomReadResult.Verified -> { lastRejection = null; result }
        is RoomReadResult.Rejected -> { lastRejection = "${result.reason}: ${result.detail}"; null }
    }
}

    /** 仅测试桥（F-6）：命名即警示；生产路径用 asApprovedReadRoom(spec)（含未校准 require 守卫）。 */
    fun asApprovedReadRoomForTest(
        spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED,
    ): (UiNode) -> VerifiedRoom? = { root -> (readRoom(root, spec) as? RoomReadResult.Verified)?.room }

    fun asApprovedReadRoom(
        spec: RoomPageStructure,
        expectedRoom: VerifiedRoom? = null,
    ): ApprovedRoomReader {
        require(spec != RoomPageStructure.SYNTHETIC_UNCALIBRATED) {
            "未校准合成 RoomPageStructure 禁止用于生产 readRoom（须传入 CALIBRATION-C/D 批准结构）"
        }
        // Rejecting a known synthetic value is not evidence of calibration. The caller must
        // independently bind real page/reader evidence and approval; production remains disabled.
        return ApprovedRoomReader(spec, expectedRoom)
    }

    /** 行校验：返回 null=该行是可采的入向纯文本行；否则返回该行被跳过的原因。 */
    private fun verifyRow(row: UiNode, spec: RoomPageStructure): RoomReadResult.Rejected? {
        val outers = children(row).filter { it.className == spec.bubbleContainerClass }
        if (outers.size != 1)
            return RoomReadResult.Rejected(RoomReadRejection.SYSTEM_ROW, "行气泡外层数=${outers.size}")
        val outer = outers.first()
        // 方向与正文定位走解析器的同一组函数（2026-11-27 第二轮审计的教训：两处各写一份必然漂移）。
        val avatarInbound = OriginalApkTextTreeProfile.inboundKind(outer, spec)
            ?: return RoomReadResult.Rejected(RoomReadRejection.OUTGOING_ROW, "行首非入站标记")
        val rowNodes = descendants(row)
        if (rowNodes.any { OriginalApkTextTreeProfile.supportsList(it.className) })
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "获准行内存在嵌套列表")
        // 发送者结构：气泡外层内有则取它（真实页面两种骨架都在外层内，不会被时间头里的裸 ViewGroup 误导——
        // 2026-11-28 独立审计 L3）；合成草稿结构放在行的直接子节点上，保留整行存在性检查作为回退。
        if (descendants(outer).none { it.className == spec.senderStructureClass } && children(row).none { it.className == spec.senderStructureClass })
            return RoomReadResult.Rejected(RoomReadRejection.SYSTEM_ROW, "缺发送者结构")
        val body = OriginalApkTextTreeProfile.bodyContainer(outer, spec, avatarInbound)
            ?: return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "正文容器≠1")
        val bodyNodes = descendants(body)
        if (bodyNodes.any { it.className == spec.mediaClass })
            return RoomReadResult.Rejected(RoomReadRejection.MEDIA_ROW, "正文含媒体节点")
        // 不可达分支（防御）：页级检查已保证整棵树没有加载指示类节点，先于逐行。
        if (bodyNodes.any { it.className == spec.loadingClass })
            return RoomReadResult.Rejected(RoomReadRejection.LOADING_TREE, "正文含加载指示")
        val textNodes = bodyNodes.filter { it.className == spec.displayTitleClass }
        if (textNodes.size != 1)
            return RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "正文文本节点数=${textNodes.size}")
        val text = textNodes.first().text
        if (text != null && text in spec.placeholderTexts)
            return RoomReadResult.Rejected(RoomReadRejection.LOADING_TREE, "正文为占位文本")
        return null
    }

    /** 预算内收集 (节点,深度)；预算超出返回 null（scope 不明——无法在预算内确立任何 scope）。 */
    private fun walk(root: UiNode, spec: RoomPageStructure): List<Pair<UiNode, Int>>? {
        val out = mutableListOf<Pair<UiNode, Int>>()
        fun visit(node: UiNode, depth: Int): Boolean {
            if (depth > spec.maxDepth || out.size >= spec.maxNodes || node.childCount > spec.maxChildren) return false
            out += node to depth
            for (child in children(node)) if (!visit(child, depth + 1)) return false
            return true
        }
        return if (visit(root, 0)) out else null
    }

    private fun children(node: UiNode): List<UiNode> =
        (0 until node.childCount).mapNotNull { node.childAt(it) }

    private fun descendants(root: UiNode): List<UiNode> {
        val out = mutableListOf<UiNode>()
        fun visit(node: UiNode) { out += node; children(node).forEach { visit(it) } }
        visit(root); return out
    }

    /** 与 MessageCollectionProfiles.withinUtf8 同语义：字符数与 UTF-8 字节数都不得超预算。 */
    private fun withinUtf8(value: String, max: Int) =
        value.length <= max && value.toByteArray(Charsets.UTF_8).size <= max
}
