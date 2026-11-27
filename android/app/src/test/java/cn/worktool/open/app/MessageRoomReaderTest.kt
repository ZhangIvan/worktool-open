package cn.worktool.open.app

import cn.worktool.open.core.accessibility.json.Json
import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import org.junit.Assert.*
import org.junit.Test

/**
 * D-prep 离线测试骨架（CALIBRATION-READINESS 路径 D，SYSTEM-ACCEPTANCE-PLAN P1）。
 * 全部为合成结构——绝不使用真实私人数据；结构常数取
 * [RoomPageStructure.SYNTHETIC_UNCALIBRATED]。
 * TODO(CALIBRATION-C)：待 CALIBRATION-C 步骤 C 的真实脱敏树替换结构常数后，
 * 本测试骨架原样复跑（仅换 [RoomPageStructure] 注入）。
 */
class MessageRoomReaderTest {

    private class Node(
        override val className: String,
        override val text: String? = null,
        override val viewIdResourceName: String? = null,
        override val contentDescription: String? = null,
        override val packageName: String = "com.tencent.wework",
        override val windowId: Int? = 7,
        val children: MutableList<Node> = mutableListOf(),
    ) : UiNode {
        override val isClickable = false; override val isScrollable = false; override val isEditable = false
        override val childCount get() = children.size
        override val bounds = NodeRect(0, 0, 10, 10)
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean =
            error("Room reader must never act on the tree")
    }

    private fun node(cls: String, vararg children: Node) = Node(cls, children = children.toMutableList())

    /** 合成会话行（结构常数值与 SYNTHETIC_UNCALIBRATED 对齐；不含任何真实数据）。 */
    private fun row(
        content: String = "synthetic-text",
        outgoing: Boolean = false,
        media: Boolean = false,
        loading: Boolean = false,
        withSender: Boolean = true,
        bubble: Boolean = true,
    ): Node {
        val body = node("android.widget.RelativeLayout", Node("android.widget.TextView", content))
        if (media) body.children += Node("android.widget.ImageView")
        if (loading) body.children += Node("android.widget.ProgressBar")
        val first = Node(if (outgoing) "android.widget.TextView" else "android.widget.ImageView")
        val outer = node("android.widget.RelativeLayout", first, node("android.widget.FrameLayout", body))
        val row = node("android.widget.FrameLayout")
        if (withSender) row.children += node("android.view.ViewGroup", Node("android.widget.TextView", "synthetic-sender"))
        if (bubble) row.children += outer
        return row
    }

    /** 合成会话页：根(0) → 标题栏(1)→标题(2)；内容(1)→列表(2)→行(3)。 */
    private fun page(
        title: String? = "synthetic-room-title",
        rows: List<Node> = listOf(row()),
        titleBarClass: String = "android.widget.LinearLayout",
        duplicateTitle: Boolean = false,
        listClass: String = "android.widget.ListView",
        secondList: Boolean = false,
        packageName: String = "com.tencent.wework",
        windowId: Int? = 7,
        loadingNode: Boolean = false,
    ): Node {
        val titleBar = node(titleBarClass, Node(
            "android.widget.TextView", title,
            viewIdResourceName = "com.tencent.wework:id/synthetic_unique_identity_must_be_ignored",
            contentDescription = "synthetic-identity-must-be-ignored",
        ))
        if (duplicateTitle) titleBar.children += Node("android.widget.TextView", title)
        val list = Node(listClass, children = rows.toMutableList())
        val content = node("android.widget.FrameLayout", list)
        if (secondList) content.children += Node("android.widget.ListView")
        val rootChildren = mutableListOf(titleBar, content)
        if (loadingNode) rootChildren += Node("android.widget.ProgressBar")
        return Node("android.widget.FrameLayout", packageName = packageName, windowId = windowId,
            children = rootChildren)
    }

    private fun rejected(root: UiNode, expected: RoomReadRejection, expectedWindowId: Int? = null) {
        val result = MessageRoomReader.readRoom(root, expectedWindowId = expectedWindowId)
        assertTrue("expected $expected but was $result",
            result is RoomReadResult.Rejected && result.reason == expected)
    }

    @Test fun positivePageVerifiesDisplayTitleClassWithoutForgingIdentity() {
        val spec = RoomPageStructure.SYNTHETIC_UNCALIBRATED
        val result = MessageRoomReader.readRoom(page(), spec) as RoomReadResult.Verified
        assertEquals(VerifiedRoom("synthetic-room-title", spec.roomType), result.room)
        // 只读 display_title_class 文本：唯一性 id/contentDescription 必须被忽略；重复读取结果稳定。
        assertEquals((MessageRoomReader.readRoom(page(), spec) as RoomReadResult.Verified).room, result.room)
        assertEquals(
            VerifiedRoom("synthetic-room-title", 3),
            (MessageRoomReader.readRoom(page(), spec.copy(roomType = 3)) as RoomReadResult.Verified).room,
        )
    }

    // 2026-11-27 语义：行级问题（出向/系统/媒体/加载中/占位正文）= 跳过该行；页级问题仍然整页拒绝。
    @Test fun outgoingRowsAreSkippedAndOnlyIncomingRowsAreCaptured() {
        rejected(page(rows = listOf(row(outgoing = true))), RoomReadRejection.NO_INCOMING_ROW)
        // 同文本 received+outgoing 混排：外发行被跳过，入向行保留（不做内容去重）。
        val mixed = MessageRoomReader.readRoom(page(rows = listOf(row("dup"), row("dup", outgoing = true))))
        assertEquals(1, (mixed as RoomReadResult.Verified).rows.size)
    }

    @Test fun mixedRealisticPageKeepsOnlyIncomingPlainTextRows() {
        // 真实群聊页的缩影：时间分隔 + 出向 + 入向纯文本 + 入向富内容 + 系统卡片 + 入向纯文本。
        val result = MessageRoomReader.readRoom(page(rows = listOf(
            node("android.widget.LinearLayout", Node("android.widget.TextView", "10:20")),
            row(outgoing = true),
            row("first-incoming"),
            row("rich", media = true),
            node("android.widget.LinearLayout", Node("android.widget.TextView", "synthetic-notice")),
            row("second-incoming"),
        ))) as RoomReadResult.Verified
        assertEquals(VerifiedRoom("synthetic-room-title", RoomPageStructure.SYNTHETIC_UNCALIBRATED.roomType), result.room)
        assertEquals(2, result.rows.size)
        // 行顺序保持页面顺序；保留的是入向纯文本那两行（按正文文本识别）。
        val texts = result.rows.map { r -> textOf(r) }
        assertEquals(listOf("first-incoming", "second-incoming"), texts)
    }

    /** 合成行骨架：行 → [发送者结构] + 气泡外层 → [首子节点, 包着正文的 FrameLayout] → TextView。 */
    private fun textOf(row: UiNode): String? {
        val outer = row.childAt(row.childCount - 1)!!
        val body = outer.childAt(outer.childCount - 1)!!.childAt(0)!!
        return (0 until body.childCount).mapNotNull { body.childAt(it) }.first { it.className == "android.widget.TextView" }.text
    }

    @Test fun systemRowStructuresAreRejected() {
        // 无气泡外层（系统提示/时间分隔行结构）。
        rejected(page(rows = listOf(node("android.widget.LinearLayout", Node("android.widget.TextView", "synthetic-notice")))),
            RoomReadRejection.NO_INCOMING_ROW)
        // 有气泡但缺发送者结构。
        rejected(page(rows = listOf(row(withSender = false))), RoomReadRejection.NO_INCOMING_ROW)
    }

    @Test fun mediaRowsAreRejected() {
        rejected(page(rows = listOf(row(media = true))), RoomReadRejection.NO_INCOMING_ROW)
    }

    @Test fun loadingPageAndPlaceholderTextsAreRejected() {
        rejected(page(loadingNode = true), RoomReadRejection.LOADING_TREE)
        rejected(page(rows = listOf(row(loading = true))), RoomReadRejection.LOADING_TREE) // 加载指示出现在任何位置都先于逐行被拒
        rejected(page(title = "解析中"), RoomReadRejection.LOADING_TREE)
        rejected(page(rows = listOf(row(content = "解析中"))), RoomReadRejection.NO_INCOMING_ROW) // 行级：跳过
    }

    @Test fun windowSwitchIsRejected() {
        rejected(page(packageName = "com.android.launcher"), RoomReadRejection.WINDOW_MISMATCH)
        rejected(page(windowId = null), RoomReadRejection.WINDOW_MISMATCH)
        rejected(page(), RoomReadRejection.WINDOW_MISMATCH, expectedWindowId = 8) // 注入期望窗口号不符 → 窗口切换
        // 同窗号注入必须通过（正交断言）。
        assertTrue(MessageRoomReader.readRoom(page(), expectedWindowId = 7) is RoomReadResult.Verified)
    }

    @Test fun unclearScopeVariantsAreRejected() {
        rejected(page(titleBarClass = "android.widget.Toolbar"), RoomReadRejection.SCOPE_UNCLEAR) // 标题栏容器缺失
        rejected(page(duplicateTitle = true), RoomReadRejection.SCOPE_UNCLEAR) // 重复标题候选（同文本）
        rejected(page(title = ""), RoomReadRejection.SCOPE_UNCLEAR) // 空白标题
        rejected(page(listClass = "androidx.recyclerview.widget.RecyclerView"), RoomReadRejection.SCOPE_UNCLEAR) // 0 个校准列表
        rejected(page(secondList = true), RoomReadRejection.SCOPE_UNCLEAR) // 2 个列表，scope 歧义
        var deep = node("android.widget.FrameLayout")
        repeat(25) { deep = node("android.widget.FrameLayout", deep) }
        rejected(deep, RoomReadRejection.SCOPE_UNCLEAR) // 深度预算超出
        rejected(page(rows = emptyList()), RoomReadRejection.SCOPE_UNCLEAR) // 空列表无法确立方向 scope
    }

    @Test fun duplicateRowsAreRetainedAndEachRowIsChecked() {
        // 三份相同合法行全部保留并逐行校验 → 仍可确立显示标题。
        val duplicated = page(rows = List(3) { row() })
        assertEquals(
            VerifiedRoom("synthetic-room-title", RoomPageStructure.SYNTHETIC_UNCALIBRATED.roomType),
            (MessageRoomReader.readRoom(duplicated) as RoomReadResult.Verified).room,
        )
        // 重复标题候选按节点保留（不做文本去重，去重会伪装唯一性）→ scope 不明。
        rejected(page(duplicateTitle = true), RoomReadRejection.SCOPE_UNCLEAR)
    }

    // 审计补测（2026-11-27）：读取器结构检查能过、解析器却会拒绝的行必须被跳过，不能让整页丢失。
    @Test fun rowsTheParserWouldRejectAreSkippedNotFatal() {
        fun bodyOf(r: Node): Node = r.children.last().children[1].children[0]
        val cases = listOf(
            "blank" to row(content = ""),                                                  // 正文空白
            "noText" to row().also { bodyOf(it).children[0] = Node("android.widget.TextView", null) },   // 正文节点无文本
            "noName" to node("android.widget.FrameLayout").also { r ->                       // 发送者结构里没有文本
                r.children += node("android.view.ViewGroup")
                r.children += row().children.last()
            },
            "nestedList" to row().also { bodyOf(it).children += Node("androidx.recyclerview.widget.RecyclerView") },
            "twoBodies" to row().also { r -> r.children.last().children[1].children += node("android.widget.RelativeLayout", Node("android.widget.TextView", "x")) },
            "twoTexts" to row().also { bodyOf(it).children += Node("android.widget.TextView", "second") },
            "manyNames" to row().also { r -> repeat(17) { r.children[0].children += Node("android.widget.TextView", "n") } },
        )
        for ((name, bad) in cases) {
            val alone = MessageRoomReader.readRoom(page(rows = listOf(bad)))
            assertTrue("$name 单独一页应无可采行: $alone",
                alone is RoomReadResult.Rejected && alone.reason == RoomReadRejection.NO_INCOMING_ROW)
            val mixed = MessageRoomReader.readRoom(page(rows = listOf(row("ok"), bad)))
            assertTrue("$name 与正常行混排应只采正常行: $mixed", mixed is RoomReadResult.Verified && mixed.rows.size == 1)
            // 被保留的行必须真的能被解析（过滤与解析同一判定）。
            assertEquals(1, OriginalApkTextTreeProfile.parseVerifiedRows((mixed as RoomReadResult.Verified).rows).size)
        }
    }

    @Test fun utf8BudgetBoundariesForDisplayTitle() {
        assertTrue(MessageRoomReader.readRoom(page(title = "a".repeat(1024))) is RoomReadResult.Verified) // 1024 字符/字节边界通过
        assertTrue(MessageRoomReader.readRoom(page(title = "中".repeat(341) + "a")) is RoomReadResult.Verified) // 1024 UTF-8 字节边界通过
        rejected(page(title = "a".repeat(1025)), RoomReadRejection.SCOPE_UNCLEAR) // 字符数超预算
        rejected(page(title = "中".repeat(342)), RoomReadRejection.SCOPE_UNCLEAR) // 1026 字节超预算
    }

    @Test fun bridgeMatchesApprovedProfileReadRoomContract() {
        val readRoom = MessageRoomReader.asApprovedReadRoomForTest()
        assertEquals(VerifiedRoom("synthetic-room-title", 1), readRoom(page()))
        assertNull(readRoom(page(rows = listOf(row(outgoing = true)))))
        assertNull(readRoom(page(loadingNode = true)))
    }

    /** TODO(CALIBRATION-C)：校准落地（status 翻转+结构常数入 profile）时随 CALIBRATION-C 更新本断言。 */
    @Test fun descriptorAssetStaysUncalibratedUntilCalibrationC() {
        val bytes = java.io.File("src/main/assets/message-text-original-profile.json").readBytes()
        val descriptor = Json.parse(bytes.toString(Charsets.UTF_8)) as cn.worktool.open.core.accessibility.json.JsonValue.JsonObject
        assertEquals("original-apk-received-text-subset-v1", descriptor.string("algorithm"))
        assertEquals("uncalibrated-production-disabled", descriptor.string("status"))
        val sources = descriptor.obj("sources")!!
        assertEquals(setOf("j2.w.A_F", "r3.e0.z"), sources.fields.keys)
        for (hash in sources.fields.values) {
            val value = (hash as cn.worktool.open.core.accessibility.json.JsonValue.JsonString).value
            assertTrue(Regex("[0-9a-f]{64}").matches(value))
            assertTrue(value.any { it != value.first() }) // 非占位（非单字符重复）
        }
    }

    // ---- F-6（独审）：未校准合成结构禁止进入生产 readRoom 桥 ----

    @org.junit.Test
    fun productionBridgeRejectsUncalibratedSyntheticSpec() {
        try {
            MessageRoomReader.asApprovedReadRoom(RoomPageStructure.SYNTHETIC_UNCALIBRATED)
            org.junit.Assert.fail("未校准合成 spec 应 require 失败")
        } catch (_: IllegalArgumentException) {
        }
    }

    @org.junit.Test(expected = IllegalArgumentException::class)
    fun productionBridgeAlsoRejectsAnEqualCopyOfSyntheticSpec() {
        MessageRoomReader.asApprovedReadRoom(RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy())
    }
}
