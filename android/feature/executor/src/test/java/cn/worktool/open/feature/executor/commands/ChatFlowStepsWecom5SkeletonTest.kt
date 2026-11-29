/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.commands

import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fixture.Wecom5ChatSkeleton
import cn.worktool.open.feature.executor.runtime.WeworkScreenRules
import cn.worktool.open.feature.executor.runtime.WeworkSelectorIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [ChatFlowSteps.locateBubble] 发送人校验按企微 5.0.13(84802) 群聊页**真实骨架**锁定
 * （2026-11-29；204 真机恒 201001 的根因=旧口径要求昵称是消息文本的同父兄弟，而真机昵称在
 * 发送者头部 `android.view.ViewGroup` 内、与正文容器是叔侄关系 → 校验恒 null）。
 *
 * 树由 [Wecom5ChatSkeleton] 按夹具逐项构造（类名/资源 ID/层级/首子节点顺序），文本合成；
 * 另有两条用例直接从入库的真实夹具（探针 txt / 净化 xml，已复制到本模块测试资源）建树复核。
 *
 * 匹配口径：sender 空 → 任何精确命中文本的气泡（226/227/228 现状不变）；sender 非空 →
 * 显示发送人精确等于 sender，或该文本节点所在气泡没有发送者结构（出向行，无从校验——按正文接受）；
 * 未识别出气泡外层的同文本节点（时间头/系统提示）不算命中；不做前缀/模糊匹配。
 */
class ChatFlowStepsWecom5SkeletonTest {

    private val rules = WeworkScreenRules()
    private val pkg = "com.tencent.wework:id/"

    private fun chatRoot(vararg rows: FakeExecutorNode): FakeExecutorNode = fakeNode(cls = "android.widget.FrameLayout") {
        add(Wecom5ChatSkeleton.listView().apply { rows.forEach { add(it) } })
    }

    // ---- 真人入向行 ----

    @Test
    fun `真人入向行-发送人精确匹配命中正文节点`() {
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好")
        val root = chatRoot(human.node)

        val hit = ChatFlowSteps.locateBubble(root, rules, "张三", "你好")

        assertSame(human.textNode, hit)
        assertEquals(pkg + "ith", hit?.viewIdResourceName)
        assertEquals("张三", ChatFlowSteps.bubbleSenderText(human.textNode))
    }

    @Test
    fun `真人入向行-发送人不匹配返回null`() {
        val human = Wecom5ChatSkeleton.humanRow(nickname = "李四", body = "你好")
        val root = chatRoot(human.node)

        assertNull(ChatFlowSteps.locateBubble(root, rules, "张三", "你好"))
        assertEquals("李四", ChatFlowSteps.bubbleSenderText(human.textNode))
    }

    @Test
    fun `真人入向行-发送人校验不做前缀或包含匹配`() {
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好")
        val root = chatRoot(human.node)

        assertNull("前缀「张」不得命中", ChatFlowSteps.locateBubble(root, rules, "张", "你好"))
        assertNull("超集「张三丰」不得命中", ChatFlowSteps.locateBubble(root, rules, "张三丰", "你好"))
        assertNull("后缀「三」不得命中", ChatFlowSteps.locateBubble(root, rules, "三", "你好"))
        assertSame("sender 两侧空白视为同一昵称（trim，非模糊匹配）", human.textNode, ChatFlowSteps.locateBubble(root, rules, " 张三 ", "你好"))
    }

    @Test
    fun `真人入向行-带时间头时外层判定不受时间头干扰`() {
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好", timeHeader = "下午 3:20")
        val root = chatRoot(human.node)

        val outer = ChatFlowSteps.bubbleOuter(human.textNode)

        assertEquals("气泡外层应为 ixq（首子节点=头像 ImageView），而非内容列 j3o/时间头 izi/行 cyi", pkg + "ixq", outer?.viewIdResourceName)
        assertEquals(pkg + "cyi", outer?.parent?.viewIdResourceName)
        assertSame(human.textNode, ChatFlowSteps.locateBubble(root, rules, "张三", "你好"))
    }

    @Test
    fun `真人入向行-正文深于夹具时仍在外层层数预算内`() {
        // 夹具正文深 6 层（ith>j54>ica>ibi>ixa>ixb>j3o>ixq）；再深 1 层也必须命中（预算 8）
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好")
        val text = human.textNode
        val holder = text.parent as FakeExecutorNode
        val index = holder.children.indexOf(text)
        holder.children.removeAt(index)
        val extra = fakeNode(cls = "android.widget.FrameLayout")
        holder.children.add(index, extra)
        extra.parent = holder
        extra.add(text)
        assertEquals("夹具改造自检：正文现深 7 层", extra, text.parent)

        assertSame(text, ChatFlowSteps.locateBubble(chatRoot(human.node), rules, "张三", "你好"))
    }

    // ---- 机器人入向行 ----

    @Test
    fun `机器人入向行-发送人精确匹配命中（头部内空TextView不干扰）`() {
        val robot = Wecom5ChatSkeleton.robotRow(nickname = "小助手", body = "同步完成")
        val root = chatRoot(robot.node)

        val hit = ChatFlowSteps.locateBubble(root, rules, "小助手", "同步完成")

        assertSame(robot.textNode, hit)
        assertEquals("小助手", ChatFlowSteps.bubbleSenderText(robot.textNode))
    }

    @Test
    fun `机器人入向行-发送人不匹配返回null`() {
        val robot = Wecom5ChatSkeleton.robotRow(nickname = "小助手", body = "同步完成")
        val root = chatRoot(robot.node)

        assertNull(ChatFlowSteps.locateBubble(root, rules, "张三", "同步完成"))
        assertEquals(pkg + "ixq", ChatFlowSteps.bubbleOuter(robot.textNode)?.viewIdResourceName)
    }

    // ---- 出向（本机）行 ----

    @Test
    fun `出向行-无发送者结构-sender非空时按精确正文接受`() {
        val outgoing = Wecom5ChatSkeleton.outgoingRow(body = "已下发的通知")
        val root = chatRoot(outgoing.node)

        assertSame(outgoing.textNode, ChatFlowSteps.locateBubble(root, rules, "任何人", "已下发的通知"))
    }

    @Test
    fun `出向行-显示发送人为null但气泡外层可识别`() {
        val outgoing = Wecom5ChatSkeleton.outgoingRow(body = "已下发的通知")

        assertNull(ChatFlowSteps.bubbleSenderText(outgoing.textNode))
        assertEquals(
            "出向行外层=ixq（首子节点=内容容器 j3n，头像在其后）",
            pkg + "ixq",
            ChatFlowSteps.bubbleOuter(outgoing.textNode)?.viewIdResourceName,
        )
    }

    // ---- sender 为空（226/227/228 口径不变） ----

    @Test
    fun `sender为空-真人行命中`() {
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好")
        assertSame(human.textNode, ChatFlowSteps.locateBubble(chatRoot(human.node), rules, null, "你好"))
    }

    @Test
    fun `sender为空-机器人行命中`() {
        val robot = Wecom5ChatSkeleton.robotRow(nickname = "小助手", body = "同步完成")
        assertSame(robot.textNode, ChatFlowSteps.locateBubble(chatRoot(robot.node), rules, "", "同步完成"))
    }

    @Test
    fun `sender为空-出向行命中`() {
        val outgoing = Wecom5ChatSkeleton.outgoingRow(body = "已下发的通知")
        assertSame(outgoing.textNode, ChatFlowSteps.locateBubble(chatRoot(outgoing.node), rules, null, "已下发的通知"))
    }

    @Test
    fun `sender为空-不校验发送人（发送人不匹配也命中首个）`() {
        val first = Wecom5ChatSkeleton.robotRow(nickname = "李四", body = "收到")
        val second = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "收到")
        val root = chatRoot(first.node, second.node)

        assertSame(first.textNode, ChatFlowSteps.locateBubble(root, rules, null, "收到"))
    }

    // ---- 多行同正文 / 非气泡同文本节点 ----

    @Test
    fun `sender非空-多行同正文时按发送人挑行而非首行`() {
        val robot = Wecom5ChatSkeleton.robotRow(nickname = "李四", body = "收到")
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "收到")
        val root = chatRoot(robot.node, human.node)

        assertSame(human.textNode, ChatFlowSteps.locateBubble(root, rules, "张三", "收到"))
        assertSame(robot.textNode, ChatFlowSteps.locateBubble(root, rules, "李四", "收到"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "王五", "收到"))
    }

    @Test
    fun `已登记限制-出向行与入向行同正文时出向行在前即被接受`() {
        val outgoing = Wecom5ChatSkeleton.outgoingRow(body = "收到")
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "收到")
        val root = chatRoot(outgoing.node, human.node)

        // 出向行（本机消息）没有昵称、无从校验发送人 → 对任何非空 sender 按正文接受；
        // 同正文且出向行在先序更前时即被选中。本例如实锁定该限制（改动需有意识决定）。
        assertSame(outgoing.textNode, ChatFlowSteps.locateBubble(root, rules, "张三", "收到"))
    }

    @Test
    fun `时间头里有同文本节点不被误认（sender非空）`() {
        // 时间头文本与正文同文「你好」，且时间头在先序上先于正文
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你好", timeHeader = "你好")
        val root = chatRoot(human.node)

        val hit = ChatFlowSteps.locateBubble(root, rules, "张三", "你好")

        assertSame("应命中正文 ith 而非时间头 iuc", human.textNode, hit)
        val timeText = rules.findByText(root, "你好")!!
        assertEquals(pkg + "iuc", timeText.viewIdResourceName)
        assertNull("时间头文本节点没有气泡外层/发送人结构", ChatFlowSteps.bubbleSenderText(timeText))
        assertNull(ChatFlowSteps.bubbleOuter(timeText))
        assertNull("发送人不匹配时时间头同文本不得充当命中", ChatFlowSteps.locateBubble(root, rules, "李四", "你好"))
    }

    @Test
    fun `系统提示卡片同文本节点不被误认为气泡（sender非空）`() {
        val notice = Wecom5ChatSkeleton.noticeRow(text = "你已加入群聊")
        val human = Wecom5ChatSkeleton.humanRow(nickname = "张三", body = "你已加入群聊")
        val root = chatRoot(notice, human.node)

        assertSame(human.textNode, ChatFlowSteps.locateBubble(root, rules, "张三", "你已加入群聊"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "李四", "你已加入群聊"))
    }

    // ---- 真实夹具锁定：探针（真人行 ×2 + 出向行 ×2 + 机器人行 + 时间头 + 系统提示卡）----

    /** 探针格式：`深度|类名|资源ID|边界|子节点数|可点击|…|文本长度`（无文本；末列长度）。 */
    private fun probeRoot(): Pair<FakeExecutorNode, Map<FakeExecutorNode, Int>> {
        val textLens = mutableMapOf<FakeExecutorNode, Int>()
        val stack = ArrayList<FakeExecutorNode?>()
        var root: FakeExecutorNode? = null
        val lines = javaClass.getResourceAsStream("/wecom-5_0_13-84802/group-chat-incoming-human-structure-probe.txt")!!
            .bufferedReader().readLines().filter { it.isNotBlank() }
        for (line in lines) {
            val cols = line.split('|')
            val depth = cols[0].toInt()
            val node = fakeNode(
                resId = cols[2].takeIf { it != "-" },
                cls = cols[1],
                clickable = cols[5] == "true",
            )
            textLens[node] = cols.getOrNull(8)?.toIntOrNull() ?: 0
            while (stack.size <= depth) stack.add(null)
            stack[depth] = node
            if (depth == 0) root = node else requireNotNull(stack[depth - 1]).add(node)
        }
        return requireNotNull(root) to textLens
    }

    @Test
    fun `真实夹具探针-三种骨架同屏各按发送人结构定位`() {
        val (root, textLens) = probeRoot()
        // 合成文本：按夹具资源 ID 角色赋值（探针不含文本，只含长度）
        val ithBodies = ArrayDeque(listOf("机器人回复正文", "出向一", "出向二", "你好", "收到请回复"))
        val ithNodes = mutableListOf<FakeExecutorNode>()
        val iucNodes = mutableListOf<FakeExecutorNode>()
        val headers = mutableListOf<FakeExecutorNode>()
        fun walk(node: FakeExecutorNode) {
            when (node.viewIdResourceName) {
                pkg + "ith" -> { node.textValue = ithBodies.removeFirst(); ithNodes += node }
                pkg + "iuc" -> { node.textValue = "时间头"; iucNodes += node }
                pkg + "j77", pkg + "j78" -> headers += node
                pkg + "iu5" -> node.textValue = null
                else -> if ((textLens[node] ?: 0) > 0) node.textValue = "合成文本"
            }
            node.children.forEach { walk(it) }
        }
        walk(root)
        assertEquals("夹具实证：5 条消息文本节点（机器人 1 + 出向 2 + 真人 2）", 5, ithNodes.size)
        assertEquals("夹具实证：三个发送者头部（真人 j77 ×2、机器人 j78）", 3, headers.size)
        headers.forEach { header ->
            header.children.first { it.className == TEXT_VIEW }.textValue =
                if (header.viewIdResourceName == pkg + "j77") "张三" else "小助手"
        }
        val (robotBody, outgoing1, outgoing2, human1, human2) = ithNodes

        // 结构事实：三种骨架的气泡外层与发送人
        assertEquals(pkg + "ixq", ChatFlowSteps.bubbleOuter(human1)?.viewIdResourceName)
        assertEquals(pkg + "ixq", ChatFlowSteps.bubbleOuter(robotBody)?.viewIdResourceName)
        assertEquals(pkg + "ixq", ChatFlowSteps.bubbleOuter(outgoing1)?.viewIdResourceName)
        assertEquals("张三", ChatFlowSteps.bubbleSenderText(human1))
        assertEquals("张三", ChatFlowSteps.bubbleSenderText(human2))
        assertEquals("小助手", ChatFlowSteps.bubbleSenderText(robotBody))
        assertNull("出向行无发送者结构", ChatFlowSteps.bubbleSenderText(outgoing1))
        assertTrue("时间头文本节点没有气泡外层", iucNodes.all { ChatFlowSteps.bubbleOuter(it) == null })

        // 定位
        assertSame(human1, ChatFlowSteps.locateBubble(root, rules, "张三", "你好"))
        assertSame(human2, ChatFlowSteps.locateBubble(root, rules, "张三", "收到请回复"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "李四", "你好"))
        assertSame(robotBody, ChatFlowSteps.locateBubble(root, rules, "小助手", "机器人回复正文"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "张三", "机器人回复正文"))
        assertSame(outgoing1, ChatFlowSteps.locateBubble(root, rules, "本机", "出向一"))
        assertSame(outgoing1, ChatFlowSteps.locateBubble(root, rules, null, "出向一"))
        assertNull("时间头同文本（sender 非空）不算命中", ChatFlowSteps.locateBubble(root, rules, "张三", "时间头"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "张三", "合成文本"))
    }

    // ---- 真实夹具锁定：机器人入向行净化 xml（含引用预览/链接卡片富正文）----

    private class RobotXml(val root: FakeExecutorNode, val ithNodes: List<FakeExecutorNode>)

    private fun robotXml(): RobotXml {
        fun convert(e: Element): FakeExecutorNode = fakeNode(
            text = e.getAttribute("text").ifEmpty { null },
            resId = e.getAttribute("resource-id").ifEmpty { null },
            cls = e.getAttribute("class"),
            clickable = e.getAttribute("clickable") == "true",
            scrollable = e.getAttribute("scrollable") == "true",
            editable = e.getAttribute("editable") == "true",
        ) {
            for (i in 0 until e.childNodes.length) {
                (e.childNodes.item(i) as? Element)?.let { add(convert(it)) }
            }
        }
        val root = javaClass.getResourceAsStream("/wecom-5_0_13-84802/group-chat-incoming-robot-reply-sanitized.xml")!!.use {
            convert(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement)
        }
        val ithBodies = ArrayDeque(listOf("出向一", "出向二", "出向三", "机器人正文"))
        val ithNodes = mutableListOf<FakeExecutorNode>()
        fun walk(node: FakeExecutorNode) {
            when (node.viewIdResourceName) {
                pkg + "ith" -> { node.textValue = ithBodies.removeFirst(); ithNodes += node }
                // 发送者头部 j78：首个 TextView=昵称（合成「小助手」），第二个空 TextView 保持为空；不再深入
                pkg + "j78" -> {
                    node.children.first { it.className == TEXT_VIEW }.textValue = "小助手"
                    return
                }
                pkg + "o6j" -> node.textValue = "测试群"
                pkg + "iu5" -> node.textValue = null
                else -> if (!node.textValue.isNullOrBlank()) node.textValue = "合成文本"
            }
            node.children.forEach { walk(it) }
        }
        walk(root)
        return RobotXml(root, ithNodes)
    }

    @Test
    fun `真实夹具xml-机器人行按发送者头部定位且出向行按正文接受`() {
        val fixture = robotXml()
        val root = fixture.root
        val (outgoing1, outgoing2, outgoing3, robotBody) = fixture.ithNodes
        assertEquals("夹具实证：出向 3 条 + 机器人入向 1 条（CHAT_MESSAGE_TEXT 选择器全命中）", 4, rules.findAll(root, WeworkSelectorIds.CHAT_MESSAGE_TEXT).size)

        assertEquals("小助手", ChatFlowSteps.bubbleSenderText(robotBody))
        assertTrue(listOf(outgoing1, outgoing2, outgoing3).all { ChatFlowSteps.bubbleSenderText(it) == null })
        assertSame(robotBody, ChatFlowSteps.locateBubble(root, rules, "小助手", "机器人正文"))
        assertNull(ChatFlowSteps.locateBubble(root, rules, "张三", "机器人正文"))
        assertSame(outgoing2, ChatFlowSteps.locateBubble(root, rules, "本机", "出向二"))
        assertSame(outgoing1, ChatFlowSteps.locateBubble(root, rules, null, "出向一"))
        assertSame(outgoing3, ChatFlowSteps.locateBubble(root, rules, "本机", "出向三"))
    }
}
