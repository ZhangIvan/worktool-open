/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.NodeRect
import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.SubMessageBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * capture-v1 采集读取器 / 行解析器 × **企微 5.0.13（84802）真实页面结构**（2026-11-26）。
 *
 * 夹具是 `app/src/test/resources/capture/wecom-5_0_13-84802/` 下的真机净化夹具：类名、资源 ID、层级、
 * 边界都是真的，文本一律是占位符（见该目录 README）。本测试证明的是「结构对得上」，不是「校准已签署」——
 * [RoomPageStructure] 的校准值在这里是测试常量，**尚未进入生产**（`BundledCaptureProfiles.reviewed` 仍为 null）。
 *
 * 已知缺口：测试群里没有真人发送的纯文本入向行。真人入向行的骨架按机器人行（发送者头部在前）建模，
 * 拿到真人样本后须复核这里的常数。
 */
class CaptureCalibrationRealTreeTest {

    /** 净化夹具节点：只承载类名 / 资源 ID / 文本（占位）/ 边界 / 子节点。 */
    private class Node(
        override val className: String,
        override val viewIdResourceName: String?,
        override var text: String?,
        bounds: List<Int>,
        val children: MutableList<Node> = mutableListOf(),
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

    private fun rid(n: UiNode) = n.viewIdResourceName?.substringAfterLast('/')

    private fun load(resource: String): Node {
        val stream = javaClass.classLoader!!.getResourceAsStream(resource)
            ?: error("fixture missing: $resource")
        val doc = stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        fun convert(e: Element): Node {
            val b = Regex("""-?\d+""").findAll(e.getAttribute("bounds")).map { it.value.toInt() }.toList()
            val text = e.getAttribute("text").takeIf { it.isNotEmpty() }
            val node = Node(e.getAttribute("class"), e.getAttribute("resource-id").takeIf { it.isNotEmpty() }, text, b)
            val kids = e.childNodes
            for (i in 0 until kids.length) {
                val child = kids.item(i) as? Element ?: continue
                node.children += convert(child)
            }
            return node
        }
        return convert(doc.documentElement.getElementsByTagName("node").item(0) as Element)
    }

    private fun find(n: Node, id: String): Node? {
        if (rid(n) == id) return n
        return n.children.firstNotNullOfOrNull { find(it, id) }
    }

    private val outgoingFixture = "capture/wecom-5_0_13-84802/group-chat-outgoing-rows-sanitized.xml"
    private val robotFixture = "capture/wecom-5_0_13-84802/group-chat-incoming-robot-reply-sanitized.xml"

    /** 真实页面的非列表骨架（标题栏、内容区、列表容器）+ 指定的列表行。 */
    private fun realPage(fixture: String, rows: List<Node>): Node {
        val root = load(fixture)
        val list = find(root, "j62") ?: error("fixture has no message list j62")
        list.children.clear()
        list.children += rows
        return root
    }

    private fun realRows(fixture: String): List<Node> = (find(load(fixture), "j62") ?: error("no list")).children

    /**
     * 校准自真机净化夹具的读取结构（数值出处见各注释）。**仅测试**：生产档案尚未签署。
     */
    private val real_5_0_13 = RoomPageStructure(
        expectedPackageName = "com.tencent.wework",
        listClass = "android.widget.ListView",                 // j62 ListView，整页唯一
        bubbleContainerClass = "android.widget.RelativeLayout", // ixq
        inboundMarkerClass = "android.view.ViewGroup",          // AI/机器人行：j78 发送者头部 = 气泡外层首子节点（无头像）
        bodyContainerClass = "android.widget.RelativeLayout",   // ixa
        bodyDepth = 1,                                           // AI 行：正文容器是气泡外层的直接子节点
        inboundAvatarClass = "android.widget.ImageView",         // 真人行：首子节点是头像 j3b（2026-11-27 真人样本探针）
        bodyDepthWithAvatar = 3,                                 // 真人行：ixq > j3o > ixb > ixa
        mediaClass = "android.widget.ImageView",
        loadingClass = "android.widget.ProgressBar",
        senderStructureClass = "android.view.ViewGroup",         // j78
        titleBarContainerClass = "android.widget.LinearLayout",  // 仅无 displayTitleId 的草稿规则会用到
        displayTitleClass = "android.widget.TextView",
        titleDepth = 11,                                         // TextView(o6j) 距窗口根深度 11
        roomType = 3,                                            // 内部群
        titleUtf8Budget = 1024,
        placeholderTexts = setOf("解析中"),
        maxRows = 100,
        maxDepth = 32,                                           // 真实树最大深度 21，草稿值 20 会「遍历预算超出」
        maxNodes = 4096,
        maxChildren = 200,
        displayTitleId = "o6j",                                  // 同深度同类父节点有 3 个，只能按 ID 定位标题节点
    )

    /** 按真实入向骨架建模的「纯文本入向行」：发送者头部在前，正文容器为气泡外层直接子节点。 */
    private fun plainIncomingRow(
        sender: String = "synthetic-sender",
        text: String = "synthetic plain text",
        withTimeHeader: Boolean = false,
    ): Node {
        val header = Node("android.view.ViewGroup", "com.tencent.wework:id/j78", null, listOf(44, 1101, 268, 1146))
        header.children += Node("android.widget.TextView", null, sender, listOf(44, 1101, 176, 1146))
        header.children += Node("android.widget.TextView", null, null, listOf(182, 1101, 268, 1146)) // 真实行里是空的
        val textNode = Node("android.widget.TextView", "com.tencent.wework:id/ith", text, listOf(88, 1200, 900, 1260))
        val frame = Node("android.widget.FrameLayout", null, null, listOf(88, 1200, 900, 1260), mutableListOf(textNode))
        val bubble = Node("android.widget.LinearLayout", "com.tencent.wework:id/ibi", null, listOf(88, 1200, 900, 1260), mutableListOf(frame))
        val body = Node("android.widget.RelativeLayout", "com.tencent.wework:id/ixa", null, listOf(44, 1163, 1036, 1300), mutableListOf(bubble))
        val outer = Node("android.widget.RelativeLayout", "com.tencent.wework:id/ixq", null, listOf(44, 1095, 1036, 1300), mutableListOf(header, body))
        val row = Node("android.widget.RelativeLayout", "com.tencent.wework:id/cyi", null, listOf(0, 1067, 1080, 1300))
        if (withTimeHeader) {
            val timeText = Node("android.widget.TextView", "com.tencent.wework:id/iuc", "synthetic-time", listOf(392, 509, 688, 558))
            row.children += Node("android.widget.LinearLayout", "com.tencent.wework:id/izi", null, listOf(0, 487, 1080, 608), mutableListOf(timeText))
        }
        row.children += outer
        return row
    }

    @Test
    fun calibratedTitleIsLocatedOnTheRealPageSkeleton() {
        val root = realPage(robotFixture, listOf(plainIncomingRow()))
        val result = MessageRoomReader.readRoom(root, real_5_0_13)
        assertTrue("$result", result is RoomReadResult.Verified)
        val verified = result as RoomReadResult.Verified
        // 净化后所有文本都是同一个占位符，单看标题文本证明不了选中的是标题节点：
        // 给标题节点与同深度的另一个 TextView 各植入一个不同的哨兵，再断言读到的是标题那个。
        val title = find(root, "o6j") ?: error("fixture has no title node o6j")
        val sibling = find(root, "o62") ?: error("fixture has no sibling o62")
        title.text = "TITLE-SENTINEL"
        sibling.text = "SIBLING-SENTINEL"
        val planted = MessageRoomReader.readRoom(root, real_5_0_13)
        assertEquals(VerifiedRoom("TITLE-SENTINEL", 3), (planted as RoomReadResult.Verified).room)
        assertEquals(1, verified.rows.size)
    }

    @Test
    fun plainIncomingRowOnRealSkeletonParsesWithTheCalibratedSpec() {
        val rows = (MessageRoomReader.readRoom(realPage(robotFixture, listOf(plainIncomingRow())), real_5_0_13) as RoomReadResult.Verified).rows
        val message: SubMessageBean = OriginalApkTextTreeProfile.parseVerifiedRows(rows, real_5_0_13).single()
        assertEquals(0, message.sender)
        assertEquals(1, message.textType)
        assertEquals(listOf("synthetic-sender"), message.nameList)
        assertEquals(1, message.itemMessageList?.size)
        assertEquals(2, message.itemMessageList!!.single().feature)
        assertEquals("synthetic plain text", message.itemMessageList!!.single().text)
    }

    @Test
    fun timeHeaderOnRealSkeletonBecomesAFeatureZeroItem() {
        val rows = (MessageRoomReader.readRoom(realPage(robotFixture, listOf(plainIncomingRow(withTimeHeader = true))), real_5_0_13) as RoomReadResult.Verified).rows
        val items = OriginalApkTextTreeProfile.parseVerifiedRows(rows, real_5_0_13).single().itemMessageList!!
        assertEquals(listOf(0, 2), items.map { it.feature })
        assertEquals("synthetic-time", items[0].text)
        assertEquals("synthetic plain text", items[1].text)
    }

    @Test
    fun realOutgoingRowsAreSkipped() {
        val outgoing = realRows(outgoingFixture).filter { rid(it) == "cyi" && it.children.any { c -> rid(c) == "ixq" } }
        assertTrue("夹具应含多条出向行（带头与不带头两种），实际 ${outgoing.size}", outgoing.size >= 6)
        for (row in outgoing) {
            val result = MessageRoomReader.readRoom(realPage(robotFixture, listOf(row)), real_5_0_13)
            assertEquals(RoomReadResult.Rejected(RoomReadRejection.NO_INCOMING_ROW, "页面上没有入向纯文本行（共 1 行，已逐行跳过）"), result)
        }
    }

    @Test
    fun realRobotReplyIsNotPlainText() {
        val robotRow = realRows(robotFixture).single { rid(it) == "cyi" && find(it, "j78") != null }
        val result = MessageRoomReader.readRoom(realPage(robotFixture, listOf(robotRow)), real_5_0_13)
        // 机器人回复的正文含图片节点（多段富内容），不属于「纯文本入向」——该行被跳过，页面无可采行。
        assertEquals(RoomReadResult.Rejected(RoomReadRejection.NO_INCOMING_ROW, "页面上没有入向纯文本行（共 1 行，已逐行跳过）"), result)
    }

    /**
     * 真人入向行（2026-11-27 真机探针实证，见 group-chat-incoming-human-structure-probe.txt）：
     * 气泡外层 = [头像 ImageView(j3b), 内容列 j3o(发送者头部 j77 > 名字; ixb > ixa 正文 > ibi > ica > j54 > ith), 空尾 iyc]。
     * 类名、资源 ID、层级、边界逐项取自探针输出；文本是合成值。
     */
    private fun humanIncomingRow(
        sender: String = "human-sender",
        text: String = "human plain text",
        withTimeHeader: Boolean = true,
        extraInBody: Node? = null,
        withSenderHeader: Boolean = true,
    ): Node {
        val textNode = Node("android.widget.TextView", "com.tencent.wework:id/ith", text, listOf(147, 1825, 362, 1930))
        val frame = Node("android.widget.FrameLayout", "com.tencent.wework:id/j54", null, listOf(147, 1825, 370, 1930), mutableListOf(textNode))
        val bubble = Node("android.widget.LinearLayout", "com.tencent.wework:id/ica", null, listOf(147, 1825, 370, 1930), mutableListOf(frame))
        val wrap = Node("android.widget.LinearLayout", "com.tencent.wework:id/ibi", null, listOf(147, 1825, 370, 1930), mutableListOf(bubble))
        val tail = Node("android.widget.LinearLayout", "com.tencent.wework:id/ivp", null, listOf(147, 1930, 147, 1930))
        val body = Node("android.widget.RelativeLayout", "com.tencent.wework:id/ixa", null, listOf(147, 1825, 370, 1930), mutableListOf(wrap, tail))
        extraInBody?.let { body.children += it }
        val bodyWrap = Node("android.widget.RelativeLayout", "com.tencent.wework:id/ixb", null, listOf(147, 1825, 370, 1930), mutableListOf(body))
        val column = Node("android.widget.RelativeLayout", "com.tencent.wework:id/j3o", null, listOf(147, 1777, 381, 1930))
        if (withSenderHeader) {
            column.children += Node(
                "android.view.ViewGroup", "com.tencent.wework:id/j77", null, listOf(164, 1777, 237, 1822),
                mutableListOf(Node("android.widget.TextView", null, sender, listOf(164, 1777, 237, 1822))),
            )
        }
        column.children += bodyWrap
        val avatar = Node("android.widget.ImageView", "com.tencent.wework:id/j3b", null, listOf(28, 1783, 133, 1888))
        val outer = Node(
            "android.widget.RelativeLayout", "com.tencent.wework:id/ixq", null, listOf(0, 1777, 1080, 1930),
            mutableListOf(avatar, column, Node("android.widget.LinearLayout", "com.tencent.wework:id/iyc", null, listOf(28, 1930, 1080, 1930))),
        )
        val row = Node("android.widget.RelativeLayout", "com.tencent.wework:id/cyi", null, listOf(0, 1634, 1080, 1958))
        if (withTimeHeader) {
            val timeText = Node("android.widget.TextView", "com.tencent.wework:id/iuc", "synthetic-time", listOf(469, 1678, 611, 1727))
            row.children += Node("android.widget.LinearLayout", "com.tencent.wework:id/izi", null, listOf(0, 1656, 1080, 1777), mutableListOf(timeText))
        }
        row.children += outer
        return row
    }

    private val noIncoming = RoomReadResult.Rejected(RoomReadRejection.NO_INCOMING_ROW, "页面上没有入向纯文本行（共 1 行，已逐行跳过）")

    @Test
    fun humanIncomingRowOnRealSkeletonIsCaptured() {
        val rows = (MessageRoomReader.readRoom(realPage(robotFixture, listOf(humanIncomingRow())), real_5_0_13) as RoomReadResult.Verified).rows
        val message: SubMessageBean = OriginalApkTextTreeProfile.parseVerifiedRows(rows, real_5_0_13).single()
        assertEquals(listOf("human-sender"), message.nameList)
        assertEquals(listOf(0, 2), message.itemMessageList!!.map { it.feature }) // 时间头 + 正文
        assertEquals("human plain text", message.itemMessageList!!.last().text)
    }

    @Test
    fun mixedRealPageCapturesOnlyTheHumanRows() {
        // 真实页面（出向 + 系统卡片 + 机器人富回复）里混入两条真人入向纯文本：只采这两条。
        val background = realRows(robotFixture).filter { it.children.isNotEmpty() }
        assertTrue("背景应含出向行（头像在末位）与机器人行", background.count { find(it, "j3b") != null } >= 3 && background.any { find(it, "j78") != null })
        val human = listOf(humanIncomingRow("human-a", "first human line"), humanIncomingRow("human-b", "second human line", withTimeHeader = false))
        val result = MessageRoomReader.readRoom(realPage(robotFixture, background + human), real_5_0_13)
        assertTrue("$result", result is RoomReadResult.Verified)
        val messages = OriginalApkTextTreeProfile.parseVerifiedRows((result as RoomReadResult.Verified).rows, real_5_0_13)
        assertEquals(listOf("human-a" to "first human line", "human-b" to "second human line"), messages.map { it.nameList!!.single() to it.itemMessageList!!.last().text })
    }

    @Test
    fun humanRowNeedsTheCalibratedAvatarClass() {
        // 旧校准只认机器人行骨架时，真人行被判成出向行——这正是 2026-11-27 真机样本暴露的缺口；两个字段缺一都采不到。
        for (uncalibrated in listOf(real_5_0_13.copy(inboundAvatarClass = null, bodyDepthWithAvatar = null), real_5_0_13.copy(bodyDepthWithAvatar = null))) {
            assertEquals("$uncalibrated", noIncoming, MessageRoomReader.readRoom(realPage(robotFixture, listOf(humanIncomingRow())), uncalibrated))
        }
    }

    @Test
    fun humanRowWithMediaOrSecondTextIsSkipped() {
        val media = humanIncomingRow(extraInBody = Node("android.widget.ImageView", null, null, listOf(147, 1825, 370, 1930)))
        val twoTexts = humanIncomingRow(extraInBody = Node("android.widget.TextView", null, "another", listOf(147, 1825, 370, 1930)))
        for (row in listOf(media, twoTexts)) assertEquals(noIncoming, MessageRoomReader.readRoom(realPage(robotFixture, listOf(row)), real_5_0_13))
    }

    @Test
    fun avatarFirstWithoutSenderStructureIsNotCaptured() {
        // 头像在首但没有发送者结构（出向行的特征）→ 不采：头像规则不会把出向行放进来。
        assertEquals(noIncoming, MessageRoomReader.readRoom(realPage(robotFixture, listOf(humanIncomingRow(withSenderHeader = false))), real_5_0_13))
    }

    @Test
    fun humanProbeEvidenceBacksTheAvatarCalibration() {
        val lines = File("src/test/resources/capture/wecom-5_0_13-84802/group-chat-incoming-human-structure-probe.txt").readLines().filter { it.contains('|') }
        // 无文本泄漏：每行 9 个字段、末字段是长度、全 ASCII。
        assertTrue(lines.isNotEmpty())
        for (line in lines) {
            val fields = line.split('|')
            assertEquals(line, 9, fields.size)
            assertNotNull(fields.last().toIntOrNull())
            assertTrue(line, line.all { it.code < 0x80 })
        }
        val bubbles = lines.withIndex().filter { it.value.contains("|com.tencent.wework:id/ixq|") }
        val avatarFirst = bubbles.filter { (i, _) -> lines.getOrNull(i + 1)?.contains("|com.tencent.wework:id/j3b|") == true }
        val headerFirst = bubbles.filter { (i, _) -> lines.getOrNull(i + 1)?.contains("|com.tencent.wework:id/j78|") == true }
        assertEquals("真人入向行（头像在首）应有 2 条", 2, avatarFirst.size)
        assertEquals("AI/机器人行（发送者头部在首）应有 1 条", 1, headerFirst.size)
        for ((i, line) in avatarFirst) {
            val depth = line.substringBefore('|').toInt()
            val x1 = Regex("""\d+""").find(lines[i + 1].split('|')[3])!!.value.toInt()
            assertTrue("头像在行首且靠左", x1 < 540)
            val block = lines.drop(i + 2).takeWhile { it.substringBefore('|').toInt() > depth }
            assertTrue("真人行含发送者头部 j77", block.any { it.contains("|android.view.ViewGroup|com.tencent.wework:id/j77|") })
            assertTrue("正文容器 ixa 距气泡外层深度 3", block.any { it.substringBefore('|').toInt() == depth + 3 && it.contains("|android.widget.RelativeLayout|com.tencent.wework:id/ixa|") })
        }
        // 2026-11-27 晚真机实证：未命名群进入会话后，页面标题节点显示的是「群聊(N)」(长度 5)，
        // 而会话列表里的成员名标题有 15 个字。display_title_class 绑定的是**页面显示的标题**；
        // 授权/复核记录若写成成员名标题，提取器会在「scope BEFORE any message body traversal」处拒绝。
        val title = lines.single { it.contains("|com.tencent.wework:id/o6j|") }
        assertEquals("chat page title node text length", 5, title.split('|').last().toInt())
    }

    /**
     * 把真人页面探针输出（深度|类名|资源ID|边界|子节点数|…|文本长度）还原成节点树；文本按长度合成（探针不含文本）。
     * 这是设备端无障碍服务的真实取树结果，等于让读取器在真机页面上跑一遍。
     */
    private fun probeTree(resource: String): Node {
        val lines = File("src/test/resources/$resource").readLines().filter { it.contains('|') }
        var root: Node? = null
        val stack = ArrayList<Node>()
        for (line in lines) {
            val f = line.split('|')
            val depth = f[0].toInt()
            val b = Regex("""-?\d+""").findAll(f[3]).map { it.value.toInt() }.toList()
            val textLen = f.last().toInt()
            val text = if (textLen > 0) "x".repeat(textLen) else null
            val node = Node(f[1], f[2].takeIf { it != "-" }, text, b)
            while (stack.size > depth) stack.removeAt(stack.size - 1)
            if (depth == 0) root = node else stack[depth - 1].children += node
            stack += node
        }
        return root ?: error("empty probe")
    }

    @Test
    fun humanProbePageIsVerifiedByTheCalibratedReader() {
        // 2026-11-27 晚真机：授权 + 同意都走通后，采集器报「已校准提取器拒绝当前事件」。用同一页的真实探针回放。
        val page = probeTree("capture/wecom-5_0_13-84802/group-chat-incoming-human-structure-probe.txt")
        val result = MessageRoomReader.readRoom(page, real_5_0_13)
        assertTrue("real human page must be verified: $result", result is RoomReadResult.Verified)
        val rows = (result as RoomReadResult.Verified).rows
        assertEquals("exactly the two human incoming rows", 2, rows.size)
        val messages = OriginalApkTextTreeProfile.parseVerifiedRows(rows, real_5_0_13)
        assertEquals(2, messages.size)
        assertEquals(0, messages[0].sender)
    }

    @Test
    fun senderStructureIsLookedUpInsideTheBubbleOuterNotTheTimeHeader() {
        // 时间头里出现裸 ViewGroup 时，整行 DFS 会把时间文本当成发送者名字（2026-11-28 独立审计）。
        fun withViewGroupInTimeHeader(row: Node) {
            row.children.first().children += Node("android.view.ViewGroup", null, null, listOf(0, 1656, 1080, 1777),
                mutableListOf(Node("android.widget.TextView", null, "13:12", listOf(0, 1656, 1080, 1777))))
        }
        val row = humanIncomingRow().also(::withViewGroupInTimeHeader)
        val result = MessageRoomReader.readRoom(realPage(robotFixture, listOf(row)), real_5_0_13)
        assertTrue("$result", result is RoomReadResult.Verified)
        val message: SubMessageBean = OriginalApkTextTreeProfile.parseVerifiedRows((result as RoomReadResult.Verified).rows, real_5_0_13).single()
        assertEquals(listOf("human-sender"), message.nameList)
        // 外层与行的直接子节点都没有发送者结构 → 系统行。回退只看行的**直接子节点**（合成草稿结构把发送者放在那里），
        // 不做整行 DFS——否则时间头深处的裸 ViewGroup 会顶替发送者结构（把「13:12」当名字）。
        // 判别用例：整行唯一的 ViewGroup 就在时间头里。把回退改回 descendants(row) → 读取器变 Verified、解析器返回
        // 名字为 13:12 的消息，下面两条断言都会失败（2026-11-28 独立审计：此前没有任何夹具能区分新旧回退）。
        val onlyViewGroupInTimeHeader = humanIncomingRow(withSenderHeader = false).also(::withViewGroupInTimeHeader)
        assertEquals(noIncoming, MessageRoomReader.readRoom(realPage(robotFixture, listOf(onlyViewGroupInTimeHeader)), real_5_0_13))
        assertTrue(
            "解析器的回退必须与读取器同口径：时间头里的 ViewGroup 不是发送者结构",
            OriginalApkTextTreeProfile.tryParseRow(onlyViewGroupInTimeHeader, real_5_0_13) == null,
        )
        // 对照：合成草稿结构（发送者是行的直接子节点）仍被回退命中——回退没有被整个删掉。
        val draftRow = humanIncomingRow(withSenderHeader = false).also { r ->
            r.children += Node(
                "android.view.ViewGroup", null, null, listOf(0, 1656, 1080, 1777),
                mutableListOf(Node("android.widget.TextView", null, "draft-sender", listOf(0, 1656, 1080, 1777))),
            )
        }
        assertEquals(listOf("draft-sender"), OriginalApkTextTreeProfile.tryParseRow(draftRow, real_5_0_13)!!.nameList)
    }

    @Test
    fun realSystemCardIsNotACapturableRow() {
        val card = realRows(robotFixture).first { rid(it).isNullOrEmpty() && it.children.isNotEmpty() }
        val result = MessageRoomReader.readRoom(realPage(robotFixture, listOf(card)), real_5_0_13)
        assertTrue("$result", result is RoomReadResult.Rejected)
    }

    @Test
    fun mixedRealPageWithNoIncomingPlainTextCapturesNothing() {
        // 2026-11-27 语义：非入向纯文本行逐行跳过；这条真实页面（出向 + 系统卡片 + 机器人富内容）
        // 没有可采行 → 不产出。正例见 mixedRealPageCapturesOnlyTheHumanRows（真人入向样本 2026-11-27 已取得）。
        assertTrue("夹具应同时含出向行与机器人行", realRows(robotFixture).count { find(it, "j3b") != null } >= 3)
        val rows = realRows(robotFixture).filter { it.children.isNotEmpty() }
        val result = MessageRoomReader.readRoom(realPage(robotFixture, rows), real_5_0_13)
        assertEquals(RoomReadResult.Rejected(RoomReadRejection.NO_INCOMING_ROW, "页面上没有入向纯文本行（共 ${rows.size} 行，已逐行跳过）"), result)
        // 同一页面的真实骨架 + 一条按真人纯文本建模的入向行：只采那一条，出向与系统卡片全部跳过。
        val withIncoming = MessageRoomReader.readRoom(realPage(robotFixture, rows + plainIncomingRow()), real_5_0_13)
        assertEquals(1, (withIncoming as RoomReadResult.Verified).rows.size)
    }

    @Test
    fun draftLiteralSpecCannotReadTheRealIncomingShape() {
        // 这就是「尚未校准」的实际含义：旧字面量把首子节点当头像，真实入向行解析不了。
        val row = plainIncomingRow()
        val error = assertThrows(IllegalStateException::class.java) {
            OriginalApkTextTreeProfile.parseVerifiedRows(listOf(row), RoomPageStructure.SYNTHETIC_UNCALIBRATED)
        }
        assertEquals("Only received rows supported", error.message)
    }

    @Test
    fun draftTraversalBudgetCannotWalkTheRealPage() {
        // 未改动的真实夹具（含机器人行的多段富内容正文）：最大深度 21（根=0），草稿预算 20 走不完。
        val root = load(robotFixture)
        // 与读取器同口径：窗口根的深度为 0。
        fun depth(n: UiNode): Int = if (n.childCount == 0) 0 else 1 + (0 until n.childCount).maxOf { depth(n.childAt(it)!!) }
        assertEquals("真实群聊页的最大深度（根=0）", 21, depth(root))
        assertEquals(
            RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "遍历预算超出"),
            MessageRoomReader.readRoom(root, real_5_0_13.copy(maxDepth = RoomPageStructure.SYNTHETIC_UNCALIBRATED.maxDepth)),
        )
        val full = MessageRoomReader.readRoom(root, real_5_0_13)
        assertTrue("校准预算下不再是遍历预算问题: $full",
            full !is RoomReadResult.Rejected || full.detail != "遍历预算超出")
    }

    @Test
    fun calibratedIdMustMatchExactlyOneTitleNode() {
        val root = realPage(robotFixture, listOf(plainIncomingRow()))
        val missing = real_5_0_13.copy(displayTitleId = "no-such-id")
        assertEquals(
            RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题候选=0（按校准 ID 定位）"),
            MessageRoomReader.readRoom(root, missing),
        )
        // 关闭 ID 定位退回草稿规则：同深度同类父节点有 3 个 → 选不出唯一标题栏容器
        assertEquals(
            RoomReadResult.Rejected(RoomReadRejection.SCOPE_UNCLEAR, "标题结构缺失（容器=3 候选=2）"),
            MessageRoomReader.readRoom(root, real_5_0_13.copy(displayTitleId = null)),
        )
    }

    @Test
    fun fixturesStaySanitized() {
        // 结构探针输出：除注释行外只能是 ASCII（深度|类名|资源ID|边界|…|文本长度），注释里不得出现群名（成员昵称）
        val probe = File("src/test/resources/capture/wecom-5_0_13-84802/group-chat-structure-probe.txt").readLines()
        assertTrue(probe.size > 100)
        for (line in probe) {
            if (line.startsWith("#")) assertEquals("探针注释不得带群名: ${line.take(30)}", false, line.contains('、'))
            else assertTrue("探针数据行只能是 ASCII: ${line.take(40)}", line.all { it.code < 128 })
        }
        for (fixture in listOf(outgoingFixture, robotFixture)) {
            val text = File("src/test/resources/$fixture").readText()
            val texts = Regex("\\btext=\"([^\"]*)\"").findAll(text).map { it.groupValues[1] }.filter { it.isNotEmpty() }.toSet()
            assertEquals("$fixture 只能含占位符文本", setOf("Synthetic text"), texts)
            assertEquals("$fixture 不得含 content-desc", 0, Regex("content-desc=\"[^\"]+\"").findAll(text).count())
        }
    }
}
